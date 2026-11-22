package com.sangiorgisrl.screenlink.agent

import android.content.Context
import androidx.core.content.edit
import com.sangiorgisrl.screenlink.R
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** A live transport owned by the agent foreground service. */
interface AgentLiveHandle {
    suspend fun sendPrompt(text: String)
    suspend fun respondApproval(id: String, decision: ApprovalDecision)
    suspend fun respondUserInput(id: String, answers: Map<String, List<String>>)
    suspend fun respondForm(id: String, answers: Map<String, AgentFormValue>)
    suspend fun cancelForm(id: String)
    suspend fun interrupt()
    fun close()
}

/**
 * Application-scoped source of truth for agent sessions.
 *
 * The session LIST and normalized transcript survive process death: metadata is
 * a small JSON array in SharedPreferences, and the event stream is an append-only
 * JSONL file per session. The live transport is owned by [com.sangiorgisrl.screenlink.session.AgentSessionService],
 * so a chat screen can be destroyed and recreated without losing the agent.
 *
 * Two locks make the lifecycle deterministic:
 *  - a per-session timeline lock serializes "load the persisted log" and "append
 *    an event", so an event that arrives while the screen is loading history
 *    cannot be overwritten by the replayed timeline;
 *  - one metadata lock serializes every session-list write, so a status update
 *    from the service and an event-derived status cannot interleave into a
 *    stale row.
 */
class AgentSessionStore(
    context: Context,
) {
    companion object {
        private const val PREFS = "screenlink_agent_sessions"
        private const val KEY_SESSIONS = "sessions"
        private const val MAX_LOG_BYTES = 8L * 1024L * 1024L
        private const val STREAM_FLUSH_INTERVAL_MS = 250L
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val dir = File(appContext.filesDir, "agent_sessions").apply { mkdirs() }

    private val _sessions = MutableStateFlow<List<AgentSession>>(emptyList())
    val sessions: StateFlow<List<AgentSession>> = _sessions.asStateFlow()

    private val _timelines = MutableStateFlow<Map<String, AgentTimeline>>(emptyMap())
    val timelines: StateFlow<Map<String, AgentTimeline>> = _timelines.asStateFlow()

    private val live = ConcurrentHashMap<String, AgentLiveHandle>()
    private val loadedTimelines = ConcurrentHashMap.newKeySet<String>()
    private val writers = ConcurrentHashMap<String, BufferedWriter>()
    private val lastFlushAt = ConcurrentHashMap<String, Long>()
    private val writeLocks = ConcurrentHashMap<String, Any>()
    private val timelineLocks = ConcurrentHashMap<String, Mutex>()
    private val metadataLock = Mutex()
    private val persistLock = Any()

    init {
        loadMetadata()
    }

    /** Register the transport for a running session; the service owns it. */
    fun registerLive(sessionId: String, handle: AgentLiveHandle) {
        live[sessionId] = handle
    }

    fun unregisterLive(sessionId: String) {
        live.remove(sessionId)?.close()
    }

    /**
     * Drop the handle without invoking its close() callback. The service uses
     * this in its own cleanup, where calling the handle would recursively ask
     * the service to stop a second time.
     */
    fun detachLive(sessionId: String) {
        live.remove(sessionId)
    }

    /**
     * Remove only this runner's handle. A replaced runner must not detach the
     * transport that a newer runner already registered under the same session.
     */
    fun detachLive(sessionId: String, handle: AgentLiveHandle) {
        live.remove(sessionId, handle)
    }

    fun session(sessionId: String): AgentSession? = _sessions.value.firstOrNull { it.id == sessionId }

    fun timeline(sessionId: String): AgentTimeline =
        _timelines.value[sessionId] ?: AgentTimeline()

    suspend fun create(session: AgentSession) {
        require(isSafeSessionId(session.id)) { "agent session id must be a UUID" }
        withContext(Dispatchers.IO) {
            lockFor(session.id).withLock {
                closeWriter(session.id)
                logFile(session.id).delete()
                File(logFile(session.id).path + ".1").delete()
                loadedTimelines += session.id
                _timelines.update { it + (session.id to AgentTimeline()) }
                metadataLock.withLock {
                    _sessions.update { current ->
                        current.filterNot { it.id == session.id } + session
                    }
                    persist()
                }
            }
        }
    }

    /**
     * Clear approvals left over from a previous live transport. A reconnect starts
     * a fresh harness process, so an old request id is no longer answerable. If
     * the harness re-emits the request, the reducer can reopen the card.
     */
    suspend fun clearPendingApprovals(sessionId: String) {
        ensureTimeline(sessionId)
        val pending = timeline(sessionId).pendingApprovals
        pending.forEach { approval ->
            appendEvent(
                sessionId,
                AgentEvent.ApprovalResolved(approvalId = approval.id),
            )
        }
    }

    /** Load and reduce a session's persisted event log, once per app process. */
    suspend fun ensureTimeline(sessionId: String) {
        if (!isSafeSessionId(sessionId) || loadedTimelines.contains(sessionId)) return
        withContext(Dispatchers.IO) {
            lockFor(sessionId).withLock {
                if (loadedTimelines.contains(sessionId)) return@withLock
                // Delete may have won the race while this coroutine was waiting.
                if (session(sessionId) == null) return@withLock
                val timeline = readTimeline(sessionId)
                loadedTimelines += sessionId
                _timelines.update { it + (sessionId to timeline) }
            }
        }
    }

    suspend fun appendEvent(sessionId: String, event: AgentEvent) {
        if (!isSafeSessionId(sessionId)) return
        withContext(Dispatchers.IO) {
            lockFor(sessionId).withLock {
                // A session deleted while its service was shutting down must not
                // recreate its log or row from a late event.
                if (session(sessionId) == null) return@withLock
                appendLog(sessionId, event)
                // If the chat screen has not loaded the persisted history yet, only
                // the log is updated; ensureTimeline() will reduce the complete log
                // when the screen opens. Reducing a partial stream here would lose
                // earlier events.
                val timeline = if (loadedTimelines.contains(sessionId)) {
                    val current = _timelines.value[sessionId] ?: AgentTimeline()
                    val next = current.apply(event)
                    _timelines.update { it + (sessionId to next) }
                    next
                } else {
                    AgentTimeline()
                }
                metadataLock.withLock {
                    updateMetadataForEvent(sessionId, event, timeline)
                }
            }
        }
    }

    suspend fun markStatus(
        sessionId: String,
        status: AgentSessionStatus,
        error: String? = null,
    ) {
        withContext(Dispatchers.IO) {
            metadataLock.withLock {
                val current = _sessions.value
                val now = System.currentTimeMillis()
                val updated = current.map { s ->
                    if (s.id != sessionId) s
                    else s.copy(
                        status = status,
                        updatedAt = now,
                        lastError = error ?: if (status != AgentSessionStatus.ERROR) null else s.lastError,
                    )
                }
                if (updated != current) {
                    _sessions.value = updated
                    persist()
                }
            }
        }
    }

    /** Persist the model the harness actually selected (useful when the default was requested). */
    suspend fun setModel(sessionId: String, model: String?) {
        val value = model?.takeIf { it.isNotBlank() } ?: return
        withContext(Dispatchers.IO) {
            metadataLock.withLock {
                val current = _sessions.value
                val updated = current.map { s ->
                    if (s.id != sessionId || s.model == value) s
                    else s.copy(model = value, updatedAt = System.currentTimeMillis())
                }
                if (updated != current) {
                    _sessions.value = updated
                    persist()
                }
            }
        }
    }

    suspend fun setRemoteSessionId(sessionId: String, remoteSessionId: String?) {
        withContext(Dispatchers.IO) {
            metadataLock.withLock {
                val current = _sessions.value
                val updated = current.map { s ->
                    if (s.id != sessionId || s.remoteSessionId == remoteSessionId) s
                    else s.copy(remoteSessionId = remoteSessionId, updatedAt = System.currentTimeMillis())
                }
                if (updated != current) {
                    _sessions.value = updated
                    persist()
                }
            }
        }
    }

    suspend fun sendPrompt(sessionId: String, text: String) {
        val handle = live[sessionId] ?: throw AgentException(noLiveMessage())
        appendEvent(
            sessionId,
            AgentEvent.UserMessage(text = text),
        )
        handle.sendPrompt(text)
    }

    suspend fun respondApproval(sessionId: String, approvalId: String, decision: ApprovalDecision) {
        val handle = live[sessionId] ?: throw AgentException(noLiveMessage())
        // Send first: a failed write must leave the card pending, not claim an
        // answer the remote harness never received.
        handle.respondApproval(approvalId, decision)
        appendEvent(
            sessionId,
            AgentEvent.ApprovalResolved(
                approvalId = approvalId,
                decision = decision,
                byUser = true,
            ),
        )
    }

    suspend fun respondUserInput(
        sessionId: String,
        approvalId: String,
        answers: Map<String, List<String>>,
    ) {
        val handle = live[sessionId] ?: throw AgentException(noLiveMessage())
        val nonEmpty = answers.filterValues { values -> values.any { it.isNotBlank() } }
        if (nonEmpty.isEmpty()) {
            throw AgentException(appContext.getString(R.string.agent_error_answer_required))
        }
        handle.respondUserInput(approvalId, nonEmpty)
        appendEvent(
            sessionId,
            AgentEvent.ApprovalResolved(approvalId = approvalId, byUser = true),
        )
    }

    suspend fun respondForm(
        sessionId: String,
        approvalId: String,
        answers: Map<String, AgentFormValue>,
    ) {
        val handle = live[sessionId] ?: throw AgentException(noLiveMessage())
        // An OpenCode form may be entirely optional, so an empty map is a legal
        // answer. Send first: a failed write must leave the form pending so the
        // user can retry without losing what they typed.
        handle.respondForm(approvalId, answers)
        appendEvent(
            sessionId,
            AgentEvent.ApprovalResolved(approvalId = approvalId, byUser = true),
        )
    }

    suspend fun cancelForm(sessionId: String, approvalId: String) {
        val handle = live[sessionId] ?: throw AgentException(noLiveMessage())
        handle.cancelForm(approvalId)
        appendEvent(
            sessionId,
            AgentEvent.ApprovalResolved(
                approvalId = approvalId,
                byUser = true,
                cancelled = true,
            ),
        )
    }

    suspend fun interrupt(sessionId: String) {
        val handle = live[sessionId] ?: throw AgentException(noLiveMessage())
        handle.interrupt()
    }

    private fun noLiveMessage(): String =
        appContext.getString(R.string.agent_error_no_live)

    suspend fun delete(sessionId: String) {
        if (!isSafeSessionId(sessionId)) return
        withContext(Dispatchers.IO) {
            val lock = lockFor(sessionId)
            lock.withLock {
                unregisterLive(sessionId)
                closeWriter(sessionId)
                logFile(sessionId).delete()
                File(logFile(sessionId).path + ".1").delete()
                loadedTimelines.remove(sessionId)
                _timelines.update { it - sessionId }
                metadataLock.withLock {
                    _sessions.update { list -> list.filterNot { it.id == sessionId } }
                    persist()
                }
            }
            // Do not retain a Mutex/writer slot for a session that no longer
            // exists. A late event is rejected by the null-session guard above.
            timelineLocks.remove(sessionId, lock)
            writeLocks.remove(sessionId)
            lastFlushAt.remove(sessionId)
        }
    }

    /** Mark anything that was live when the process died as disconnected. */
    private fun loadMetadata() {
        val raw = prefs.getString(KEY_SESSIONS, null) ?: return
        val parsed = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let(AgentSessionCodec::fromJson)
                    ?.takeIf { isSafeSessionId(it.id) }
            }
        }.getOrDefault(emptyList())
        _sessions.value = parsed.map { s ->
            if (s.isLive) {
                s.copy(
                    status = AgentSessionStatus.DISCONNECTED,
                    updatedAt = System.currentTimeMillis(),
                    lastError = appContext.getString(R.string.agent_error_process_ended),
                )
            } else {
                s
            }
        }
        persist()
    }

    private fun updateMetadataForEvent(
        sessionId: String,
        event: AgentEvent,
        timeline: AgentTimeline,
    ) {
        val existing = _sessions.value.firstOrNull { it.id == sessionId } ?: return
        // Streaming fragments can arrive dozens of times per second. Once the
        // row is already RUNNING or WAITING_APPROVAL they add nothing but a
        // SharedPreferences write, so keep the in-memory timeline moving and
        // persist on the next lifecycle event instead. This also avoids a write
        // per token while an approval is pending.
        if (isStreamingEvent(event) &&
            (existing.status == AgentSessionStatus.RUNNING ||
                existing.status == AgentSessionStatus.WAITING_APPROVAL)
        ) {
            return
        }
        val status = AgentStatusPolicy.next(existing.status, event, timeline)
        val remoteId = (event as? AgentEvent.SessionStarted)?.remoteSessionId
            ?: existing.remoteSessionId
        val lastError = when (event) {
            // A denied tool call or another non-terminal error belongs in the
            // transcript, not in the persistent session header. Only a terminal
            // error should make the row look broken.
            is AgentEvent.Error -> if (event.terminal) event.message else existing.lastError
            is AgentEvent.TurnFinished ->
                if (status == AgentSessionStatus.ERROR) existing.lastError else null
            is AgentEvent.SessionStarted -> null
            else -> existing.lastError
        }
        val updated = existing.copy(
            status = status,
            remoteSessionId = remoteId,
            lastError = lastError,
            updatedAt = maxOf(existing.updatedAt, event.at),
        )
        if (updated != existing) {
            _sessions.update { list -> list.map { if (it.id == sessionId) updated else it } }
            persist()
        }
    }

    private fun lockFor(sessionId: String): Mutex =
        timelineLocks.computeIfAbsent(sessionId) { Mutex() }

    /** Session ids are app-minted UUIDs and become file names; never trust a route. */
    private fun isSafeSessionId(sessionId: String): Boolean =
        runCatching { java.util.UUID.fromString(sessionId) }.isSuccess

    private fun logFile(sessionId: String): File = File(dir, "$sessionId.jsonl")

    private fun appendLog(sessionId: String, event: AgentEvent) {
        val lock = writeLocks.computeIfAbsent(sessionId) { Any() }
        synchronized(lock) {
            val file = logFile(sessionId)
            if (file.length() > MAX_LOG_BYTES) {
                closeWriterLocked(sessionId)
                val rotated = File(file.path + ".1")
                rotated.delete()
                if (!file.renameTo(rotated)) {
                    // Rename failed (rare); truncating would lose the transcript, so
                    // keep appending rather than silently destroying it.
                }
            }
            val writer = writers[sessionId] ?: BufferedWriter(
                OutputStreamWriter(
                    FileOutputStream(logFile(sessionId), true),
                    StandardCharsets.UTF_8,
                )
            ).also { writers[sessionId] = it }
            runCatching {
                writer.write(AgentEventCodec.toJson(event))
                writer.newLine()
                val now = System.currentTimeMillis()
                val shouldFlush = !isStreamingEvent(event) ||
                    now - (lastFlushAt[sessionId] ?: 0L) >= STREAM_FLUSH_INTERVAL_MS
                if (shouldFlush) {
                    writer.flush()
                    lastFlushAt[sessionId] = now
                }
            }.onFailure {
                // A disk failure must not take the live agent down; the in-memory
                // timeline still has the event.
                writers.remove(sessionId)
                lastFlushAt.remove(sessionId)
                runCatching { writer.close() }
            }
        }
    }

    private fun readTimeline(sessionId: String): AgentTimeline {
        val files = listOf(File(logFile(sessionId).path + ".1"), logFile(sessionId))
            .filter { it.isFile }
        var timeline = AgentTimeline()
        for (file in files) {
            runCatching {
                file.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        AgentEventCodec.fromJson(line)?.let { timeline = timeline.apply(it) }
                    }
                }
            }
        }
        return timeline
    }

    private fun closeWriter(sessionId: String) {
        synchronized(writeLocks.computeIfAbsent(sessionId) { Any() }) {
            closeWriterLocked(sessionId)
        }
    }

    private fun closeWriterLocked(sessionId: String) {
        writers.remove(sessionId)?.let { runCatching { it.close() } }
        lastFlushAt.remove(sessionId)
    }

    private fun isStreamingEvent(event: AgentEvent): Boolean =
        event is AgentEvent.AssistantDelta ||
            event is AgentEvent.ReasoningDelta ||
            event is AgentEvent.ToolInputDelta ||
            event is AgentEvent.ToolOutput

    private fun persist() {
        synchronized(persistLock) {
            val arr = JSONArray()
            _sessions.value.forEach { arr.put(AgentSessionCodec.toJson(it)) }
            prefs.edit { putString(KEY_SESSIONS, arr.toString()) }
        }
    }
}
