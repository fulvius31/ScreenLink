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
    private val vpnSafe: Boolean = true,
) : AgentAdapter {

    companion object {
        private const val TAG = "OpenCodeAgent"

        /** A child session's history is read whole, unlike the parent's tail. */
        private const val CHILD_HISTORY_LIMIT = 200

        /**
         * Events that change what this session has running in the background:
         * a report queued for the agent, and the end of the turn that started
         * the work. Reading the job list after either keeps the panel honest
         * without polling the server.
         */
        private val JOBS_REFRESH_EVENTS = setOf(
            "session.inbox.enqueued",
            "session.inbox.delivered",
            "session.inbox.cancelled",
            "session.execution.succeeded",
        )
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
    /** The resolved remote directory, kept so `/clear` can create its replacement. */
    @Volatile private var remoteWorkspace: String? = null
    @Volatile private var connected = false
    /** Updated by `/model`; v1 carries it on each prompt, v2 switches the session. */
    @Volatile private var currentModel: String? = agent.model
    @Volatile private var sseThread: Thread? = null
    /** Forms waiting for a reply, keyed by the OpenCode form id shown in the UI. */
    private val pendingForms = ConcurrentHashMap<String, AgentForm>()

    /**
     * Per-turn token accounting for the v2 stream. `parseEvent` is stateless,
     * so the adapter owns the accumulation and attaches the result to the
     * turn's boundary when it ends.
     */
    private val turnUsage = OpenCodeTurnUsage()

    /**
     * The newest catalogue read. Its `limit.context` values back the context
     * indicator: the step's model ref names the entry whose window is shown.
     * Empty until the first read succeeds; the indicator then stays silent
     * rather than guessing a window.
     */
    @Volatile private var knownModels: List<OpenCodeProtocol.OpenCodeModel> = emptyList()
    /**
     * Ids the server settled while the reconnect hydration list was being read.
     * A list captured just before a reply must not resurrect an answered card.
     */
    private val resolvedApprovalIds: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    /**
     * Set once this server 404s the job list. The route is experimental, so the
     * answer may simply not exist here; asking again on every event would pay
     * for a request that is already known to fail.
     */
    private val jobsRouteMissing = AtomicBoolean(false)

    /**
     * Commands this server refused because the route does not exist on it. Measured
     * on the request rather than inferred from a version number: the v2 line has
     * moved routes around between builds, and a guess would hide a command this
     * server does answer. The composer stops offering them, and a typed one is
     * refused with the sentence instead of a second pair of round trips.
     */
    private val routeMisses = ConcurrentHashMap.newKeySet<String>()

    /**
     * The last history snapshot this run published, so the same answer is not sent
     * down the sink twice. `connect()` reads the message page twice on purpose (once
     * before the stream opens, once after the handshake), and opening a transcript
     * reads it again; a repeat is not a new event - it grows the persisted log, and
     * for a session whose transcript is not loaded in memory it rewrites the row's
     * status while a turn is running.
     */
    private var lastHistorySnapshot: String? = null

    /** Last text+settled fingerprint offered per child message id. */
    private val hydratedChildMessages = java.util.concurrent.ConcurrentHashMap<String, String>()

    override val events: Flow<AgentEvent> = sink.events

    @Volatile override var transportBroke = false
        private set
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
        remoteWorkspace = workspace
        val remote = AgentBinaryResolver.resolveOrThrow(ssh, sshSession, agent.harness)
        val process = OpenCodeServerProcess(
            ssh,
            sshSession,
            workspace,
            sink,
            agent.id,
            remote.binaryPath,
            remote.loginPath,
            vpnSafe = vpnSafe,
            onServerClosed = {
                reportTransportClosed("OpenCode server process closed")
            },
        )
        // A session attached to a discovered server forwards its port instead
        // of starting a private one. App-owned servers re-read their password
        // from the owner's screen directory; external servers are probed
        // passwordless and a 401 below names the problem. A sub-agent child
        // borrows its parent's server the same way: the port comes from the
        // parent's recorded owner screen when the parent did not have an
        // explicit external port.
        val ownerScreen = agent.externalServerOwnerId?.let { ownerId ->
            AgentScreenChannel(ssh, sshSession, ownerId)
        }
        if (ownerScreen != null) {
            val ownerAlive = runCatching { ownerScreen.isAlive() }.getOrNull()
            if (ownerAlive != true) {
                throw AgentException(ownerUnavailableMessage())
            }
        }
        val ownerPort = if (agent.externalServerPort == null && ownerScreen != null) {
            ownerScreen.readFile("port")
                ?.trim()
                ?.toIntOrNull()
                ?.takeIf { it in 1..65535 }
        } else {
            null
        }
        val attachedPort = agent.externalServerPort ?: ownerPort
        val started = if (attachedPort != null) {
            val password = ownerScreen?.readFile("env")
                ?.let(OpenCodeInstanceScan::passwordFromEnv)
                .orEmpty()
            process.attachExisting(attachedPort, password, agent.externalServerOwnerId)
        } else {
            if (agent.parentSessionId != null && agent.externalServerOwnerId != null) {
                throw AgentException(
                    "The parent OpenCode server is no longer running; reconnect the parent session first"
                )
            }
            process.start()
        }
        server = started
        var http: OpenCodeHttpClient? = null
        try {
            server = started
            val httpClient = OpenCodeHttpClient(
                started.baseUrl,
                started.password,
                started.localAuthToken,
            )
            http = httpClient
            client = httpClient
            // A request that finds the app's OWN loopback port gone has proved the
            // local forward died. End the transport (quietly) so the runner's collect
            // finishes and the held-for-network pump re-attaches, instead of leaving
            // the row attached to a forward nothing is listening on.
            httpClient.onTransportLost = {
                transportBroke = true
                sink.close()
            }
            // The listening line is printed just before the HTTP layer is
            // necessarily able to answer; give it a short bounded window rather
            // than failing a healthy server because of a startup race.
            var reading: OpenCodeVersionReading = OpenCodeVersionReading.KeepPolling
            var info = OpenCodeProbeAnswer(null, false)
            var session = OpenCodeProbeAnswer(null, false)
            val deadline = System.currentTimeMillis() + 10_000L
            while (reading == OpenCodeVersionReading.KeepPolling &&
                System.currentTimeMillis() < deadline
            ) {
                info = httpClient.probeAnswer("/api/info")
                session = httpClient.probeAnswer("/session")
                if (httpClient.transportLost) {
                    // The probes could not even reach the app's own forward: this is
                    // a dead tunnel, not a server that lacks an API. Say that, and let
                    // the runner treat it as a path death (it re-dials).
                    throw AgentException(AgentStreamDeath.BROKE_MESSAGE)
                }
                reading = OpenCodeProtocol.readApiVersion(info, session)
                if (reading == OpenCodeVersionReading.KeepPolling) delay(250L)
            }
            if (httpClient.probeSawDeadTransport && reading == OpenCodeVersionReading.KeepPolling) {
                // The probes never got a byte through the forward, even after the
                // bounded startup window: the tunnel is dead, not the API. Re-dial.
                throw AgentException(AgentStreamDeath.BROKE_MESSAGE)
            }
            val detectedVersion = when (reading) {
                is OpenCodeVersionReading.Detected -> reading.version
                is OpenCodeVersionReading.RefusedPassword -> throw AgentException(
                    refusedPasswordMessage(
                        owned = started.owned,
                        parentChild = agent.parentSessionId != null,
                        ownerBorrowed = agent.externalServerOwnerId != null,
                        status = reading.status,
                    )
                )
                // Server up, neither API: say what it actually answered. That is a
                // version problem, a different diagnosis from "nothing is listening",
                // and the fix is different.
                else -> throw AgentException(
                    "OpenCode does not expose an API ScreenLink can use: " +
                        OpenCodeErrors.probeOutcome("/api/info", info.status) + ", " +
                        OpenCodeErrors.probeOutcome("/session", session.status)
                )
            }
            version = detectedVersion
            // A refusal later has to say which line ScreenLink settled on, or the
            // user cannot tell a wrong version from a wrong password.
            httpClient.detectedVersion = detectedVersion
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
            // The context indicator needs the catalogue's windows before the
            // first turn ends. A failed read leaves it silent; nothing else
            // about connecting depends on it.
            runCatching { refreshKnownModels(httpClient, detectedVersion) }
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
            // The SSE stream starts at "now" and does not replay what was produced
            // while the app was disconnected. Read the session's newest message
            // before opening it, so a turn that completed in the gap is repaired
            // in the transcript instead of staying a partial answer.
            hydrateOnConnect(httpClient, detectedVersion, id)
            connected = true
            sseThread = Thread({
                httpClient.streamEvents(
                    path = OpenCodeProtocol.eventPath(detectedVersion),
                    onJson = ::onEvent,
                    onClosed = { failure ->
                        // A stream that died with neither the client nor the user asking
                        // is the broken-tunnel signal the service re-attaches on - see
                        // [AgentAdapter.transportBroke]. A clean end (null) is the
                        // harness standing down and says nothing about the transport.
                        if (failure != null && !httpClient.isClosed && !closed.get()) {
                            transportBroke = true
                        }
                        // An unmapped transport failure needs the label; a
                        // sentence that already names the HTTP status explains
                        // itself and must not be buried behind "stream closed".
                        val detail = failure?.takeIf { it.isNotBlank() }
                        reportTransportClosed(
                            when {
                                // The JDK's loopback text names a port nobody chose and
                                // cannot act on; the honest sentence is that the agent's
                                // own tunnel died (the service localizes the same case).
                                AgentStreamDeath.isLocalForwardDeath(detail) ||
                                    detail == AgentStreamDeath.BROKE_MESSAGE -> AgentStreamDeath.BROKE_MESSAGE
                                detail != null && detail.startsWith("OpenCode answered") -> detail
                                else -> "OpenCode event stream closed" +
                                    (detail?.let { ": $it" }.orEmpty())
                            }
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
            // Read the history once more now that the stream is open: a turn that
            // completed between the first read and the stream handshake is not
            // replayed by SSE, and this second snapshot catches it. The timeline
            // merge makes the repeat idempotent.
            hydrateOnConnect(httpClient, detectedVersion, id)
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

    private fun ownerUnavailableMessage(): String =
        when {
            agent.parentSessionId != null ->
                "The parent OpenCode server is no longer running; reconnect the parent session first"
            agent.externalServerOwnerId != null ->
                "The OpenCode server belongs to another session that is no longer running; " +
                    "reconnect that owner session or start a new one"
            else -> "The OpenCode server owner session is no longer running"
        }

    override suspend fun remoteIsAlive(): Boolean = withContext(Dispatchers.IO) {
        // The server lives in the screen named by the owner when this row borrows
        // one (discovered instance or sub-agent child); only private own sessions
        // live under this row's own id. A passwordless external server has no screen
        // we own, so treat it as alive and let connect() probe it.
        val monitorId = agent.externalServerOwnerId
        when {
            monitorId != null -> AgentScreenChannel(ssh, sshSession, monitorId).isAlive()
            agent.externalServerPort != null -> true
            else -> screen.isAlive()
        }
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
        // This server has already answered 404 for both spellings of this command's
        // route. Asking again only repeats the failure, so the second attempt is
        // refused with what was measured; the composer has stopped offering it too.
        if (name in routeMisses) {
            throw AgentException(
                "This OpenCode server has no /$name route; both route spellings answered 404",
            )
        }
        when (name) {
            "models" -> {
                // A single read is not enough: the server answers its own catalogue
                // route with an empty list for the first seconds after it starts.
                val models = fetchModels(http, apiVersion, slashCommand = "models")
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
                val effortReset = apiVersion == OpenCodeApiVersion.V2 &&
                    agent.thinkingEffort != AgentThinkingEffort.DEFAULT
                sink.offer(
                    AgentEvent.Status(
                        text = if (effortReset) {
                            "OpenCode will use $model; the thinking effort resets " +
                                "to the model's default - set one again with " +
                                "/effort <level>"
                        } else {
                            "OpenCode will use $model"
                        },
                        kind = AgentStatusKind.SLASH_MODEL_SWITCHED,
                        arg1 = model,
                    )
                )
            }
            "effort" -> {
                // Measured on `opencode v2.4.2`: reasoning depth is a per-model
                // variant (`GET /api/model` carries
                // `variants: [{id, settings:{reasoningEffort}}]`), and the
                // session's model ref carries the chosen variant. The server
                // validates nothing - a variant no model defines answers 204 -
                // so the catalogue decides what may be sent, and a level it
                // does not offer is refused with what the model does offer.
                if (apiVersion == OpenCodeApiVersion.V1) {
                    throw AgentException(
                        "OpenCode v1 carries the model on each prompt and has no " +
                            "effort variants; /effort needs a v2 server",
                    )
                }
                val effort = AgentThinkingEffort.wireOrNull(args.trim())
                    ?: throw AgentException(
                        "OpenCode effort levels are " +
                            AgentThinkingEffort.offered.joinToString(", ") { it.id },
                    )
                val model = currentModel?.takeIf { it.isNotBlank() }
                    ?: sessionModel(http, apiVersion, id)
                if (model.isNullOrBlank()) {
                    throw AgentException(
                        "OpenCode has no model for this session; set one with " +
                            "/model <provider/model> first",
                    )
                }
                if (OpenCodeProtocol.modelRef(model) == null) {
                    throw AgentException("OpenCode model ids are provider/model")
                }
                val models = fetchModels(http, apiVersion)
                val entry = models.firstOrNull { it.ref == model.trim() }
                    ?: throw AgentException(
                        "OpenCode's catalogue does not list $model, so its effort " +
                            "support cannot be verified",
                    )
                val variant = OpenCodeProtocol.effortVariant(entry, effort)
                    ?: throw AgentException(
                        if (entry.variants.isEmpty()) {
                            "OpenCode model $model offers no effort variants on this server"
                        } else {
                            "OpenCode model $model offers effort: " +
                                entry.variants.joinToString(", ")
                        },
                    )
                val path = OpenCodeProtocol.modelSwitchPath(apiVersion, id)
                    ?: throw AgentException("This OpenCode server cannot switch models")
                http.request(
                    "POST",
                    path,
                    OpenCodeProtocol.modelSwitchBody(model, variant)
                        ?: throw AgentException("OpenCode model id is invalid"),
                )
                // The store reports the switch and persists the level once this
                // returns. The session now carries the variant, so every later
                // prompt runs with it until another /model switch drops it.
            }
            "compact" -> {
                // v2 asks for nothing but still needs a JSON object in the body; v1
                // wants to know which model writes the summary. Requiring a model on
                // v2 made `/compact` fail on servers that were perfectly able to
                // answer it, and sending no body at all made it fail with
                // `400 Expected object` on the ones that could.
                val body = if (OpenCodeProtocol.compactNeedsModel(apiVersion)) {
                    val model = currentModel ?: sessionModel(http, apiVersion, id)
                    if (model.isNullOrBlank()) {
                        throw AgentException(
                            "OpenCode v1 summarize needs a model; set one with /model <provider/model> first"
                        )
                    }
                    OpenCodeProtocol.summarizeBody(model)
                        ?: throw AgentException("OpenCode model id is invalid: $model")
                } else {
                    OpenCodeProtocol.compactBody(apiVersion)
                }
                requestWithFallback(
                    http,
                    "POST",
                    OpenCodeProtocol.compactPath(apiVersion, id),
                    OpenCodeProtocol.compactFallbackPath(apiVersion, id),
                    body,
                    slashCommand = "compact",
                )
                sink.offer(
                    AgentEvent.Status(
                        text = "OpenCode is compacting the conversation",
                        kind = AgentStatusKind.OPENCODE_COMPACTING,
                    )
                )
            }
            "btw" -> {
                // A side question, not a turn: the harness answers from the
                // session's context without adding the exchange to it, so the
                // answer goes to the transcript as an aside and never as an
                // assistant message.
                val question = args.trim()
                if (question.isEmpty()) throw AgentException("Ask something: /btw <question>")
                val path = OpenCodeProtocol.asidePath(apiVersion, id)
                    ?: throw AgentException(
                        "This OpenCode server has no side-question route; v1 servers cannot answer /btw"
                    )
                val text = OpenCodeProtocol.asideText(
                    http.request("POST", path, OpenCodeProtocol.asideBody(question))
                )
                if (text == null) throw AgentException("OpenCode returned no answer to /btw")
                sink.offer(AgentEvent.Aside(question = question, text = text))
            }
            "share" -> {
                val body = requestWithFallback(
                    http,
                    "POST",
                    OpenCodeProtocol.sharePath(apiVersion, id),
                    OpenCodeProtocol.shareFallbackPath(apiVersion, id),
                    null,
                    slashCommand = "share",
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
                    slashCommand = "unshare",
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
                    slashCommand = "diff",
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
            "jobs" -> refreshJobs(http, apiVersion, id, announceEmpty = true)
            "subagents" -> refreshSubagents(http, apiVersion, id)
            "background" -> {
                // Move this session's blocking tools into background observation.
                // Measured on v2.4.2: 204, no body, and an idle session is a no-op,
                // so an extra press cannot damage the turn.
                val path = OpenCodeProtocol.backgroundPath(apiVersion, id)
                    ?: throw AgentException(
                        "This OpenCode server cannot move work to the background; " +
                            "v1 servers have no background route"
                    )
                http.request("POST", path, null)
                refreshJobs(http, apiVersion, id, announceEmpty = true)
            }
            "clear" -> {
                // The TUI makes /clear an alias of /new, and the machine
                // equivalent is a replacement session on the same server: v2
                // creates it with POST /api/session, v1 with POST /session. The
                // old session is left on disk, not deleted; ScreenLink simply
                // stops listening to it, because the SSE filter follows sessionId.
                val dir = remoteWorkspace
                    ?: throw AgentException("OpenCode workspace is not resolved")
                val response = http.request(
                    "POST",
                    OpenCodeProtocol.createSessionPath(apiVersion),
                    OpenCodeProtocol.createSessionBody(
                        apiVersion,
                        title = agent.title,
                        workspace = dir,
                        permissionMode = agent.permissionMode,
                        model = currentModel ?: agent.model,
                    ),
                )
                val opened = OpenCodeProtocol.sessionIdFromCreateResponse(apiVersion, response)
                    ?: throw AgentException("OpenCode did not return a session id")
                sessionId = opened
                // The old session's pending forms and per-turn token state
                // belong to the conversation that just ended.
                pendingForms.clear()
                turnUsage.reset()
                lastHistorySnapshot = null
                sink.offer(
                    AgentEvent.SessionStarted(
                        remoteSessionId = opened,
                        model = OpenCodeProtocol.sessionModelFromResponse(apiVersion, response)
                            ?: currentModel
                            ?: agent.model,
                    )
                )
            }
            else -> throw AgentException("OpenCode does not support the /$name command")
        }
    }

    /**
     * Try the version-native route, then the compatibility route when the
     * server 404s. A non-404 failure is real and propagates.
     *
     * When both spellings miss for a slash command, the command is remembered as
     * unavailable on this server ([routeMisses]) so the composer stops advertising a
     * command that can only fail here.
     */
    private fun requestWithFallback(
        http: OpenCodeHttpClient,
        method: String,
        path: String,
        fallbackPath: String?,
        body: String? = null,
        slashCommand: String? = null,
    ): JSONObject = try {
        http.request(method, path, body)
    } catch (e: Exception) {
        if (fallbackPath == null || !e.isRouteMiss()) throw e
        try {
            http.request(method, fallbackPath, body)
        } catch (fallback: Exception) {
            // Both spellings missed. Quoting only the second one names a route the
            // user never asked ScreenLink to call, and hides that the version-native
            // route failed too.
            slashCommand?.let { routeMisses += it }
            throw AgentException(
                (fallback.message ?: "OpenCode refused the request") +
                    " - neither $path nor $fallbackPath is available on this server"
            )
        }
    }

    /**
     * Read the session's background jobs and publish them as one snapshot row.
     *
     * The route is marked experimental by the server, so a miss is not a broken
     * session: the first miss records that this server has no job view, says so
     * once, and stops asking. Everything else propagates as a normal failure the
     * transcript can show.
     */
    private fun refreshJobs(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
        sessionId: String,
        announceEmpty: Boolean,
    ) {
        val path = OpenCodeProtocol.jobsPath(apiVersion, sessionId)
            ?: throw AgentException(
                "This OpenCode server does not report background jobs; v1 servers have no job list"
            )
        if (jobsRouteMissing.get()) {
            if (announceEmpty) {
                sink.offer(
                    AgentEvent.Status(
                        text = "This OpenCode server does not report background jobs",
                        kind = AgentStatusKind.OPENCODE_JOBS_UNSUPPORTED,
                    )
                )
            }
            return
        }
        val jobs = try {
            OpenCodeProtocol.jobsFromJson(http.request("GET", path))
        } catch (e: Exception) {
            if (!e.isRouteMiss()) throw e
            jobsRouteMissing.set(true)
            sink.offer(
                AgentEvent.Status(
                    text = "This OpenCode server does not report background jobs",
                    kind = AgentStatusKind.OPENCODE_JOBS_UNSUPPORTED,
                )
            )
            return
        }
        // The snapshot replaces the previous card in place, never stacks with it.
        sink.offer(AgentEvent.BackgroundJobs(jobs = jobs))
        if (announceEmpty && jobs.isEmpty()) {
            sink.offer(
                AgentEvent.Status(
                    text = "OpenCode reported no background work for this session",
                    kind = AgentStatusKind.SLASH_JOBS_NONE,
                )
            )
        }
    }

    /**
     * List the child sessions this session spawned, walking the session list
     * by `parentID` level by level. The job list cannot answer this: on
     * v2.6.7 `GET /api/experimental/job` returns an empty array for every
     * session, finished subagents included, while `/api/session` keeps the
     * child sessions with their `parentID`, title, agent and outcome.
     * Descendants of children are included, as the job list's
     * `descendants=true` used to promise.
     */
    override suspend fun listSubagents() = withContext(Dispatchers.IO) {
        val http = client ?: throw AgentException("OpenCode session is not connected")
        val apiVersion = version ?: throw AgentException("OpenCode API version is unknown")
        val id = sessionId ?: throw AgentException("OpenCode session id is missing")
        loadSubagents(http, apiVersion, id)
    }

    /** Walk the session list by `parentID` level by level, descendants included. */
    private fun loadSubagents(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
        sessionId: String,
    ): List<AgentBackgroundJob> {
        val shown = ArrayList<AgentBackgroundJob>()
        val seen = HashSet<String>()
        var frontier = listOf(sessionId)
        while (frontier.isNotEmpty()) {
            val next = ArrayList<String>()
            for (parent in frontier) {
                val children = OpenCodeProtocol.subagentJobsFromSessionList(
                    http.request("GET", OpenCodeProtocol.sessionListPath(apiVersion, parent))
                )
                for (child in children) {
                    if (seen.add(child.id)) {
                        shown += child
                        next += child.id
                    }
                }
            }
            frontier = next
        }
        return shown
    }

    private fun refreshSubagents(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
        sessionId: String,
    ) {
        sink.publishSubagents(loadSubagents(http, apiVersion, sessionId), "OpenCode")
    }

    /**
     * Repair the transcript from the server's message page. This is the same
     * read `connect()` performs, exposed so opening a chat on an already-live
     * session can recover a turn that finished while the screen was away.
     */
    override suspend fun refreshHistory() = withContext(Dispatchers.IO) {
        val http = client ?: throw AgentException("OpenCode session is not connected")
        val apiVersion = version ?: throw AgentException("OpenCode API version is unknown")
        val id = sessionId ?: throw AgentException("OpenCode session id is missing")
        hydrateOnConnect(http, apiVersion, id)
    }

    /** The commands this server has already 404'd, measured rather than assumed. */
    override fun unavailableSlashCommands(): Set<String> = routeMisses.toSet()

    override suspend fun refreshBackgroundJobs() = withContext(Dispatchers.IO) {
        val http = client ?: throw AgentException("OpenCode session is not connected")
        val id = sessionId ?: throw AgentException("OpenCode session id is missing")
        val apiVersion = version ?: throw AgentException("OpenCode API version is unknown")
        refreshJobs(http, apiVersion, id, announceEmpty = true)
        Unit
    }

    override suspend fun cancelBackgroundJob(id: String) = withContext(Dispatchers.IO) {
        val http = client ?: throw AgentException("OpenCode session is not connected")
        val apiVersion = version ?: throw AgentException("OpenCode API version is unknown")
        val path = OpenCodeProtocol.jobCancelPath(apiVersion, id)
            ?: throw AgentException("This OpenCode server cannot cancel background jobs")
        // Measured on v2.4.2: 204, no body. The job's own end state arrives over
        // the event stream, so the row is refreshed after the request.
        http.request("POST", path, null)
        sessionId?.let { refreshJobs(http, apiVersion, it, announceEmpty = false) }
        Unit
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
        // Terminate is a full stop for this adapter too: do not stay connected=true
        // with a closed forward if a caller invokes terminateRemote standalone.
        if (!closed.get()) close()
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
            // A child session was spawned by its parent; minting a replacement
            // would point the child row at a conversation that never happened.
            // Fail instead, so the row stays honest about what the server has.
            if (agent.parentSessionId != null) {
                throw AgentException(
                    "The sub-agent session $existing no longer exists on the OpenCode server"
                )
            }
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

    private suspend fun applyModel(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
        sessionId: String,
    ) {
        // A child session already runs the agent and model its parent spawned;
        // forcing the parent's stored model onto it would rewrite its history.
        if (agent.parentSessionId != null) return
        val model = agent.model?.trim().orEmpty()
        if (apiVersion == OpenCodeApiVersion.V1) {
            // v1 carries the model on each prompt, not on the session.
            if (model.isNotEmpty() && OpenCodeProtocol.v1ModelRef(model) == null) {
                sink.offer(
                    AgentEvent.Status(
                        text = "OpenCode uses provider/model model ids; keeping the harness default",
                        kind = AgentStatusKind.OPENCODE_MODEL_DEFAULT,
                    )
                )
            }
            if (agent.thinkingEffort != AgentThinkingEffort.DEFAULT) {
                sink.offer(
                    AgentEvent.Status(
                        text = "OpenCode v1 carries the model on each prompt and has " +
                            "no effort variants; the selected thinking effort is ignored",
                    )
                )
            }
            return
        }
        // An effort level is a variant of the model, and the picker may choose
        // a level without naming a model, so the variant is validated against
        // whatever the server runs - the session's own model when none was
        // chosen here. The server validates nothing, so a level that cannot
        // be verified stays out of the request and the transcript says so.
        val effort = agent.thinkingEffort
        var target = model
        if (target.isEmpty() && effort != AgentThinkingEffort.DEFAULT) {
            target = sessionModel(http, apiVersion, sessionId).orEmpty()
        }
        if (target.isEmpty()) {
            if (effort != AgentThinkingEffort.DEFAULT) {
                sink.offer(
                    AgentEvent.Status(
                        text = "OpenCode reports no model for this session; the " +
                            "selected thinking effort is not applied",
                    )
                )
            }
            return
        }
        val variant = if (effort == AgentThinkingEffort.DEFAULT) {
            null
        } else {
            verifiedVariant(http, apiVersion, target, effort)
        }
        val path = OpenCodeProtocol.modelSwitchPath(apiVersion, sessionId)
        val body = OpenCodeProtocol.modelSwitchBody(target, variant)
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

    /**
     * The variant id for one effort level, measured against the server's own
     * catalogue, or null when the level cannot be verified or is not offered.
     * The v2 server validates nothing - a variant no model defines answers
     * `204` - so a level missing from the catalogue is never sent; every way
     * of failing says so in the transcript instead of silently dropping it.
     */
    private suspend fun verifiedVariant(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
        model: String,
        effort: AgentThinkingEffort,
    ): String? {
        val models = try {
            fetchModels(http, apiVersion)
        } catch (e: Exception) {
            sink.offer(
                AgentEvent.Status(
                    text = "OpenCode's model catalogue could not be read " +
                        "(${e.message ?: "unknown error"}); the selected thinking " +
                        "effort is not applied",
                )
            )
            return null
        }
        val entry = models.firstOrNull { it.ref == model }
        if (entry == null) {
            sink.offer(
                AgentEvent.Status(
                    text = "OpenCode's catalogue does not list $model; the selected " +
                        "thinking effort is not applied",
                )
            )
            return null
        }
        val variant = OpenCodeProtocol.effortVariant(entry, effort)
        if (variant == null) {
            sink.offer(
                AgentEvent.Status(
                    text = if (entry.variants.isEmpty()) {
                        "OpenCode model $model offers no effort variants; the " +
                            "selected thinking effort is not applied"
                    } else {
                        "OpenCode model $model offers effort " +
                            entry.variants.joinToString(", ") +
                            "; the selected thinking effort is not applied"
                    },
                )
            )
            return null
        }
        return variant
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
        // Background work announces itself through the inbox and through the end
        // of the turn it runs in. Refresh the job list when either lands so the
        // transcript says what is still running without the user asking.
        if (current != null && http != null &&
            json.optString("type") in JOBS_REFRESH_EVENTS && !jobsRouteMissing.get()
        ) {
            runCatching { refreshJobs(http, apiVersion, current, announceEmpty = false) }
                .onFailure { Log.w(TAG, "OpenCode background job list could not be refreshed") }
        }
        // Token accounting lives here because parseEvent is stateless: the
        // turn's context is its last step's tokens, and the window comes from
        // the catalogue for the model that step named.
        turnUsage.onEvent(json.optString("type"), json.optJSONObject("data") ?: json)
        val events = OpenCodeProtocol.parseEvent(apiVersion, json).map { event ->
            if (event is AgentEvent.TurnFinished) withTurnUsage(event) else event
        }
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
        // A boundary closes the turn's accounting; the next turn starts fresh
        // even if this server never sends another execution.started (a
        // reconnect that missed it must not inherit the previous turn's
        // totals into the next boundary).
        if (events.any { it is AgentEvent.TurnFinished }) turnUsage.reset()
    }

    /**
     * Attach the turn's measured tokens to its boundary. The window comes
     * from the catalogue for the model the last step named; when the stream
     * reported no tokens the boundary is left untouched, so no percentage is
     * ever shown against an invented window.
     */
    private fun withTurnUsage(event: AgentEvent.TurnFinished): AgentEvent.TurnFinished {
        val measured = turnUsage.toUsage(
            knownModels.firstOrNull { it.ref == turnUsage.modelRef }?.contextWindow
        ) ?: return event
        val base = event.usage
        return event.copy(
            usage = AgentUsage(
                inputTokens = base?.inputTokens ?: measured.inputTokens,
                outputTokens = base?.outputTokens ?: measured.outputTokens,
                reasoningTokens = base?.reasoningTokens ?: measured.reasoningTokens,
                costUsd = base?.costUsd ?: measured.costUsd,
                contextTokens = base?.contextTokens ?: measured.contextTokens,
                contextWindow = base?.contextWindow ?: measured.contextWindow,
            )
        )
    }

    /**
     * Read the model catalogue (retrying the cold-server empty page) and
     * remember it for the context indicator. The one read every command
     * that needs the catalogue shares.
     */
    private suspend fun fetchModels(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
        slashCommand: String? = null,
    ): List<OpenCodeProtocol.OpenCodeModel> {
        val models = OpenCodeProtocol.modelsWithRetry(pause = { delay(it) }) {
            requestWithFallback(
                http,
                "GET",
                OpenCodeProtocol.modelsPath(apiVersion),
                OpenCodeProtocol.modelsFallbackPath(apiVersion),
                slashCommand = slashCommand,
            )
        }
        knownModels = models
        return models
    }

    /**
     * Re-read the model catalogue so the context indicator can look the
     * window up. A failed read keeps the previous list: the indicator stays
     * silent rather than guessing a window.
     */
    private suspend fun refreshKnownModels(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
    ) {
        fetchModels(http, apiVersion)
    }

    /**
     * A child session's transcript is never seen by this device before it is
     * opened, so it needs the whole history, not just the newest answer. A
     * session the user started directly already accumulates its own transcript
     * live, and only the tail needs repairing.
     */
    private fun hydrateOnConnect(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
        sessionId: String,
    ) {
        if (agent.parentSessionId != null) {
            hydrateChildHistory(http, apiVersion, sessionId)
        } else {
            hydrateHistory(http, apiVersion, sessionId)
        }
    }

    /**
     * Recover a child session's full text history from the server's message
     * page, oldest first. Best-effort like [hydrateHistory]: a missing route
     * leaves the live stream as the only source, never a failed connect.
     * Re-reads re-offer only entries whose text or settled flag changed, so
     * a message still streaming on the first read repairs on the next one
     * instead of being suppressed by an ever-offered id.
     */
    private fun hydrateChildHistory(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
        sessionId: String,
    ) {
        val path = OpenCodeProtocol.messagesPath(apiVersion, sessionId)
        val messages = runCatching {
            http.requestArray(
                "GET",
                path + OpenCodeProtocol.messagesQuery(apiVersion, CHILD_HISTORY_LIMIT),
            )
        }.onFailure {
            Log.i(TAG, "OpenCode child history could not be read: ${it.message}")
        }.getOrNull() ?: return
        for (entry in OpenCodeHistory.transcript(messages)) {
            val fingerprint = "${entry.text}\u0001${entry.settled}"
            if (hydratedChildMessages[entry.id] == fingerprint) continue
            hydratedChildMessages[entry.id] = fingerprint
            if (entry.role == "user") {
                sink.offer(
                    AgentEvent.UserMessage(
                        eventId = entry.id,
                        at = System.currentTimeMillis(),
                        text = entry.text,
                        history = true,
                        fullHistory = true,
                    )
                )
            } else {
                sink.offer(
                    AgentEvent.AssistantMessage(
                        eventId = entry.id,
                        at = System.currentTimeMillis(),
                        text = entry.text,
                        streaming = !entry.settled,
                        history = true,
                        fullHistory = true,
                    )
                )
            }
        }
    }

    /**
     * Re-read the session's newest assistant message and offer it to the timeline.
     *
     * This is deliberately best-effort. The message route is part of the server's
     * public API, but an older server may not have it, may answer with the web app
     * instead of JSON, or may report no messages at all; none of those is a reason
     * to fail a reconnect. When it does answer, the timeline's own merge rule
     * decides whether the text extends a partial row or is already present.
     * Only an answer newer than the newest user message is offered: a previous
     * turn's answer is already in the local transcript, and appending it after
     * a new prompt would misorder the conversation.
     */
    private fun hydrateHistory(
        http: OpenCodeHttpClient,
        apiVersion: OpenCodeApiVersion,
        sessionId: String,
    ) {
        val path = OpenCodeProtocol.messagesPath(apiVersion, sessionId)
        val messages = runCatching {
            http.requestArray("GET", path + OpenCodeProtocol.messagesQuery(apiVersion))
        }.onFailure {
            // A reconnect must not turn a missing history route into a failed
            // session. The transcript is still what the app had; the next turn
            // will fill the gap if the route is unavailable.
            Log.i(TAG, "OpenCode session history could not be read: ${it.message}")
        }.getOrNull() ?: return
        val latest = OpenCodeHistory.currentAnswer(messages) ?: return
        // Same answer, same run: not a new event. A longer text or the completed
        // flag arriving is a different signature and still goes through.
        val signature = "${latest.id}|${latest.settled}|${latest.text}"
        if (signature == lastHistorySnapshot) return
        lastHistorySnapshot = signature
        sink.offer(
            AgentEvent.AssistantMessage(
                eventId = latest.id,
                // Stamp the recovered row with this device's clock, not the
                // server's `created` time: the chat screen shows device-local
                // message times, and host clock skew must not leak into them.
                // The server time stays in [OpenCodeHistory] only to decide
                // which server message belongs to the current turn.
                at = System.currentTimeMillis(),
                text = latest.text,
                streaming = !latest.settled,
                history = true,
            )
        )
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

    /**
     * A route this server does not have. A 405 belongs here as much as a 404: a v2
     * server refuses the **method** on a v1 path instead of 404ing it, which is how
     * a renamed route (`summarize` -> `compact`) actually presents itself.
     */
    private fun Exception.isRouteMiss(): Boolean =
        message?.contains("HTTP 404") == true || message?.contains("HTTP 405") == true
}


/**
 * User-facing 401 diagnosis based on who actually owns the server:
 * - `owned`: this session started (or re-attached) its own ScreenLink server.
 * - parentChild/ownerBorrowed: another session owns it, so restarting THIS row
 *   cannot change the password.
 * - otherwise: external passwordless server that unexpectedly requires auth.
 */
internal fun refusedPasswordMessage(
    owned: Boolean,
    parentChild: Boolean,
    ownerBorrowed: Boolean,
    status: Int,
): String = when {
    owned ->
        "The OpenCode server refused ScreenLink's password (HTTP $status on /api/info). " +
            "Stop the session and start it again so the server and ScreenLink use the same password."
    parentChild ->
        "The parent OpenCode server refused ScreenLink's password (HTTP $status on /api/info). " +
            "Stop and restart the parent session so the server and ScreenLink use the same password."
    ownerBorrowed ->
        "The OpenCode server owned by another session refused ScreenLink's password " +
            "(HTTP $status on /api/info). Stop and restart the owner session so the server " +
            "and ScreenLink use the same password."
    else ->
        "The external OpenCode server refused ScreenLink's request (HTTP $status on /api/info): " +
            "it requires a password. ScreenLink only attaches to passwordless external servers; " +
            "start it without a password or use a ScreenLink-owned session."
}
