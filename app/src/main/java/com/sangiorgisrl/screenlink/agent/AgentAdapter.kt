package com.sangiorgisrl.screenlink.agent

import android.util.Log
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One live harness connection. Implementations own their SSH exec channel and/or
 * forwarded HTTP connection, but never the SSH session (the runner does).
 */
interface AgentAdapter : AutoCloseable {
    val events: Flow<AgentEvent>
    val remoteSessionId: String?

    suspend fun connect()

    /**
     * True once this adapter's EVENT TRANSPORT died against its will - the stream or
     * pipe ended while neither the client nor the user asked for it. It is how the
     * service learns the tunnel into the harness broke (a stale handover socket keeps
     * accepting writes, so the SSH session itself never notices) and re-attaches the
     * session instead of leaving the row pointing at a dead transport. A harness that
     * closed by itself, or a session the user stopped, does NOT set it.
     */
    val transportBroke: Boolean get() = false

    suspend fun sendPrompt(text: String)
    suspend fun respondApproval(id: String, decision: ApprovalDecision)

    /**
     * Execute a native slash command over this harness's machine protocol.
     * Results (model lists, switch confirmations) are emitted as events on the
     * sink; failures throw with a message the transcript can show. Harnesses
     * without a protocol call for the command fail closed.
     */
    suspend fun runCommand(name: String, args: String) {
        throw AgentException("This harness does not support the /$name command")
    }

    /**
     * Answer a structured request_user_input prompt. Harnesses without such a
     * protocol fail closed instead of silently sending an empty answer.
     */
    suspend fun respondUserInput(id: String, answers: Map<String, List<String>>) {
        throw AgentException("This harness does not support structured user input")
    }

    /** Answer an OpenCode v2 form. Other harnesses fail closed. */
    suspend fun respondForm(id: String, answers: Map<String, AgentFormValue>) {
        throw AgentException("This harness does not support form input")
    }

    /** Cancel an OpenCode v2 form so the turn is not left parked. */
    suspend fun cancelForm(id: String) {
        throw AgentException("This harness does not support form cancellation")
    }

    /**
     * Read this session's background jobs. The answer arrives on the sink as an
     * [AgentEvent.BackgroundJobs] snapshot row; harnesses without such a view
     * fail closed.
     */
    suspend fun refreshBackgroundJobs() {
        throw AgentException("This harness does not report background jobs")
    }

    /** Cancel one background job without interrupting the turn that started it. */
    suspend fun cancelBackgroundJob(id: String) {
        throw AgentException("This harness cannot cancel a background job")
    }

    /**
     * Re-read the session's latest answer from the harness. The answer arrives on
     * the sink as an [AgentEvent.AssistantMessage] with `history` set, so the
     * timeline can merge it into a partial row. Harnesses that cannot read their
     * own history simply do nothing.
     */
    suspend fun refreshHistory() = Unit

    /**
     * The child sessions this session spawned, as a return value for the
     * session-details list. Unlike [refreshBackgroundJobs] (a transcript
     * snapshot), this does not publish anything: the details dialog is the
     * only reader, and it loads on demand when opened.
     */
    suspend fun listSubagents(): List<AgentBackgroundJob> {
        throw AgentException("This harness does not list sub-agents")
    }

    /**
     * Slash commands this live harness has already refused for want of a route.
     * The composer drops them from its suggestions; typing one still answers with
     * the measured sentence rather than a guess. Harnesses without route-level
     * probing report nothing.
     */
    fun unavailableSlashCommands(): Set<String> = emptySet()

    suspend fun interrupt()

    /**
     * Whether [connect] would re-attach to a harness that is already running
     * instead of starting a new one.
     *
     * The runner uses this before clearing pending approvals: a fresh process
     * cannot answer an old request id, but a harness that kept running is still
     * waiting on it, so resolving the card would deadlock the turn.
     */
    suspend fun remoteIsAlive(): Boolean = false

    /**
     * End the harness process itself. [close] only detaches from a detached
     * harness, which deliberately keeps running so a dropped connection does not
     * lose a turn; this is the call that means "the user ended the session".
     * Harnesses that are not detached terminate with the channel.
     */
    fun terminateRemote() = Unit

    override fun close()
}

/**
 * Bounded event queue shared by the adapters.
 *
 * Streamed text can be dropped when the UI is behind (it is re-rendered from the
 * next delta/final message), but lifecycle, approval and error events must not
 * disappear. Those are offered with backpressure, which is safe because they
 * come from the SSH reader thread, never the main thread.
 */
class AgentEventSink(
    capacity: Int = 1024,
    private val tag: String = "AgentEventSink",
) {
    private val channel = Channel<AgentEvent>(capacity)
    val events: Flow<AgentEvent> = channel.receiveAsFlow()

    fun offer(event: AgentEvent) {
        val droppable = event is AgentEvent.AssistantDelta ||
            event is AgentEvent.ReasoningDelta ||
            event is AgentEvent.ToolInputDelta ||
            (event is AgentEvent.ToolOutput && !event.replace)
        if (droppable) {
            val result = channel.trySend(event)
            if (result.isFailure) Log.w(tag, "Dropped a streamed delta because the UI queue is full")
            return
        }
        val sent = runCatching {
            runBlocking {
                withTimeoutOrNull(5_000L) { channel.send(event) }
            }
        }.getOrNull()
        if (sent == null) Log.w(tag, "Could not deliver a non-droppable agent event")
    }

    fun close() {
        channel.close()
    }
}

/**
 * Publish a `/subagents` answer: the card appended under the command, then a
 * status line that confirms it. Empty or not, a card that silently rewrote an
 * earlier one is a response nobody sees. [scope] is the noun the harness
 * calls the parent ("session" everywhere, "thread" for Codex).
 */
fun AgentEventSink.publishSubagents(
    jobs: List<AgentBackgroundJob>,
    harness: String,
    scope: String = "session",
) {
    offer(AgentEvent.BackgroundJobs(jobs = jobs, replace = false))
    offer(
        AgentEvent.Status(
            text = if (jobs.isEmpty()) {
                "$harness reported no sub-agent sessions for this $scope"
            } else {
                "$harness reported ${jobs.size} sub-agent session(s) for this $scope"
            },
            kind = if (jobs.isEmpty()) {
                AgentStatusKind.SLASH_SUBAGENTS_NONE
            } else {
                AgentStatusKind.SLASH_SUBAGENTS_COUNT
            },
            arg1 = jobs.size.toString(),
        )
    )
}

/** A tiny id sequence shared by JSON-RPC adapters. */
internal class RequestIds {
    private var next = 1L
    @Synchronized fun next(): Long = next++
    @Synchronized fun nextString(prefix: String): String = "$prefix-${next++}"
}
