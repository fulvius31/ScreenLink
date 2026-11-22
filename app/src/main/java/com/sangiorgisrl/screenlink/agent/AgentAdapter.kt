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
    suspend fun sendPrompt(text: String)
    suspend fun respondApproval(id: String, decision: ApprovalDecision)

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

    suspend fun interrupt()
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

/** A tiny id sequence shared by JSON-RPC adapters. */
internal class RequestIds {
    private var next = 1L
    @Synchronized fun next(): Long = next++
    @Synchronized fun nextString(prefix: String): String = "$prefix-${next++}"
}
