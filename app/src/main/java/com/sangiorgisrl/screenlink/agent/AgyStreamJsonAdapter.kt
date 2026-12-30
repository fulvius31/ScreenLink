package com.sangiorgisrl.screenlink.agent

import android.util.Log
import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.SshClient
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * Antigravity CLI (`agy`) stream-json adapter. The CLI is kept alive with
 * streaming JSONL input over one detached screen process, so follow-up
 * prompts run in the same conversation; `--conversation` resumes a
 * persisted conversation id after a reconnect.
 *
 * The protocol has no control channel: there are no approval requests (an
 * unapproved tool is soft-denied headlessly and the turn continues) and no
 * mid-turn interrupt. `/model` and `/effort` are launch flags on `agy`, so
 * switching them restarts the process on the same conversation id
 * (`--conversation`) with the new flags instead of forwarding a line that
 * would end the stream with an `ERROR` result.
 */
class AgyStreamJsonAdapter(
    private val ssh: SshClient,
    private val sshSession: Session,
    private val agent: AgentSession,
    private val sink: AgentEventSink,
) : AgentAdapter {

    companion object {
        private const val TAG = "AgyAgent"
        private const val KILL_WAIT_MS = 3_000L
    }

    private val state = AgyStreamJsonProtocol.State()
    private val closed = AtomicBoolean(false)
    private val processClosed = AtomicBoolean(false)
    private var channel: SshLineChannel? = null
    private val screen = AgentScreenChannel(ssh, sshSession, agent.id)
    private var connected = false
    /** Learned from the stream's `init` event; the persisted id until then. */
    @Volatile private var conversationId: String? = null
    /** The launch flags the live process actually runs with. */
    @Volatile private var activeModel: String? = agent.model
    @Volatile private var activeEffort: AgentThinkingEffort = agent.thinkingEffort

    override val events: Flow<AgentEvent> = sink.events
    override val remoteSessionId: String? get() = conversationId ?: agent.remoteSessionId

    override suspend fun connect() = withContext(Dispatchers.IO) {
        if (connected) return@withContext
        val remote = AgentBinaryResolver.resolveOrThrow(ssh, sshSession, agent.harness)
        val resumed = screen.isAlive()
        if (!resumed) {
            screen.start(
                AgentCommandBuilder.agyStreamJsonScript(
                    workspace = agent.workspace,
                    permissionMode = agent.permissionMode,
                    model = activeModel,
                    remoteSessionId = agent.remoteSessionId,
                    binaryPath = remote.binaryPath,
                    loginPath = remote.loginPath,
                    effortLevel = activeEffort.wire,
                )
            )
        }
        val lineChannel = attachReader()
        if (resumed) {
            // Same process, same conversation: the init event already fired
            // before this attach, so the id is the persisted remote one.
            sink.offer(
                AgentEvent.Status(
                    text = "Re-attached to the Antigravity session that kept running",
                    kind = AgentStatusKind.SLASH_REATTACHED,
                )
            )
            connected = true
            return@withContext
        }
        if (processClosed.get() || !lineChannel.isOpen) {
            val tail = lineChannel.stderrTail().takeIf { it.isNotBlank() }
                ?.let { ": ${it.take(2_000)}" }.orEmpty()
            throw AgentException("Antigravity process closed during startup$tail")
        }
        connected = true
    }

    /**
     * Open pipes to the screen process and start reading. Every callback is
     * bound to THIS channel instance: a restart closes the old channel and
     * opens a new one, and a late callback from the old reader must not
     * close or feed the new conversation.
     */
    private fun attachReader(): SshLineChannel {
        val lineChannel = SshLineChannel(screen.attach())
        channel = lineChannel
        lineChannel.startReader(
            onLine = { line -> if (channel === lineChannel) onLine(line) },
            onError = { message ->
                if (channel === lineChannel && message.contains("overlong line")) {
                    sink.offer(AgentEvent.Error(message = message, terminal = false))
                }
            },
            onClosed = { onChannelClosed(lineChannel) },
        )
        return lineChannel
    }

    override suspend fun sendPrompt(text: String) = withContext(Dispatchers.IO) {
        if (!connected || closed.get()) throw AgentException("Antigravity session is not connected")
        val lineChannel = channel ?: throw AgentException("Antigravity channel is closed")
        lineChannel.sendLine(AgyStreamJsonProtocol.userMessage(text))
    }

    override suspend fun runCommand(name: String, args: String) = withContext(Dispatchers.IO) {
        when (name) {
            "models" -> {
                val models = readCatalogue()
                if (models.isEmpty()) {
                    sink.offer(
                        AgentEvent.Status(text = "Antigravity reported no models")
                    )
                } else {
                    sink.offer(
                        AgentEvent.ModelChoices(
                            models = models,
                            current = activeModel,
                        )
                    )
                }
            }
            "model" -> {
                val model = args.trim()
                if (model.isEmpty()) {
                    sink.offer(
                        AgentEvent.Status(
                            text = if (activeModel.isNullOrBlank()) {
                                "Antigravity is using its default model; use /model <slug> to switch"
                            } else {
                                "Antigravity is using $activeModel; use /model <slug> to switch"
                            },
                        )
                    )
                    return@withContext
                }
                if (!SlashCommands.isSafeMachineValue(model)) {
                    throw AgentException("Model id contains unsupported characters")
                }
                // `agy` exits non-zero on an unknown --model, which would
                // kill the restarted process; checking the catalogue first
                // turns that into a sentence the user can act on.
                val models = readCatalogue()
                if (models.isNotEmpty() && models.none { it.id == model } && model != "default") {
                    throw AgentException(
                        "Antigravity's catalogue does not list $model; use /models to pick one",
                    )
                }
                restartConversation(model = model, effort = activeEffort)
                sink.offer(
                    AgentEvent.Status(
                        text = "Antigravity will use $model from the next message on",
                        kind = AgentStatusKind.SLASH_MODEL_SWITCHED,
                        arg1 = model,
                    )
                )
            }
            "effort" -> {
                val effort = AgentThinkingEffort.wireOrNull(args.trim())
                    ?: throw AgentException(
                        "Antigravity effort levels are " +
                            AgentThinkingEffort.offered.joinToString(", ") { it.id },
                    )
                restartConversation(model = activeModel, effort = effort)
            }
            else -> throw AgentException("Antigravity does not support the /$name command")
        }
    }

    /** The catalogue `agy models` prints, as choices. Throws when the CLI refuses. */
    private fun readCatalogue(): List<AgentModelChoice> {
        val resolved = AgentBinaryResolver.resolveOrThrow(ssh, sshSession, agent.harness)
        val result = ssh.exec(
            sshSession,
            AgentCommandBuilder.agyModelsCommand(
                binaryPath = resolved.binaryPath ?: "agy",
                loginPath = resolved.loginPath,
            ),
            timeoutMs = 30_000,
        )
        if (result.exitStatus != 0) {
            throw AgentException(
                "Antigravity could not list models: " +
                    (result.stderr.ifBlank { result.stdout }).take(300)
            )
        }
        return AgyStreamJsonProtocol.modelsFromOutput(result.stdout)
    }

    /**
     * Restart the detached process on the same conversation id with new
     * launch flags. The old channel is detached (its late callbacks are
     * ignored by the identity guard) and the screen process is ended before
     * the replacement is started, so the conversation continues where it
     * stopped instead of starting over.
     */
    private suspend fun restartConversation(model: String?, effort: AgentThinkingEffort) {
        val resumeId = conversationId ?: agent.remoteSessionId
        val resolved = AgentBinaryResolver.resolveOrThrow(ssh, sshSession, agent.harness)
        runCatching { channel?.close() }
        channel = null
        screen.kill()
        val deadline = System.currentTimeMillis() + KILL_WAIT_MS
        while (screen.isAlive() && System.currentTimeMillis() < deadline) {
            delay(100L)
        }
        processClosed.set(false)
        screen.start(
            AgentCommandBuilder.agyStreamJsonScript(
                workspace = agent.workspace,
                permissionMode = agent.permissionMode,
                model = model,
                remoteSessionId = resumeId,
                binaryPath = resolved.binaryPath,
                loginPath = resolved.loginPath,
                effortLevel = effort.wire,
            )
        )
        val lineChannel = attachReader()
        if (!lineChannel.isOpen) {
            throw AgentException("Antigravity process closed during restart")
        }
        activeModel = model
        activeEffort = effort
        connected = true
    }

    override suspend fun respondApproval(id: String, decision: ApprovalDecision) {
        // The stream has no approval protocol: an unapproved tool is
        // soft-denied by the CLI itself and the turn carries on, so there
        // is never a request for ScreenLink to answer.
        throw AgentException("Antigravity does not ask for approvals in stream-json mode")
    }

    override suspend fun interrupt() {
        throw AgentException(
            "Antigravity has no mid-turn interrupt in stream-json mode; " +
                "stop the session to end the turn"
        )
    }

    override suspend fun remoteIsAlive(): Boolean = withContext(Dispatchers.IO) {
        screen.isAlive()
    }

    private fun onLine(line: String) {
        val events = runCatching { AgyStreamJsonProtocol.parseEvent(line, state) }
            .getOrElse { error ->
                Log.w(TAG, "Ignoring malformed Antigravity line", error)
                return
            }
        for (event in events) {
            if (event is AgentEvent.SessionStarted) conversationId = event.remoteSessionId
            sink.offer(event)
        }
    }

    private fun onChannelClosed(source: SshLineChannel) {
        if (source !== channel) return
        if (closed.get()) return
        channel = null
        processClosed.set(true)
        val tail = source.stderrTail()
        val detail = tail.takeIf { it.isNotBlank() }?.let { ": ${it.take(2_000)}" }.orEmpty()
        val exit = source.awaitExitStatus()
        if (exit == 0) {
            sink.offer(
                AgentEvent.Status(
                    text = "Antigravity process ended",
                    kind = AgentStatusKind.PROCESS_ENDED,
                )
            )
        } else {
            sink.offer(AgentEvent.Error(message = "Antigravity process closed$detail"))
        }
        sink.close()
        connected = false
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val lineChannel = channel
        channel = null
        runCatching { lineChannel?.close() }
        connected = false
    }

    override fun terminateRemote() {
        runCatching { screen.kill() }
        if (!closed.get()) close()
    }
}
