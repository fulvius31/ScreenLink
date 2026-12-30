package com.sangiorgisrl.screenlink.agent

import android.util.Log
import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.SshClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Codex app-server adapter. One SSH exec channel carries newline-delimited
 * JSON-RPC 2.0; the channel is kept open for the life of the session so turns,
 * streaming deltas and approvals all travel over the same connection.
 */
class CodexAppServerAdapter(
    private val ssh: SshClient,
    private val sshSession: Session,
    private val agent: AgentSession,
    private val sink: AgentEventSink,
) : AgentAdapter {

    companion object {
        private const val TAG = "CodexAgent"
        private const val INIT_TIMEOUT_MS = 20_000L
        private const val REQUEST_TIMEOUT_MS = 20_000L
        private const val MAX_HISTORY_PAGES = 20
    }

    private val ids = RequestIds()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val approvalWireIds = ConcurrentHashMap<String, Any>()
    private val approvalMethods = ConcurrentHashMap<String, CodexApprovalMethod>()
    private val approvalParams = ConcurrentHashMap<String, JSONObject>()
    private val closed = AtomicBoolean(false)
    private var channel: SshLineChannel? = null
    /**
     * The detached remote harness this adapter attaches to; survives disconnects.
     *
     * A child thread still gets its own app-server/stdio channel: Codex app-server
     * speaks JSON-RPC over ONE stdin/stdout pair, and attaching a second reader to
     * the parent's screen would split the parent's lines (the one-reader-per-pipe
     * rule). Child threads are persisted by Codex and resumed by id in this
     * process; the parent transcript remains owned by the parent adapter.
     */
    private val screen = AgentScreenChannel(ssh, sshSession, agent.id)
    private var threadId: String? = agent.remoteSessionId
    private val turns = CodexTurnTracker()
    private var connected = false
    /** Updated by `/model`; applies to the next turn without reopening the thread. */
    @Volatile private var currentModel: String? = agent.model
    /**
     * Updated by `/effort`; rides the next `turn/start` as its effort override.
     * Seeded from the session's persisted choice, so a reconnect keeps it.
     */
    @Volatile private var currentEffort: String? = agent.thinkingEffort.wire
    /**
     * The latest `thread/tokenUsage/updated` of the current turn. codex 0.173.0
     * sends no usage on `turn/completed`, so this is the only token source and
     * it is merged into the turn's boundary when the turn ends. Reset on every
     * `turn/started` so a reading is never attributed to the wrong turn.
     */
    @Volatile private var turnTokenUsage: AgentUsage? = null

    override val events: Flow<AgentEvent> = sink.events
    override val remoteSessionId: String? get() = threadId

    override suspend fun connect() = withContext(Dispatchers.IO) {
        if (connected) return@withContext
        val workspace = resolveWorkspace()
        val remote = AgentBinaryResolver.resolveOrThrow(ssh, sshSession, agent.harness)
        // A detached harness from an earlier connection is the same process with
        // the same thread, so it is re-attached instead of restarted.
        val resumed = screen.isAlive()
        if (!resumed) {
            // A Codex profile is applied as `-c` overrides: `codex app-server`
            // rejects `--profile`, but the assignments the profile file layers are
            // exactly what `-c key=value` accepts.
            val configOverrides = agent.profile?.takeIf { it.isNotBlank() }?.let { profile ->
                if (!CodexProfiles.isValidName(profile)) {
                    throw AgentException(
                        "Codex profile names may only contain letters, digits, '.', '_' and '-'"
                    )
                }
                val toml = screen.readCodexProfile(profile)
                    ?: throw AgentException(
                        "Codex profile \"$profile\" was not found at " +
                            CodexProfiles.remotePathExpression(profile) +
                            " on the host"
                    )
                val parsed = CodexProfiles.overrides(toml)
                if (parsed.skipped > 0) {
                    sink.offer(
                        AgentEvent.Status(
                            text = "${parsed.skipped} setting(s) in the Codex profile were " +
                                "not applied: only single-line TOML values can be passed through",
                        )
                    )
                }
                parsed.args
            }.orEmpty() + agent.thinkingEffort.wire?.let { wire ->
                // The picker's effort rides the same `-c` lane as the profile:
                // `model_reasoning_effort` is the key the thread reads. It is
                // appended after the profile so an explicit choice wins over
                // whatever the profile file layered.
                listOf("model_reasoning_effort=$wire")
            }.orEmpty()
            screen.start(
                AgentCommandBuilder.codexAppServerScript(
                    workspace,
                    remote.binaryPath,
                    remote.loginPath,
                    configOverrides,
                )
            )
        }
        val exec = screen.attach()
        val lineChannel = SshLineChannel(exec)
        channel = lineChannel
        lineChannel.startReader(
            onLine = ::onLine,
            onError = { message ->
                // A single overlong line is dropped by SshLineChannel, but the
                // stream remains usable; do not turn a huge tool output into a
                // dead session. Transport exceptions are reported by onClosed,
                // which has the stderr tail and exit status.
                if (message.contains("overlong line")) {
                    sink.offer(AgentEvent.Error(message = message, terminal = false))
                }
            },
            onClosed = ::onClosed,
        )
        if (resumed) {
            // The harness already completed `initialize` and already owns this
            // thread; sending the handshake again on a live stream would be a
            // protocol error. Requests that were in flight when the connection
            // dropped are gone, but the turn itself kept running.
            if (agent.parentSessionId != null) {
                // A child row opened against its live parent still needs its
                // already-finished items hydrated into this device's transcript.
                hydrateChildHistory(threadId ?: agent.remoteSessionId.orEmpty())
            }
            sink.offer(
                AgentEvent.Status(
                    text = "Re-attached to the Codex harness that kept running",
                    kind = AgentStatusKind.SLASH_REATTACHED,
                )
            )
            connected = true
            return@withContext
        }
        val initId = ids.next()
        val init = request(
            CodexAppServerProtocol.initializeRequest(initId),
            initId.toString(),
            INIT_TIMEOUT_MS,
        )
        if (init.has("error")) throw AgentException("Codex initialization failed: ${errorText(init)}")
        lineChannel.sendLine(CodexAppServerProtocol.initializedNotification())

        val threadRequestId = ids.next()
        val threadResponse = if (!agent.remoteSessionId.isNullOrBlank()) {
            request(
                CodexAppServerProtocol.threadResumeRequest(
                    threadRequestId,
                    agent.remoteSessionId,
                    workspace,
                    agent.permissionMode,
                    // A child was spawned with whatever model its parent chose;
                    // the thread response already reports the actual model, so
                    // resuming must not rewrite it to the parent's.
                    model = if (agent.parentSessionId == null) agent.model else null,
                ),
                threadRequestId.toString(),
                REQUEST_TIMEOUT_MS,
            )
        } else {
            request(
                CodexAppServerProtocol.threadStartRequest(
                    threadRequestId,
                    agent.model,
                    workspace,
                    agent.permissionMode,
                ),
                threadRequestId.toString(),
                REQUEST_TIMEOUT_MS,
            )
        }
        if (threadResponse.has("error")) {
            throw AgentException("Codex could not open a thread: ${errorText(threadResponse)}")
        }
        val openedThread = CodexAppServerProtocol.threadIdFromResult(threadResponse)
            ?: agent.remoteSessionId
            ?: throw AgentException("Codex did not return a thread id")
        threadId = openedThread
        sink.offer(
            AgentEvent.SessionStarted(
                remoteSessionId = openedThread,
                model = CodexAppServerProtocol.modelFromThreadResult(threadResponse)
                    ?: agent.model,
            )
        )
        // A child thread's conversation already happened under its parent;
        // this device has never seen it, so load the persisted items before
        // declaring the session connected.
        if (agent.parentSessionId != null) {
            hydrateChildHistory(openedThread)
        }
        connected = true
    }

    /**
     * Recover a child thread's persisted items, oldest first. Best-effort:
     * a server without item pagination must not fail the attach, and the
     * live stream fills the rest. Pages are bounded so a huge thread cannot
     * stall the connect.
     */
    private suspend fun hydrateChildHistory(threadId: String) {
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        repeat(MAX_HISTORY_PAGES) {
            // Best-effort: request() throws on timeout/channel failure, and
            // that must not fail the attach — the live stream fills the rest.
            val response = runCatching {
                val requestId = ids.next()
                request(
                    CodexAppServerProtocol.threadItemsListRequest(requestId, threadId, cursor),
                    requestId.toString(),
                    REQUEST_TIMEOUT_MS,
                )
            }.getOrNull() ?: return
            if (response.has("error")) return
            val result = response.optJSONObject("result") ?: return
            val data = result.optJSONArray("data") ?: return
            for (event in CodexAppServerProtocol.historyEventsFromItems(data)) {
                // The same item can repeat across a page boundary; offering
                // it twice would duplicate a tool output. Tool events carry
                // fresh eventIds, so key them by kind + toolId (started and
                // finished share a toolId but are different events).
                val key = when (event) {
                    is AgentEvent.ToolStarted -> "started:${event.toolId}"
                    is AgentEvent.ToolOutput -> "output:${event.toolId}"
                    is AgentEvent.ToolFinished -> "finished:${event.toolId}"
                    else -> event.eventId
                }
                if (!seen.add(key)) continue
                sink.offer(event)
            }
            cursor = result.optString("nextCursor").takeIf { it.isNotBlank() } ?: return
        }
    }

    override suspend fun sendPrompt(text: String) = withContext(Dispatchers.IO) {
        val id = threadId ?: throw AgentException("Codex session is not connected")
        if (closed.get()) throw AgentException("Codex session is closed")
        val snapshot = turns.snapshot()
        if (snapshot.active) {
            val currentTurn = snapshot.turnId
                ?: throw AgentException("Codex is starting a turn; try sending again in a moment")
            val requestId = ids.next()
            val response = request(
                CodexAppServerProtocol.turnSteerRequest(requestId, id, text, currentTurn),
                requestId.toString(),
                REQUEST_TIMEOUT_MS,
            )
            if (response.has("error")) {
                throw AgentException("Codex could not accept the message: ${errorText(response)}")
            }
            val steeredTurn = response.optJSONObject("result")?.optString("turnId")
                ?.takeIf { it.isNotBlank() }
            turns.onSteerResponse(steeredTurn)
        } else {
            val requestId = ids.next()
            val response = request(
                CodexAppServerProtocol.turnStartRequest(requestId, id, text, currentModel, currentEffort),
                requestId.toString(),
                REQUEST_TIMEOUT_MS,
            )
            if (response.has("error")) {
                throw AgentException("Codex could not start a turn: ${errorText(response)}")
            }
            val startedTurn = response.optJSONObject("result")?.optJSONObject("turn")
                ?.optString("id")?.takeIf { it.isNotBlank() }
            // The turn/started and turn/completed notifications may have already
            // arrived while this response was in flight; the tracker ignores a
            // start for a turn it has seen finish.
            turns.onStartResponse(startedTurn)
        }
    }

    override suspend fun respondApproval(id: String, decision: ApprovalDecision) =
        withContext(Dispatchers.IO) {
            val wireId = approvalWireIds[id]
                ?: throw AgentException("This Codex approval is no longer pending")
            val method = approvalMethods[id]
                ?: throw AgentException("Codex did not identify the approval type")
            if (method == CodexApprovalMethod.USER_INPUT) {
                throw AgentException("This Codex request needs structured answers, not an approval")
            }
            val params = approvalParams[id]
            val lineChannel = channel ?: throw AgentException("Codex session is not connected")
            // Keep the pending maps until the write succeeds. If stdin is gone,
            // the card remains pending and the user can retry after reconnect.
            lineChannel.sendLine(
                CodexAppServerProtocol.approvalResponse(wireId, method, decision, params)
            )
            approvalWireIds.remove(id)
            approvalMethods.remove(id)
            approvalParams.remove(id)
            Unit
        }

    override suspend fun respondUserInput(
        id: String,
        answers: Map<String, List<String>>,
    ) = withContext(Dispatchers.IO) {
        val wireId = approvalWireIds[id]
            ?: throw AgentException("This Codex input request is no longer pending")
        val method = approvalMethods[id]
            ?: throw AgentException("Codex did not identify the request type")
        if (method != CodexApprovalMethod.USER_INPUT) {
            throw AgentException("This Codex request is an approval, not a question")
        }
        val params = approvalParams[id]
        val requiredIds = CodexAppServerProtocol.requiredQuestionIds(params)
        val normalized = answers.mapValues { (_, values) ->
            values.map { it.trim() }.filter { it.isNotEmpty() }
        }.filterValues { it.isNotEmpty() }
        if (requiredIds.isNotEmpty() && requiredIds.any { normalized[it].isNullOrEmpty() }) {
            throw AgentException("Answer every Codex question before sending")
        }
        val lineChannel = channel ?: throw AgentException("Codex session is not connected")
        lineChannel.sendLine(CodexAppServerProtocol.userInputResponse(wireId, normalized))
        approvalWireIds.remove(id)
        approvalMethods.remove(id)
        approvalParams.remove(id)
        Unit
    }

    override suspend fun remoteIsAlive(): Boolean = withContext(Dispatchers.IO) {
        screen.isAlive()
    }

    override suspend fun interrupt() = withContext(Dispatchers.IO) {
        val id = threadId ?: return@withContext
        val snapshot = turns.snapshot()
        if (!snapshot.active) return@withContext
        val currentTurn = snapshot.turnId
            ?: throw AgentException("Codex is starting a turn; try Stop again in a moment")
        val requestId = ids.next()
        val response = request(
            CodexAppServerProtocol.turnInterruptRequest(requestId, id, currentTurn),
            requestId.toString(),
            10_000L,
        )
        if (response.has("error")) {
            throw AgentException("Codex could not interrupt the turn: ${errorText(response)}")
        }
        turns.onInterrupted()
    }

    override suspend fun listSubagents(): List<AgentBackgroundJob> = withContext(Dispatchers.IO) {
        loadSubagents()
    }

    /**
     * Descendant threads at any depth, listed on demand instead of waiting
     * for a spawn to surface as a tool card. Shared by `/subagents` and the
     * session-details list.
     */
    private suspend fun loadSubagents(): List<AgentBackgroundJob> {
        val id = threadId ?: throw AgentException("Codex session is not connected")
        val requestId = ids.next()
        val response = request(
            CodexAppServerProtocol.threadListDescendantsRequest(requestId, id),
            requestId.toString(),
            REQUEST_TIMEOUT_MS,
        )
        if (response.has("error")) {
            throw AgentException("Codex could not list sub-agent threads: ${errorText(response)}")
        }
        return CodexAppServerProtocol.subagentJobsFromResult(response)
    }

    override suspend fun runCommand(name: String, args: String) = withContext(Dispatchers.IO) {
        val id = threadId ?: throw AgentException("Codex session is not connected")
        when (name) {
            "subagents" -> sink.publishSubagents(loadSubagents(), "Codex", "thread")
            "models" -> {
                val requestId = ids.next()
                val response = request(
                    CodexAppServerProtocol.modelListRequest(requestId),
                    requestId.toString(),
                    REQUEST_TIMEOUT_MS,
                )
                if (response.has("error")) {
                    throw AgentException("Codex could not list models: ${errorText(response)}")
                }
                val models = CodexAppServerProtocol.modelsFromResult(response)
                if (models.isEmpty()) {
                    sink.offer(AgentEvent.Status(text = "Codex reported no models"))
                } else {
                    sink.offer(
                        AgentEvent.ModelChoices(
                            models = models.map { model ->
                                AgentModelChoice(
                                    id = model.id,
                                    label = model.label,
                                    description = model.description,
                                )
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
                                "Codex is using its default model; use /model <id> to switch"
                            } else {
                                "Codex is using $current; use /model <id> to switch"
                            },
                        )
                    )
                } else {
                    if (!SlashCommands.isSafeMachineValue(model)) {
                        throw AgentException("Model id contains unsupported characters")
                    }
                    currentModel = model
                    sink.offer(
                        AgentEvent.Status(
                            text = "Codex will use $model for the next turn",
                            kind = AgentStatusKind.SLASH_MODEL_SWITCHED,
                            arg1 = model,
                        )
                    )
                }
            }
            "effort" -> {
                // The ladder is this app's, and Codex types the turn effort as a
                // free string, so a level outside it must not reach the payload.
                // The store has already answered the no-arg and unknown-level
                // cases in the user's language; this arm only applies a level.
                val effort = AgentThinkingEffort.wireOrNull(args)
                    ?: throw AgentException(
                        "Unknown thinking effort; use one of: " +
                            AgentThinkingEffort.offered.joinToString(", ") { it.id }
                    )
                // Like /model, this applies to the next turn without reopening
                // the thread; the confirmation is the store's, not this one's.
                currentEffort = effort.wire
            }
            "compact" -> {
                val requestId = ids.next()
                val response = request(
                    CodexAppServerProtocol.threadCompactStartRequest(requestId, id),
                    requestId.toString(),
                    REQUEST_TIMEOUT_MS,
                )
                if (response.has("error")) {
                    throw AgentException("Codex could not start compaction: ${errorText(response)}")
                }
            }
            "review" -> {
                val branch = args.trim()
                if (branch.isNotEmpty() && !SlashCommands.isSafeMachineValue(branch)) {
                    throw AgentException("Branch name contains unsupported characters")
                }
                val requestId = ids.next()
                val response = request(
                    CodexAppServerProtocol.reviewStartRequest(requestId, id, branch),
                    requestId.toString(),
                    REQUEST_TIMEOUT_MS,
                )
                if (response.has("error")) {
                    throw AgentException("Codex could not start the review: ${errorText(response)}")
                }
            }
            "clear" -> {
                // A replacement thread, not a deletion: app-server starts a fresh
                // conversation with the same workspace and policy, and the
                // `sessionStartSource: "clear"` marker tells SessionStart hooks
                // why. A turn in flight belongs to the old thread; clearing under
                // it would strand its events, so refuse until it is stopped.
                val snapshot = turns.snapshot()
                if (snapshot.active) {
                    throw AgentException("Codex is running a turn; use /stop before /clear")
                }
                val requestId = ids.next()
                val response = request(
                    CodexAppServerProtocol.threadStartRequest(
                        requestId,
                        currentModel,
                        resolveWorkspace(),
                        agent.permissionMode,
                        sessionStartSource = "clear",
                    ),
                    requestId.toString(),
                    REQUEST_TIMEOUT_MS,
                )
                if (response.has("error")) {
                    throw AgentException("Codex could not clear the conversation: ${errorText(response)}")
                }
                val opened = CodexAppServerProtocol.threadIdFromResult(response)
                    ?: throw AgentException("Codex did not return a thread id")
                threadId = opened
                turns.reset()
                // Approvals belonged to the old thread and can no longer be
                // answered; the store resolves their cards when /clear runs.
                approvalWireIds.clear()
                approvalMethods.clear()
                approvalParams.clear()
                sink.offer(
                    AgentEvent.SessionStarted(
                        remoteSessionId = opened,
                        model = CodexAppServerProtocol.modelFromThreadResult(response)
                            ?: currentModel,
                    )
                )
            }
            else -> throw AgentException("Codex does not support the /$name command")
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pending.values.forEach { it.cancel() }
        pending.clear()
        approvalWireIds.clear()
        approvalMethods.clear()
        approvalParams.clear()
        runCatching { channel?.close() }
        channel = null
        turns.reset()
        turnTokenUsage = null
        connected = false
    }

    override fun terminateRemote() = screen.kill()

    private fun onLine(line: String) {
        val json = runCatching { JSONObject(line) }.getOrNull()
        if (json == null) {
            Log.w(TAG, "Ignoring a non-JSON app-server line")
            return
        }
        val id = json.opt("id")
        val isResponse = id != null && !json.has("method")
        if (isResponse) {
            pending[id.toString()]?.complete(json)
            return
        }
        val method = json.optString("method")
        val params = json.optJSONObject("params") ?: JSONObject()

        // MCP elicitation is a server request, not a normal notification. The
        // app has no generic MCP form renderer, so decline it immediately rather
        // than leaving the turn parked until a timeout.
        if (method == "mcpServer/elicitation/request") {
            val wireId = json.opt("id") ?: params.opt("itemId") ?: params.opt("requestId")
            val lineChannel = channel
            if (wireId == null || lineChannel == null) {
                sink.offer(
                    AgentEvent.Error(
                        message = "Codex sent an MCP input request without a usable request id"
                    )
                )
            } else {
                runCatching {
                    lineChannel.sendLine(CodexAppServerProtocol.elicitationDecline(wireId))
                }.onSuccess {
                    sink.offer(
                        AgentEvent.Status(
                            text = "Codex declined an MCP input request that ScreenLink does not render",
                            kind = AgentStatusKind.CODEX_ELICITATION_DECLINED,
                        )
                    )
                }.onFailure {
                    sink.offer(
                        AgentEvent.Error(
                            message = "Could not decline a Codex MCP input request: ${it.message}"
                        )
                    )
                }
            }
            return
        }

        when (method) {
            "turn/started" -> {
                turnTokenUsage = null
                turns.onStarted(
                    params.optJSONObject("turn")?.optString("id")?.takeIf { it.isNotBlank() }
                )
            }
            "thread/tokenUsage/updated" -> {
                CodexAppServerProtocol.tokenUsageOf(params)?.let { turnTokenUsage = it }
            }
            "turn/completed", "turn/failed" -> {
                turns.onFinished(
                    params.optJSONObject("turn")?.optString("id")?.takeIf { it.isNotBlank() }
                )
            }
            "error" -> {
                // A retrying error is transient; a terminal error ends the turn
                // even if this server version omits a turn/completed frame.
                if (!params.optBoolean("willRetry", false)) {
                    turns.onFinished(
                        params.optString("turnId").takeIf { it.isNotBlank() }
                    )
                }
            }
            "serverRequest/resolved" -> {
                val requestId = params.opt("requestId") ?: params.opt("approvalId")
                if (requestId != null) {
                    approvalWireIds.remove(requestId.toString())
                    approvalMethods.remove(requestId.toString())
                    approvalParams.remove(requestId.toString())
                }
            }
        }
        val approvalMethod = CodexAppServerProtocol.approvalMethodOf(method)
        if (approvalMethod != null) {
            val wireId = json.opt("id") ?: params.opt("itemId") ?: params.opt("requestId")
            if (wireId != null) {
                val key = wireId.toString()
                approvalWireIds[key] = wireId
                approvalMethods[key] = approvalMethod
                approvalParams[key] = params
            }
        }
        val events = CodexAppServerProtocol.mergeTurnUsage(
            CodexAppServerProtocol.parse(json),
            turnTokenUsage,
        )
        for (event in events) {
            if (event is AgentEvent.ApprovalRequest) {
                val wireId = json.opt("id") ?: params.opt("itemId") ?: params.opt("requestId")
                if (event.approval.kind == AgentApprovalKind.USER_INPUT &&
                    event.approval.questions.isEmpty()
                ) {
                    // No answerable questions means there is nothing the form can
                    // submit. Settle the server request fail-closed with the
                    // documented empty answer map instead of leaving a card the
                    // user can never complete.
                    if (wireId != null) {
                        val lineChannel = channel
                        if (lineChannel == null) {
                            sink.offer(AgentEvent.Error(message = "Codex session is not connected"))
                        } else {
                            runCatching {
                                lineChannel.sendLine(
                                    CodexAppServerProtocol.userInputResponse(wireId, emptyMap())
                                )
                            }.onSuccess {
                                sink.offer(
                                    AgentEvent.Status(
                                        text = "Codex sent an input request with no answerable questions; ScreenLink declined it",
                                        kind = AgentStatusKind.CODEX_USER_INPUT_UNSUPPORTED,
                                    )
                                )
                            }.onFailure {
                                sink.offer(
                                    AgentEvent.Error(
                                        message = "Could not decline a Codex input request: ${it.message}"
                                    )
                                )
                            }
                        }
                    } else {
                        sink.offer(
                            AgentEvent.Error(
                                message = "Codex sent an input request without a usable request id"
                            )
                        )
                    }
                    approvalWireIds.remove(event.approval.id)
                    approvalMethods.remove(event.approval.id)
                    approvalParams.remove(event.approval.id)
                    continue
                }
                if (wireId != null) {
                    approvalWireIds[event.approval.id] = wireId
                    approvalMethods[event.approval.id] = approvalMethod
                        ?: CodexApprovalMethod.COMMAND_EXECUTION
                    approvalParams[event.approval.id] = params
                }
            }
            sink.offer(event)
        }
    }

    private fun onClosed() {
        if (closed.get()) return
        val tail = channel?.stderrTail().orEmpty()
        val detail = tail.takeIf { it.isNotBlank() }?.let { ": ${it.take(2_000)}" }.orEmpty()
        val exit = channel?.awaitExitStatus() ?: -1
        if (exit == 0) {
            sink.offer(
                AgentEvent.Status(
                    text = "Codex app-server ended",
                    kind = AgentStatusKind.PROCESS_ENDED,
                )
            )
        } else {
            sink.offer(AgentEvent.Error(message = "Codex app-server closed$detail"))
        }
        // Close the event stream so the runner can clean up; an exec channel at
        // EOF will never produce another event.
        sink.close()
        // Complete in-flight requests exceptionally. Cancelling them would look
        // like coroutine cancellation to the runner and hide a real startup or
        // transport failure behind a DISCONNECTED status.
        pending.values.forEach {
            it.completeExceptionally(AgentException("Codex app-server closed"))
        }
        pending.clear()
        turns.reset()
        connected = false
    }

    private suspend fun request(line: String, id: String, timeoutMs: Long): JSONObject {
        val lineChannel = channel ?: throw AgentException("Codex channel is not open")
        val deferred = CompletableDeferred<JSONObject>()
        pending[id] = deferred
        try {
            lineChannel.sendLine(line)
            return withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: throw AgentException("Codex did not answer request $id in time")
        } finally {
            pending.remove(id)
        }
    }

    private fun resolveWorkspace(): String {
        val result = ssh.exec(
            sshSession,
            AgentCommandBuilder.resolveWorkspace(agent.workspace),
            timeoutMs = 10_000,
        )
        if (result.exitStatus != 0 || result.stdout.isBlank()) {
            throw AgentException(
                "Working directory is not accessible: ${result.stderr.ifBlank { result.stdout }}"
            )
        }
        return result.stdout.trim()
    }

    private fun errorText(json: JSONObject): String {
        val error = json.optJSONObject("error") ?: json.optJSONObject("result") ?: json
        return error.optString("message").takeIf { it.isNotBlank() }
            ?: error.toString()
    }
}
