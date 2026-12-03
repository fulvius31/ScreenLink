package com.sangiorgisrl.screenlink.agent

import android.util.Log
import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.SshClient
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * OpenCode headless-server adapter. It starts a private server on the remote
 * loopback interface, forwards its port over SSH, then talks to the v1 or v2
 * HTTP API and consumes the SSE event stream.
 */
class OpenCodeAdapter(
    private val ssh: SshClient,
    private val sshSession: Session,
    private val agent: AgentSession,
    private val sink: AgentEventSink,
) : AgentAdapter {

    companion object {
        private const val TAG = "OpenCodeAgent"
    }

    private val closed = AtomicBoolean(false)
    private val screen = AgentScreenChannel(ssh, sshSession, agent.id)
    private val transportClosed = AtomicBoolean(false)
    private val sseReady = CompletableDeferred<Unit>()
    // Written by the connect/close coroutine and read by the SSE and action
    // threads, so keep the cross-thread publication explicit.
    @Volatile private var server: OpenCodeServerProcess.Handle? = null
    @Volatile private var client: OpenCodeHttpClient? = null
    @Volatile private var version: OpenCodeApiVersion? = null
    @Volatile private var sessionId: String? = agent.remoteSessionId
    @Volatile private var connected = false
    /** Updated by `/model`; v1 carries it on each prompt, v2 switches the session. */
    @Volatile private var currentModel: String? = agent.model
    @Volatile private var sseThread: Thread? = null
    /** Forms waiting for a reply, keyed by the OpenCode form id shown in the UI. */
    private val pendingForms = ConcurrentHashMap<String, AgentForm>()
    /**
     * Ids the server settled while the reconnect hydration list was being read.
     * A list captured just before a reply must not resurrect an answered card.
     */
    private val resolvedApprovalIds: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    override val events: Flow<AgentEvent> = sink.events
    override val remoteSessionId: String? get() = sessionId

    override suspend fun connect() = withContext(Dispatchers.IO) {
        if (connected) return@withContext
        val resolved = ssh.exec(
            sshSession,
            AgentCommandBuilder.resolveWorkspace(agent.workspace),
            timeoutMs = 10_000,
        )
        if (resolved.exitStatus != 0 || resolved.stdout.isBlank()) {
            throw AgentException(
                "Working directory is not accessible: ${resolved.stderr.ifBlank { resolved.stdout }}"
            )
        }
        val workspace = resolved.stdout.trim()
        val remote = AgentBinaryResolver.resolveOrThrow(ssh, sshSession, agent.harness)
        val started = OpenCodeServerProcess(
            ssh,
            sshSession,
            workspace,
            sink,
            agent.id,
            remote.binaryPath,
            remote.loginPath,
            onServerClosed = {
                reportTransportClosed("OpenCode server process closed")
            },
        ).start()
        server = started
        var http: OpenCodeHttpClient? = null
        try {
            server = started
            val httpClient = OpenCodeHttpClient(started.baseUrl, started.password)
            http = httpClient
            client = httpClient
            // The listening line is printed just before the HTTP layer is
            // necessarily able to answer; give it a short bounded window rather
            // than failing a healthy server because of a startup race.
            var apiVersion: OpenCodeApiVersion? = null
            val deadline = System.currentTimeMillis() + 10_000L
            while (apiVersion == null && System.currentTimeMillis() < deadline) {
                apiVersion = when {
                    httpClient.probe("/api/info") -> OpenCodeApiVersion.V2
                    httpClient.probe("/session") -> OpenCodeApiVersion.V1
                    else -> null
                }
                if (apiVersion == null) delay(250L)
            }
            val detectedVersion = apiVersion ?: throw AgentException(
                "OpenCode server is not a supported API (neither /api/info nor /session answered)"
            )
            version = detectedVersion
            if (detectedVersion == OpenCodeApiVersion.V1 && agent.permissionMode != AgentPermissionMode.ASK) {
                sink.offer(
                    AgentEvent.Status(
                        text = when (agent.permissionMode) {
                            AgentPermissionMode.PLAN ->
                                "The OpenCode v1 API has no plan-agent selection; using the default agent"
                            AgentPermissionMode.ACCEPT_EDITS ->
                                "The OpenCode v1 API cannot apply session edit permissions; using the default policy"
                            AgentPermissionMode.ASK -> ""
                        },
                        kind = when (agent.permissionMode) {
                            AgentPermissionMode.PLAN -> AgentStatusKind.OPENCODE_V1_PLAN
                            AgentPermissionMode.ACCEPT_EDITS -> AgentStatusKind.OPENCODE_V1_EDIT
                            AgentPermissionMode.ASK -> null
                        },
                    )
                )
            }
            val id = ensureSession(httpClient, detectedVersion, workspace)
            sessionId = id
            applyModel(httpClient, detectedVersion, id)
            // The session info is authoritative when it reports a model: a
            // failed switch falls back to the server default, and the details
            // row must not keep advertising the requested model.
            val actualModel = runCatching {
                httpClient.request(
                    "GET",
                    OpenCodeProtocol.sessionPath(detectedVersion, id),
                )
            }.getOrNull()?.let {
                OpenCodeProtocol.sessionModelFromResponse(detectedVersion, it)
            }
            sink.offer(
                AgentEvent.SessionStarted(
                    remoteSessionId = id,
                    model = actualModel ?: agent.model,
                )
            )
            connected = true
            sseThread = Thread({
                httpClient.streamEvents(
                    path = OpenCodeProtocol.eventPath(detectedVersion),
                    onJson = ::onEvent,
                    onClosed = { failure ->
                        reportTransportClosed(
                            "OpenCode event stream closed" +
                                failure?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
                        )
                    },
                )
            }, "screenlink-opencode-sse").apply {
                isDaemon = true
                start()
            }
            // The server writes server.connected as the first SSE frame. Do not
            // declare the session connected before that frame arrives: a prompt
            // sent into a stream that is still opening would lose its early
            // output (OpenCode does not replay past events).
            val streamReady = withTimeoutOrNull(5_000L) { sseReady.await() }
            if (streamReady == null) {
                throw AgentException("OpenCode event stream did not become ready")
            }
            // OpenCode does not replay approvals that were already pending when
            // the event stream opened. Ask for the current lists after the
            // stream is live so a reconnect can answer an old request.
            hydratePending(httpClient, detectedVersion, id)
        } catch (e: Exception) {
            runCatching { http?.close() }
            client = null
            runCatching { started.close() }
            server = null
            version = null
            connected = false
            throw e
        }
    }

    override suspend fun sendPrompt(text: String) = withContext(Dispatchers.IO) {
        val http = client ?: throw AgentException("OpenCode session is not connected")
        val id = sessionId ?: throw AgentException("OpenCode session id is missing")
        val apiVersion = version ?: throw AgentException("OpenCode API version is unknown")
        http.request(
            "POST",
            OpenCodeProtocol.promptPath(apiVersion, id),
            OpenCodeProtocol.promptBody(apiVersion, text, currentModel),
        )
        Unit
    }

    override suspend fun respondApproval(id: String, decision: ApprovalDecision) =
        withContext(Dispatchers.IO) {
            val http = client ?: throw AgentException("OpenCode session is not connected")
            val session = sessionId ?: throw AgentException("OpenCode session id is missing")
            val apiVersion = version ?: throw AgentException("OpenCode API version is unknown")
            http.request(
                "POST",
                OpenCodeProtocol.permissionReplyPath(apiVersion, session, id),
                OpenCodeProtocol.permissionReplyBody(apiVersion, decision),
            )
            Unit
        }

    override suspend fun respondForm(
        id: String,
        answers: Map<String, AgentFormValue>,
    ) = withContext(Dispatchers.IO) {
        if (!connected) throw AgentException("OpenCode session is not connected")
        val http = client ?: throw AgentException("OpenCode session is not connected")
        val session = sessionId ?: throw AgentException("OpenCode session id is missing")
        val apiVersion = version ?: throw AgentException("OpenCode API version is unknown")
        val path = OpenCodeProtocol.formReplyPath(apiVersion, session, id)
            ?: throw AgentException("OpenCode v1 does not support forms")
        val form = pendingForms[id]
            ?: throw AgentException("This OpenCode form is no longer pending")
        // Apply defaults for hidden fields and drop stale conditional answers
        // before validating. The server validates again.
        val complete = AgentFormValidation.completeAnswers(form, answers)
        AgentFormValidation.validate(form, complete)?.let { problem ->
            throw AgentException(
                "OpenCode form answer is invalid: ${problem.fieldKey} (${problem.error.name})"
            )
        }
        // Send first: a failed write must leave the form pending for a retry.
        http.request("POST", path, OpenCodeProtocol.formReplyBody(complete))
        pendingForms.remove(id)
        // A reconnect hydration list captured just before this reply must not
        // resurrect an answered form.
        resolvedApprovalIds.add(id)
        Unit
    }

    override suspend fun cancelForm(id: String) = withContext(Dispatchers.IO) {
        if (!connected) throw AgentException("OpenCode session is not connected")
        val http = client ?: throw AgentException("OpenCode session is not connected")
        val session = sessionId ?: throw AgentException("OpenCode session id is missing")
        val apiVersion = version ?: throw AgentException("OpenCode API version is unknown")
        val path = OpenCodeProtocol.formCancelPath(
            apiVersion,
            session,
            id,
            "Cancelled in ScreenLink",
        ) ?: throw AgentException("OpenCode v1 does not support forms")
        http.request("DELETE", path, null)
        pendingForms.remove(id)
        resolvedApprovalIds.add(id)
        Unit
    }

    override suspend fun remoteIsAlive(): Boolean = withContext(Dispatchers.IO) {
        // The server lives in the same detached Screen session as a harness.
        screen.isAlive()
    }

    override suspend fun interrupt() = withContext(Dispatchers.IO) {
        val http = client ?: return@withContext
        val id = sessionId ?: return@withContext
        val apiVersion = version ?: return@withContext
        http.request("POST", OpenCodeProtocol.interruptPath(apiVersion, id), null)
        Unit
    }

    override suspend fun runCommand(name: String, args: String) = withContext(Dispatchers.IO) {
        val http = client ?: throw AgentException("OpenCode session is not connected")
        val id = sessionId ?: throw AgentException("OpenCode session id is missing")
        val apiVersion = version ?: throw AgentException("OpenCode API version is unknown")
        when (name) {
            "models" -> {
                // A single read is not enough: the server answers its own catalogue
                // route with an empty list for the first seconds after it starts.
                val models = OpenCodeProtocol.modelsWithRetry(pause = { delay(it) }) {
                    requestWithFallback(
                        http,
                        "GET",
                        OpenCodeProtocol.modelsPath(apiVersion),
                        OpenCodeProtocol.modelsFallbackPath(apiVersion),
                    )
                }
                if (models.isEmpty()) {
                    // Every read came back empty. That may be the truth (no provider
                    // is enabled for this location) or a server that is still cold,
                    // so the notice says what was observed and what would settle it,
                    // rather than asserting the user has no models.
                    sink.offer(
                        AgentEvent.Status(
                            text = "OpenCode reported no chat models for this location; " +
                                "if the server has just started, try /models again"
                        )
                    )
                } else {
                    sink.offer(
                        AgentEvent.ModelChoices(
                            models = models.map { model ->
                                AgentModelChoice(id = model.ref, label = model.label)
                            },
                            current = currentModel,
                        )
                    )
                }
            }
            "model" -> {
                val model = args.trim()
                if (model.isEmpty()) {
                    val current = currentModel
                    sink.offer(
                        AgentEvent.Status(
                            text = if (current.isNullOrBlank()) {
                                "OpenCode is using its default model; use /model <provider/model> to switch"
                            } else {
                                "OpenCode is using $current; use /model <provider/model> to switch"
                            },
                        )
                    )
                    return@withContext
                }
                if (OpenCodeProtocol.modelRef(model) == null) {
                    throw AgentException("OpenCode model ids are provider/model; usage: /model <provider/model>")
                }
                if (apiVersion == OpenCodeApiVersion.V2) {
                    val path = OpenCodeProtocol.modelSwitchPath(apiVersion, id)
                        ?: throw AgentException("This OpenCode server cannot switch models")
                    http.request(
                        "POST",
                        path,
                        OpenCodeProtocol.modelSwitchBody(model)
                            ?: throw AgentException("OpenCode model id is invalid"),
                    )
                }
                // v1 carries the model on each prompt, so updating the field
                // is the switch; v2 has now also updated the session itself.
                currentModel = model
                sink.offer(
                    AgentEvent.Status(
                        text = "OpenCode will use $model",
                        kind = AgentStatusKind.SLASH_MODEL_SWITCHED,
                        arg1 = model,
                    )
                )
            }
            "compact" -> {
                val model = currentModel ?: sessionModel(http, apiVersion, id)
                if (model.isNullOrBlank()) {
                    throw AgentException(
                        "OpenCode summarize needs a model; set one with /model <provider/model> first"
                    )
                }
                val body = OpenCodeProtocol.summarizeBody(model)
                    ?: throw AgentException("OpenCode model id is invalid: $model")
                requestWithFallback(
                    http,
                    "POST",
                    OpenCodeProtocol.summarizePath(apiVersion, id),
                    OpenCodeProtocol.summarizeFallbackPath(apiVersion, id),
                    body,
                )
                sink.offer(
                    AgentEvent.Status(
                        text = "OpenCode is compacting the conversation",
                        kind = AgentStatusKind.OPENCODE_COMPACTING,
                    )
                )
            }
            "share" -> {
                val body = requestWithFallback(
                    http,
                    "POST",
                    OpenCodeProtocol.sharePath(apiVersion, id),
                    OpenCodeProtocol.shareFallbackPath(apiVersion, id),
                    null,
                )
                val url = OpenCodeProtocol.shareUrlFromResponse(body)
                if (url == null) {
                    sink.offer(
                        AgentEvent.Status(
                            text = "OpenCode shared the session but reported no link",
                        )
                    )
                } else {
                    sink.offer(
                        AgentEvent.Status(
                            text = "Share link: $url",
                            kind = AgentStatusKind.SLASH_SHARE_LINK,
                            arg1 = url,
                        )
                    )
                }
            }
            "unshare" -> {
                requestWithFallback(
                    http,
                    "DELETE",
                    OpenCodeProtocol.sharePath(apiVersion, id),
                    OpenCodeProtocol.shareFallbackPath(apiVersion, id),
                    null,
                )
                sink.offer(
                    AgentEvent.Status(text = "OpenCode removed the share link for this session")
                )
            }
            "diff" -> {
                val body = requestWithFallback(
                    http,
                    "GET",
                    OpenCodeProtocol.diffPath(apiVersion, id),
                    OpenCodeProtocol.diffFallbackPath(apiVersion, id),
                )
                val diffs = OpenCodeProtocol.diffsFromResponse(body)
                diffs.forEach { diff ->
                    sink.offer(AgentEvent.Diff(path = diff.path, patch = diff.patch))
                }
                sink.offer(
                    AgentEvent.Status(
                        text = if (diffs.isEmpty()) {
                            "OpenCode reported no file changes for this session"
                        } else {
                            "OpenCode reported ${diffs.size} changed file(s)"
                        },
                        kind = if (diffs.isEmpty()) {
                            AgentStatusKind.SLASH_DIFF_NONE
                        } else {
                            AgentStatusKind.SLASH_DIFF_COUNT
                        },
                        arg1 = diffs.size.toString(),
                    )
                )
            }
            else -> throw AgentException("OpenCode does not support the /$name command")
        }
    }

    /**
     * Try the version-native route, then the compatibility route when the
     * server 404s. A non-404 failure is real and propagates.
     */
    private fun requestWithFallback(
        http: OpenCodeHttpClient,
        method: String,
        path: String,
        fallbackPath: String?,
        body: String? = null,
    ): JSONObject = try {
        http.request(method, path, body)
    } catch (e: Exception) {
        if (fallbackPath == null || !e.isNotFound()) throw e
        http.request(method, fallbackPath, body)
    }

    /** The model the server reports for this session, if any. */
    private fun sessionModel(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
        sessionId: String,
    ): String? = runCatching {
        OpenCodeProtocol.sessionModelFromResponse(
            apiVersion,
            http.request("GET", OpenCodeProtocol.sessionPath(apiVersion, sessionId)),
        )
    }.getOrNull()

    /**
     * One fatal transport failure per session. The server-process watcher and
     * the SSE reader can both notice the same death; the first report wins.
     */
    private fun reportTransportClosed(message: String) {
        if (closed.get() || !transportClosed.compareAndSet(false, true)) return
        sseReady.completeExceptionally(AgentException(message))
        sink.offer(AgentEvent.Error(message = message))
        sink.close()
        connected = false
    }

    override fun terminateRemote() {
        runCatching { server?.terminateRemote() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pendingForms.clear()
        resolvedApprovalIds.clear()
        sseThread?.interrupt()
        sseThread = null
        runCatching { client?.close() }
        client = null
        runCatching { server?.close() }
        server = null
        connected = false
    }

    private fun ensureSession(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
        workspace: String,
    ): String {
        val existing = sessionId
        if (!existing.isNullOrBlank()) {
            val exists = when (apiVersion) {
                OpenCodeApiVersion.V1 -> http.probe("/session/${OpenCodeProtocol.encodePath(existing)}")
                OpenCodeApiVersion.V2 -> http.probe("/api/session/${OpenCodeProtocol.encodePath(existing)}")
            }
            if (exists) return existing
            sink.offer(
                AgentEvent.Status(
                    text = "The previous OpenCode session was not found; starting a new one",
                    kind = AgentStatusKind.OPENCODE_PREVIOUS_SESSION_MISSING,
                )
            )
        }
        val response = http.request(
            "POST",
            OpenCodeProtocol.createSessionPath(apiVersion),
            OpenCodeProtocol.createSessionBody(
                apiVersion,
                title = agent.title,
                workspace = workspace,
                permissionMode = agent.permissionMode,
                model = agent.model,
            ),
        )
        return OpenCodeProtocol.sessionIdFromCreateResponse(apiVersion, response)
            ?: throw AgentException("OpenCode did not return a session id")
    }

    private fun applyModel(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
        sessionId: String,
    ) {
        val model = agent.model?.trim().orEmpty()
        if (model.isEmpty()) return
        if (apiVersion == OpenCodeApiVersion.V1) {
            // v1 carries the model on each prompt, not on the session.
            if (OpenCodeProtocol.v1ModelRef(model) == null) {
                sink.offer(
                    AgentEvent.Status(
                        text = "OpenCode uses provider/model model ids; keeping the harness default",
                        kind = AgentStatusKind.OPENCODE_MODEL_DEFAULT,
                    )
                )
            }
            return
        }
        val path = OpenCodeProtocol.modelSwitchPath(apiVersion, sessionId)
        val body = OpenCodeProtocol.modelSwitchBody(model)
        if (path == null || body == null) {
            sink.offer(
                AgentEvent.Status(
                    text = "OpenCode uses provider/model model ids; keeping the harness default",
                    kind = AgentStatusKind.OPENCODE_MODEL_DEFAULT,
                )
            )
            return
        }
        runCatching {
            http.request("POST", path, body)
        }.onFailure {
            val detail = it.message ?: "unknown error"
            sink.offer(
                AgentEvent.Status(
                    text = "OpenCode could not switch model: $detail",
                    kind = AgentStatusKind.OPENCODE_MODEL_SWITCH_FAILED,
                    arg1 = detail,
                )
            )
        }
    }

    private fun onEvent(json: JSONObject) {
        if (json.optString("type") == "server.connected") {
            sseReady.complete(Unit)
        }
        val eventSession = OpenCodeProtocol.eventSessionId(json)
        val current = sessionId
        if (eventSession != null && current != null && eventSession != current) return
        val apiVersion = version ?: return
        val http = client
        val events = OpenCodeProtocol.parseEvent(apiVersion, json)
        for (event in events) {
            when (event) {
                is AgentEvent.Status -> {
                    if (event.kind == AgentStatusKind.OPENCODE_FORM_UNSUPPORTED) {
                        if (http != null && current != null) {
                            // The protocol marked the form unrenderable. Cancel
                            // it so the remote turn can continue, then report
                            // the localized status only after the DELETE worked.
                            cancelUnsupportedForm(
                                http,
                                apiVersion,
                                current,
                                event.arg1,
                                event.arg2.orEmpty(),
                            )
                        } else {
                            sink.offer(
                                AgentEvent.Error(
                                    message = "OpenCode form could not be cancelled: " +
                                        "the session is not connected",
                                    terminal = false,
                                )
                            )
                        }
                    } else {
                        sink.offer(event)
                    }
                }
                is AgentEvent.ApprovalRequest -> {
                    if (event.approval.kind == AgentApprovalKind.FORM) {
                        event.approval.form?.let { pendingForms[it.id] = it }
                    }
                    sink.offer(event)
                }
                is AgentEvent.ApprovalResolved -> {
                    resolvedApprovalIds.add(event.approvalId)
                    pendingForms.remove(event.approvalId)
                    sink.offer(event)
                }
                is AgentEvent.Error -> {
                    sink.offer(event)
                    Log.w(TAG, "OpenCode reported an error event")
                }
                else -> sink.offer(event)
            }
        }
    }

    /**
     * Hydrate approvals that were already pending before this SSE connection
     * opened. OpenCode lists only pending forms/permissions, so anything the
     * server settled before the list is simply absent; anything settled while
     * the list was in flight is filtered through [resolvedApprovalIds].
     */
    private fun hydratePending(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
        sessionId: String,
    ) {
        try {
            val permissions = http.requestArray(
                "GET",
                OpenCodeProtocol.permissionListPath(apiVersion, sessionId),
            )
            for (i in 0 until permissions.length()) {
                val request = permissions.optJSONObject(i) ?: continue
                if (apiVersion == OpenCodeApiVersion.V1 &&
                    (request.opt("sessionID") as? String) != sessionId
                ) {
                    continue
                }
                val approval = OpenCodeProtocol.permissionRequestFromJson(request) ?: continue
                if (approval.id in resolvedApprovalIds) continue
                sink.offer(AgentEvent.ApprovalRequest(approval = approval))
            }
        } catch (e: Exception) {
            // Older v1 servers may not expose the global pending-permission
            // list. A 404 means "nothing to hydrate", not a broken session.
            if (e.isNotFound()) {
                Log.i(TAG, "OpenCode server has no pending-permission endpoint")
            } else {
                sink.offer(
                    AgentEvent.Error(
                        message = "Could not load pending OpenCode permission requests: " +
                            (e.message ?: "unknown error"),
                        terminal = false,
                    )
                )
            }
        }

        val formListPath = OpenCodeProtocol.formListPath(apiVersion, sessionId) ?: return
        try {
            val body = http.request("GET", formListPath)
            val forms = body.optJSONArray("data") ?: JSONArray()
            for (i in 0 until forms.length()) {
                val formJson = forms.optJSONObject(i) ?: continue
                when (val parsed = OpenCodeProtocol.parseForm(formJson)) {
                    is OpenCodeProtocol.FormParse.Supported -> {
                        val form = parsed.form
                        if (form.id in resolvedApprovalIds) continue
                        pendingForms[form.id] = form
                        sink.offer(
                            AgentEvent.ApprovalRequest(
                                approval = AgentApproval(
                                    id = form.id,
                                    title = form.title,
                                    description = form.message,
                                    kind = AgentApprovalKind.FORM,
                                    form = form,
                                    allowSession = false,
                                )
                            )
                        )
                    }
                    is OpenCodeProtocol.FormParse.Unsupported -> {
                        // It may have been answered/cancelled while the list was
                        // in flight; do not turn that into a spurious error.
                        if (parsed.id != null && parsed.id in resolvedApprovalIds) continue
                        cancelUnsupportedForm(
                            http,
                            apiVersion,
                            sessionId,
                            parsed.id,
                            parsed.detail,
                        )
                    }
                }
            }
        } catch (e: Exception) {
            // A v2 server built before the form API has no pending-form route.
            if (e.isNotFound()) {
                Log.i(TAG, "OpenCode server has no pending-form endpoint")
            } else {
                sink.offer(
                    AgentEvent.Error(
                        message = "Could not load pending OpenCode forms: " +
                            (e.message ?: "unknown error"),
                        terminal = false,
                    )
                )
            }
        }
    }

    /**
     * A form ScreenLink cannot render must be cancelled instead of left parked.
     * The cancel message is ordinary model-facing feedback, so the turn can
     * continue without the user opening a terminal.
     */
    private fun cancelUnsupportedForm(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
        sessionId: String,
        formId: String?,
        detail: String,
    ) {
        // This runs off the SSE reader: a slow DELETE must not hold back the
        // agent's streamed output.
        Thread({
            if (formId == null) {
                if (!closed.get()) {
                    sink.offer(
                        AgentEvent.Status(
                            text = "OpenCode form is not supported and was cancelled",
                            kind = AgentStatusKind.OPENCODE_FORM_UNSUPPORTED,
                            arg1 = "unknown",
                            arg2 = detail,
                        )
                    )
                }
                return@Thread
            }
            val path = OpenCodeProtocol.formCancelPath(
                apiVersion,
                sessionId,
                formId,
                "ScreenLink cannot render this form",
            )
            if (path == null) {
                if (!closed.get()) {
                    sink.offer(
                        AgentEvent.Error(
                            message = "OpenCode form $formId cannot be cancelled " +
                                "on this API version",
                            terminal = false,
                        )
                    )
                }
                return@Thread
            }
            runCatching { http.request("DELETE", path, null) }
                .onSuccess {
                    pendingForms.remove(formId)
                    resolvedApprovalIds.add(formId)
                    if (!closed.get()) {
                        sink.offer(
                            AgentEvent.Status(
                                text = "OpenCode form is not supported and was cancelled",
                                kind = AgentStatusKind.OPENCODE_FORM_UNSUPPORTED,
                                arg1 = formId,
                                arg2 = detail,
                            )
                        )
                    }
                }
                .onFailure { e ->
                    if (!closed.get()) {
                        sink.offer(
                            AgentEvent.Error(
                                message = "OpenCode form $formId could not be cancelled: " +
                                    (e.message ?: "unknown error"),
                                terminal = false,
                            )
                        )
                    }
                }
        }, "screenlink-opencode-form-cancel").apply { isDaemon = true }.start()
    }

    private fun Exception.isNotFound(): Boolean =
        message?.contains("HTTP 404") == true
}
