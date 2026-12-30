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
import org.json.JSONArray
import org.json.JSONObject

/**
 * Claude Code print-mode adapter. The CLI is kept alive with streaming JSONL
 * input, so follow-up prompts, interrupts and permission approvals all happen on
 * one process; `--resume` reopens a persisted Claude session after a reconnect.
 */
class ClaudeStreamJsonAdapter(
    private val ssh: SshClient,
    private val sshSession: Session,
    private val agent: AgentSession,
    private val sink: AgentEventSink,
) : AgentAdapter {

    companion object {
        private const val TAG = "ClaudeAgent"
        /** SDK initialization can include hooks/MCP startup, not just a handshake. */
        private const val INIT_TIMEOUT_MS = 120_000L
    }

    private val ids = RequestIds()
    private val state = ClaudeStreamJsonProtocol.State()
    private val pendingControl = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val permissionSuggestions = ConcurrentHashMap<String, JSONArray>()
    private val permissionToolUseIds = ConcurrentHashMap<String, String>()
    private val questionInputs = ConcurrentHashMap<String, JSONObject>()
    private val questionTextById = ConcurrentHashMap<String, Map<String, String>>()
    private val closed = AtomicBoolean(false)
    private val processClosed = AtomicBoolean(false)
    /**
     * Last fingerprint offered per identity from a read-only sub-agent
     * transcript. Re-reads re-offer only events whose content changed, so a
     * block that grew between reads repairs instead of being suppressed.
     */
    private val transcriptSeen = ConcurrentHashMap<String, String>()
    private var transcriptStarted = false
    private var channel: SshLineChannel? = null
    /** The detached remote harness this adapter attaches to; survives disconnects. */
    private val screen = AgentScreenChannel(ssh, sshSession, agent.id)
    private var connected = false

    override val events: Flow<AgentEvent> = sink.events
    override val remoteSessionId: String? get() = state.sessionId ?: agent.remoteSessionId

    override suspend fun connect() = withContext(Dispatchers.IO) {
        if (connected) return@withContext
        // A Claude sub-agent has no live process to attach to: its whole
        // history is one JSONL file on the host. Load it read-only and stop;
        // there is no channel, no handshake and nothing to send back.
        if (agent.parentSessionId != null) {
            loadSubagentTranscript()
            connected = true
            return@withContext
        }
        val newId = if (agent.remoteSessionId.isNullOrBlank()) agent.id else null
        val remote = AgentBinaryResolver.resolveOrThrow(ssh, sshSession, agent.harness)
        val resumed = screen.isAlive()
        if (!resumed) {
            screen.start(
                AgentCommandBuilder.claudeStreamJsonScript(
                    workspace = agent.workspace,
                    permissionMode = agent.permissionMode,
                    model = agent.model,
                    remoteSessionId = agent.remoteSessionId,
                    newSessionId = newId,
                    binaryPath = remote.binaryPath,
                    loginPath = remote.loginPath,
                    effortLevel = agent.thinkingEffort.wire,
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
            // Same process, same session id, same in-flight turn: the SDK
            // handshake already happened. Re-sending it to a live stream is a
            // protocol error, so the re-attach is reported instead.
            sink.offer(
                AgentEvent.Status(
                    text = "Re-attached to the Claude session that kept running",
                    kind = AgentStatusKind.SLASH_REATTACHED,
                )
            )
            connected = true
            return@withContext
        }

        // The SDK sends this before prompts. Older CLIs may reject it; that is not
        // fatal because the user-message stream still works.
        val initId = ids.nextString("init")
        val initResponse = sendControlAndAwait(
            ClaudeStreamJsonProtocol.initializeRequest(initId),
            initId,
            INIT_TIMEOUT_MS,
        )
        if (initResponse != null && initResponse.optString("subtype") == "error") {
            sink.offer(
                AgentEvent.Status(
                    text = "Claude did not accept the SDK initialize handshake; continuing",
                    kind = AgentStatusKind.CLAUDE_INIT_FALLBACK,
                )
            )
        }
        replayPendingControlRequests(initResponse)

        // Modern Claude Code does not emit system/init until the first prompt.
        // A successful initialize handshake and a live stdio channel are the
        // readiness signal; the session id is learned from system/init on the
        // first turn and persisted by the service when SessionStarted arrives.
        if (processClosed.get() || !lineChannel.isOpen) {
            val tail = lineChannel.stderrTail().takeIf { it.isNotBlank() }
                ?.let { ": ${it.take(2_000)}" }.orEmpty()
            throw AgentException("Claude process closed during startup$tail")
        }
        connected = true
    }

    override suspend fun sendPrompt(text: String) = withContext(Dispatchers.IO) {
        if (agent.parentSessionId != null) {
            throw AgentException("This sub-agent session is read-only")
        }
        if (!connected || closed.get()) throw AgentException("Claude session is not connected")
        val lineChannel = channel ?: throw AgentException("Claude channel is closed")
        val sessionId = state.sessionId ?: agent.remoteSessionId.orEmpty()
        lineChannel.sendLine(ClaudeStreamJsonProtocol.userMessage(text, sessionId))
    }

    override suspend fun respondApproval(id: String, decision: ApprovalDecision) =
        withContext(Dispatchers.IO) {
            if (questionInputs.containsKey(id)) {
                throw AgentException("This Claude request needs structured answers, not an approval")
            }
            val lineChannel = channel ?: throw AgentException("Claude session is not connected")
            val suggestions = permissionSuggestions[id]
            val sessionScoped = suggestions?.let { raw ->
                JSONArray().apply {
                    for (i in 0 until raw.length()) {
                        val item = raw.optJSONObject(i) ?: continue
                        // "Allow for session" must not silently write a user-wide
                        // permission rule. Every suggestion is re-scoped here.
                        put(JSONObject(item.toString()).apply { put("destination", "session") })
                    }
                }
            }
            if (decision == ApprovalDecision.ALLOW_SESSION &&
                (sessionScoped == null || sessionScoped.length() == 0)
            ) {
                throw AgentException("Claude did not provide a session-scoped permission rule")
            }
            // Do not drop the suggestions until the write succeeds; otherwise a
            // transport failure would make the still-pending card unanswerable.
            lineChannel.sendLine(
                ClaudeStreamJsonProtocol.approvalResponse(
                    id,
                    decision,
                    sessionScoped,
                    toolUseId = permissionToolUseIds[id],
                )
            )
            permissionSuggestions.remove(id)
            permissionToolUseIds.remove(id)
            Unit
        }

    override suspend fun respondUserInput(
        id: String,
        answers: Map<String, List<String>>,
    ) = withContext(Dispatchers.IO) {
        val input = questionInputs[id]
            ?: throw AgentException("This Claude question is no longer pending")
        val texts = questionTextById[id]
            ?: throw AgentException("Claude did not identify its questions")
        val normalized = answers.mapValues { (_, values) ->
            values.map { it.trim() }.filter { it.isNotEmpty() }
        }.filterValues { it.isNotEmpty() }
        if (texts.keys.any { normalized[it].isNullOrEmpty() }) {
            throw AgentException("Answer every Claude question before sending")
        }
        val wireAnswers = JSONObject().apply {
            normalized.forEach { (questionId, values) ->
                val text = texts[questionId]
                    ?: throw AgentException("Claude did not identify question $questionId")
                put(text, values.joinToString(","))
            }
        }
        val updatedInput = JSONObject(input.toString()).apply {
            put("answers", wireAnswers)
        }
        val lineChannel = channel ?: throw AgentException("Claude session is not connected")
        lineChannel.sendLine(
            ClaudeStreamJsonProtocol.questionResponse(
                id,
                updatedInput,
                permissionToolUseIds[id],
            )
        )
        questionInputs.remove(id)
        questionTextById.remove(id)
        permissionToolUseIds.remove(id)
        permissionSuggestions.remove(id)
        Unit
    }

    override suspend fun remoteIsAlive(): Boolean = withContext(Dispatchers.IO) {
        screen.isAlive()
    }

    override suspend fun interrupt() = withContext(Dispatchers.IO) {
        if (agent.parentSessionId != null) return@withContext
        if (channel == null) return@withContext
        val requestId = ids.nextString("interrupt")
        val response = sendControlAndAwait(
            ClaudeStreamJsonProtocol.interruptRequest(requestId),
            requestId,
            5_000L,
        ) ?: throw AgentException("Claude did not acknowledge the interrupt in time")
        if (response.optString("subtype") == "error") {
            throw AgentException(
                "Claude could not interrupt the turn: ${errorText(response)}"
            )
        }
    }

    override suspend fun listSubagents(): List<AgentBackgroundJob> = withContext(Dispatchers.IO) {
        if (!connected || closed.get()) throw AgentException("Claude session is not connected")
        loadSubagents()
    }

    /**
     * Enumerate the sub-agent transcripts this session's directory already
     * holds: no live protocol lists sub-agents, so the on-disk transcripts
     * are the source for both the `/subagents` answer and the details list.
     */
    private suspend fun loadSubagents(): List<AgentBackgroundJob> {
        val parentId = state.sessionId
            ?: (if (agent.parentSessionId == null) agent.remoteSessionId
                else agent.parentRemoteSessionId)
            ?: throw AgentException("Claude session id is not known yet")
        if (!ClaudeSubagentTranscript.isSafeId(parentId)) {
            throw AgentException("Claude session id is not safe to look up")
        }
        val listed = ssh.exec(
            sshSession, ClaudeSubagentTranscript.listCommand(parentId), timeoutMs = 15_000,
        )
        if (listed.exitStatus != 0) {
            throw AgentException(
                "Could not list Claude sub-agent transcripts: " +
                    listed.stderr.ifBlank { listed.stdout }.take(300)
            )
        }
        val paths = listed.stdout.lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .filter { ClaudeSubagentTranscript.agentIdOf(it) != null }
            .toList()
        // All sidecars in one exec; a failed batch just leaves
        // every sub-agent unlabelled rather than failing the list.
        val metaByPath = if (paths.isEmpty()) emptyMap() else {
            runCatching {
                ssh.exec(
                    sshSession, ClaudeSubagentTranscript.metaAllCommand(paths),
                    timeoutMs = 15_000,
                ).stdout.lineSequence()
                    .mapNotNull { line ->
                        val tab = line.indexOf('\t')
                        if (tab <= 0) return@mapNotNull null
                        val jsonText = line.substring(tab + 1).trim()
                            .takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
                        line.substring(0, tab) to jsonText
                    }
            }.getOrNull()?.toMap().orEmpty()
        }
        return paths.mapNotNull { path ->
            val agentId = ClaudeSubagentTranscript.agentIdOf(path) ?: return@mapNotNull null
            val info = ClaudeSubagentTranscript.metaFromJson(metaByPath[path])
            AgentBackgroundJob(
                id = agentId,
                kind = "subagent",
                status = if (info.finished) "completed" else "running",
                detail = info.description ?: info.agentType,
                childSessionId = agentId,
            )
        }
    }

    override suspend fun runCommand(name: String, args: String) = withContext(Dispatchers.IO) {
        if (!connected || closed.get()) throw AgentException("Claude session is not connected")
        when (name) {
            "subagents" -> sink.publishSubagents(loadSubagents(), "Claude")
            "models" -> {
                val requestId = ids.nextString("list-models")
                val response = sendControlAndAwait(
                    ClaudeStreamJsonProtocol.listModelsRequest(requestId),
                    requestId,
                    10_000L,
                ) ?: throw AgentException("Claude did not answer the model list in time")
                if (response.optString("subtype") == "error") {
                    throw AgentException(
                        "Claude could not list models: ${errorText(response)}"
                    )
                }
                val models = ClaudeStreamJsonProtocol.modelsFromControl(response)
                if (models.isEmpty()) {
                    sink.offer(
                        AgentEvent.Status(text = "Claude reported no models for this account")
                    )
                } else {
                    sink.offer(
                        AgentEvent.ModelChoices(
                            models = models.map { model ->
                                AgentModelChoice(
                                    id = model.value,
                                    label = model.label,
                                    description = model.description,
                                )
                            },
                            current = state.model ?: agent.model,
                        )
                    )
                }
            }
            "model" -> {
                val model = args.trim()
                if (model.isEmpty()) {
                    val current = state.model ?: agent.model
                    sink.offer(
                        AgentEvent.Status(
                            text = if (current.isNullOrBlank()) {
                                "Claude is using its default model; use /model <alias or id> to switch"
                            } else {
                                "Claude is using $current; use /model <alias or id> to switch"
                            },
                        )
                    )
                    return@withContext
                }
                if (!SlashCommands.isSafeMachineValue(model)) {
                    throw AgentException("Model id contains unsupported characters")
                }
                val requestId = ids.nextString("set-model")
                val response = sendControlAndAwait(
                    ClaudeStreamJsonProtocol.setModelRequest(requestId, model),
                    requestId,
                    10_000L,
                ) ?: throw AgentException("Claude did not acknowledge the model change in time")
                if (response.optString("subtype") == "error") {
                    throw AgentException(
                        "Claude rejected the model change: ${errorText(response)}"
                    )
                }
                state.model = model
                sink.offer(
                    AgentEvent.Status(
                        text = "Claude will use $model from the next message on",
                        kind = AgentStatusKind.SLASH_MODEL_SWITCHED,
                        arg1 = model,
                    )
                )
            }
            "permissions" -> {
                val mode = ClaudeStreamJsonProtocol.claudeModeOf(args.trim())
                    ?: throw AgentException("Usage: /permissions default|plan|acceptEdits")
                val requestId = ids.nextString("set-mode")
                val response = sendControlAndAwait(
                    ClaudeStreamJsonProtocol.setPermissionModeRequest(requestId, mode),
                    requestId,
                    10_000L,
                ) ?: throw AgentException("Claude did not acknowledge the permission change in time")
                if (response.optString("subtype") == "error") {
                    throw AgentException(
                        "Claude rejected the permission mode: ${errorText(response)}"
                    )
                }
                sink.offer(
                    AgentEvent.Status(
                        text = "Claude permission mode is now $mode",
                        kind = AgentStatusKind.SLASH_MODE_SWITCHED,
                        arg1 = mode,
                    )
                )
            }
            else -> throw AgentException("Claude does not support the /$name command")
        }
    }

    /**
     * Read the sub-agent's trace file into the timeline. Best-effort on a
     * missing file (the session still opens and says so), fatal only when
     * the host cannot be reached at all.
     */
    private fun loadSubagentTranscript() {
        val agentId = agent.remoteSessionId?.takeIf { it.isNotBlank() }
            ?: throw AgentException("This sub-agent has no transcript id")
        if (!ClaudeSubagentTranscript.isSafeId(agentId)) {
            throw AgentException("This sub-agent id is not safe to look up")
        }
        val found = ssh.exec(
            sshSession,
            ClaudeSubagentTranscript.findByAgentIdCommand(agentId, agent.parentRemoteSessionId),
            timeoutMs = 15_000,
        )
        if (found.exitStatus != 0) {
            // A failed search (timeout, unreadable tree) is not "not found".
            throw AgentException(
                "Could not locate the sub-agent transcript: " +
                    found.stderr.ifBlank { found.stdout }.take(300)
            )
        }
        val path = found.stdout.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
        if (path == null) {
            sink.offer(
                AgentEvent.Status(
                    text = "The sub-agent transcript was not found on the host",
                )
            )
            return
        }
        val read = ssh.exec(
            sshSession, ClaudeSubagentTranscript.readCommand(path), timeoutMs = 15_000,
        )
        if (read.exitStatus != 0) {
            throw AgentException("Could not read the sub-agent transcript: ${read.stderr.take(300)}")
        }
        if (!transcriptStarted) {
            transcriptStarted = true
            sink.offer(AgentEvent.SessionStarted(remoteSessionId = agentId))
        }
        for (event in ClaudeSubagentTranscript.parse(read.stdout)) {
            val identity = when (event) {
                is AgentEvent.UserMessage -> "user:${event.eventId}" to event.text
                is AgentEvent.AssistantMessage -> "assistant:${event.eventId}" to event.text
                is AgentEvent.ReasoningMessage -> "reasoning:${event.eventId}" to event.text
                is AgentEvent.ToolStarted -> "tool:${event.toolId}" to "${event.name}\u0001${event.input}"
                is AgentEvent.ToolOutput -> "output:${event.toolId}" to event.text
                is AgentEvent.ToolFinished -> "finished:${event.toolId}" to "${event.status}\u0001${event.exitCode}"
                else -> null
            } ?: continue
            if (transcriptSeen[identity.first] == identity.second) continue
            transcriptSeen[identity.first] = identity.second
            sink.offer(event)
        }
    }

    /** Re-read a read-only sub-agent transcript; live sessions have no history view. */
    override suspend fun refreshHistory() = withContext(Dispatchers.IO) {
        if (agent.parentSessionId != null) loadSubagentTranscript()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pendingControl.values.forEach { it.cancel() }
        pendingControl.clear()
        permissionSuggestions.clear()
        permissionToolUseIds.clear()
        questionInputs.clear()
        questionTextById.clear()
        runCatching { channel?.close() }
        channel = null
        connected = false
    }

    override fun terminateRemote() {
        if (agent.parentSessionId == null) screen.kill()
    }

    private fun onLine(line: String) {
        val json = runCatching { JSONObject(line) }.getOrNull()
        if (json == null) {
            Log.w(TAG, "Ignoring a non-JSON Claude line")
            return
        }
        when (json.optString("type")) {
            "control_response" -> {
                val response = json.optJSONObject("response") ?: JSONObject()
                val requestId = response.optString("request_id")
                if (requestId.isNotBlank()) {
                    pendingControl[requestId]?.complete(response)
                }
                return
            }
            "control_request" -> {
                val request = json.optJSONObject("request")
                val requestId = json.optString("request_id").takeIf { it.isNotBlank() }
                when {
                    request?.optString("subtype") == "can_use_tool" && requestId != null -> {
                        val toolName = request.optString("tool_name")
                        val toolUseId = request.optString("tool_use_id")
                            .takeIf { it.isNotBlank() }
                        if (toolUseId != null) permissionToolUseIds[requestId] = toolUseId
                        permissionSuggestions.remove(requestId)
                        questionInputs.remove(requestId)
                        questionTextById.remove(requestId)
                        if (toolName == ClaudeStreamJsonProtocol.ASK_USER_QUESTION) {
                            val input = request.optJSONObject("input") ?: JSONObject()
                            questionInputs[requestId] = input
                            if (ClaudeStreamJsonProtocol.questionsOf(input).isEmpty()) {
                                runCatching {
                                    channel?.sendLine(
                                        ClaudeStreamJsonProtocol.approvalResponse(
                                            requestId,
                                            ApprovalDecision.DENY,
                                            toolUseId = toolUseId,
                                            denialMessage =
                                                "ScreenLink cannot render this Claude question",
                                        )
                                    )
                                }.onFailure {
                                    sink.offer(
                                        AgentEvent.Error(
                                            message = "Could not decline a Claude question request: ${it.message}"
                                        )
                                    )
                                }
                                sink.offer(
                                    AgentEvent.Status(
                                        text = "Claude sent a question request with no answerable questions",
                                        kind = AgentStatusKind.CLAUDE_INTERACTION_UNSUPPORTED,
                                        arg1 = toolName,
                                    )
                                )
                                questionInputs.remove(requestId)
                                permissionToolUseIds.remove(requestId)
                                return
                            }
                        } else if (request.optBoolean("requires_user_interaction", false)) {
                            // The tool's own card is the only way to answer it.
                            // Do not park the turn on a card this app cannot render.
                            runCatching {
                                channel?.sendLine(
                                    ClaudeStreamJsonProtocol.approvalResponse(
                                        requestId,
                                        ApprovalDecision.DENY,
                                        toolUseId = toolUseId,
                                        denialMessage =
                                            "ScreenLink cannot render this interactive Claude tool",
                                    )
                                )
                            }.onFailure {
                                sink.offer(
                                    AgentEvent.Error(
                                        message = "Could not decline a Claude interactive tool request: ${it.message}"
                                    )
                                )
                            }
                            sink.offer(
                                AgentEvent.Status(
                                    text = "Claude requested an interactive tool that ScreenLink cannot render",
                                    kind = AgentStatusKind.CLAUDE_INTERACTION_UNSUPPORTED,
                                    arg1 = toolName,
                                )
                            )
                            permissionToolUseIds.remove(requestId)
                            return
                        } else {
                            val suggestions = ClaudeStreamJsonProtocol.permissionSuggestions(json)
                            val suppress = request.optBoolean("suppress_always_allow_rule", false)
                            if (suggestions != null && !suppress) {
                                permissionSuggestions[requestId] = suggestions
                            }
                        }
                    }
                    request?.optString("subtype") == "elicitation" && requestId != null -> {
                        runCatching {
                            channel?.sendLine(ClaudeStreamJsonProtocol.elicitationDecline(requestId))
                        }.onFailure {
                            sink.offer(AgentEvent.Error(message = "Could not decline a Claude MCP input request"))
                        }
                        sink.offer(
                            AgentEvent.Status(
                                text = "Claude declined an MCP input request that ScreenLink does not render",
                                kind = AgentStatusKind.CLAUDE_ELICITATION_DECLINED,
                            )
                        )
                    }
                }
            }
            "control_cancel_request" -> {
                val requestId = json.optString("request_id").takeIf { it.isNotBlank() }
                if (requestId != null) {
                    permissionSuggestions.remove(requestId)
                    permissionToolUseIds.remove(requestId)
                    questionInputs.remove(requestId)
                    questionTextById.remove(requestId)
                }
            }
        }
        val events = ClaudeStreamJsonProtocol.parse(json, state)
        for (event in events) {
            if (event is AgentEvent.ApprovalRequest &&
                event.approval.kind == AgentApprovalKind.USER_INPUT
            ) {
                questionTextById[event.approval.id] = event.approval.questions
                    .associate { it.id to it.question }
            }
            if (event is AgentEvent.ApprovalResolved && event.decision == null) {
                permissionSuggestions.remove(event.approvalId)
                permissionToolUseIds.remove(event.approvalId)
                questionInputs.remove(event.approvalId)
                questionTextById.remove(event.approvalId)
            }
            sink.offer(event)
        }
    }

    /**
     * Claude's initialize response re-arms in-flight permission, dialog and MCP
     * elicitation requests when a client joins a session that is already blocked.
     * Feed those envelopes through the same parser as live control requests.
     */
    private fun replayPendingControlRequests(response: JSONObject?) {
        if (response == null) return
        listOf(
            "pending_permission_requests",
            "pending_user_dialog_requests",
            "pending_elicitation_requests",
        ).forEach { key ->
            val pending = response.optJSONArray(key) ?: return@forEach
            for (i in 0 until pending.length()) {
                val request = pending.optJSONObject(i) ?: continue
                onLine(request.toString())
            }
        }
    }

    private fun onClosed() {
        if (closed.get()) return
        processClosed.set(true)
        val tail = channel?.stderrTail().orEmpty()
        val detail = tail.takeIf { it.isNotBlank() }?.let { ": ${it.take(2_000)}" }.orEmpty()
        val exit = channel?.awaitExitStatus() ?: -1
        if (exit == 0) {
            sink.offer(
                AgentEvent.Status(
                    text = "Claude process ended",
                    kind = AgentStatusKind.PROCESS_ENDED,
                )
            )
        } else {
            sink.offer(AgentEvent.Error(message = "Claude process closed$detail"))
        }
        sink.close()
        // A transport closure is not coroutine cancellation. Complete the
        // waiters exceptionally so startup/reconnect surfaces a real ERROR
        // instead of looking like a user-requested shutdown.
        pendingControl.values.forEach {
            it.completeExceptionally(AgentException("Claude process closed"))
        }
        pendingControl.clear()
        permissionSuggestions.clear()
        permissionToolUseIds.clear()
        questionInputs.clear()
        questionTextById.clear()
        connected = false
    }

    private suspend fun sendControlAndAwait(
        line: String,
        requestId: String,
        timeoutMs: Long,
    ): JSONObject? {
        val lineChannel = channel ?: throw AgentException("Claude channel is not open")
        val deferred = CompletableDeferred<JSONObject>()
        pendingControl[requestId] = deferred
        return try {
            lineChannel.sendLine(line)
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pendingControl.remove(requestId)
        }
    }

    /** The error text a failed control response carries, or the response itself. */
    private fun errorText(response: JSONObject): String =
        response.optString("error").takeIf { it.isNotBlank() } ?: response.toString()
}
