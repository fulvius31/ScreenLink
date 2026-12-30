package com.sangiorgisrl.screenlink.agent

import android.content.Context
import androidx.core.content.edit
import com.sangiorgisrl.screenlink.R
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.UUID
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
    suspend fun runCommand(name: String, args: String)
    suspend fun respondApproval(id: String, decision: ApprovalDecision)
    suspend fun respondUserInput(id: String, answers: Map<String, List<String>>)
    suspend fun respondForm(id: String, answers: Map<String, AgentFormValue>)
    suspend fun cancelForm(id: String)
    suspend fun interrupt()

    /**
     * Re-read this session's background jobs. The answer comes back as a
     * BackgroundJobs event, not as a return value, so the transcript and the
     * notification state stay fed by one path. Harnesses without such a view
     * fail closed.
     */
    suspend fun refreshBackgroundJobs() {
        throw AgentException("This harness does not report background jobs")
    }

    /** Cancel one background job. */
    suspend fun cancelBackgroundJob(id: String) {
        throw AgentException("This harness cannot cancel a background job")
    }

    /** The child sessions this session spawned, for the session-details list. */
    suspend fun listSubagents(): List<AgentBackgroundJob> {
        throw AgentException("This harness does not list sub-agents")
    }

    /**
     * Re-read the session's newest answer. The answer arrives as an
     * [AgentEvent.AssistantMessage] on the same stream, so the transcript merge
     * rules see it like any other event. Harnesses without a history view no-op.
     */
    suspend fun refreshHistory() = Unit

    /**
     * Slash commands this harness has already refused for want of a route, measured
     * on this server rather than guessed from its version. The composer stops
     * offering them.
     */
    fun unavailableSlashCommands(): Set<String> = emptySet()

    /**
     * End the remote harness process. A plain close() only detaches: the
     * harness keeps running on the server so a dropped connection cannot lose a
     * turn. Deleting the session is the point where that process must go away.
     */
    suspend fun terminateRemote() = Unit

    fun close()
}

/** What the caller must do after a slash command was dispatched. */
enum class SlashOutcome {
    /** The command was answered (or rejected) in the transcript. */
    HANDLED,
    /** `/exit` was accepted: the caller owns the service lifecycle and must stop the runner. */
    DISCONNECT_REQUESTED,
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
        /** Last session blob that could not be read, kept instead of overwritten. */
        private const val KEY_SESSIONS_BACKUP = "sessions_backup"
        private const val MAX_LOG_BYTES = 8L * 1024L * 1024L
        private const val STREAM_FLUSH_INTERVAL_MS = 250L
        /** Only the tail of an answer is ever quoted, so only the tail is kept. */
        private const val LAST_ANSWER_TAIL_CHARS = 600


        /** The viewed-marker rule on its own, so the handover order is pinned in a test. */
        internal fun nextViewedAfterClear(current: String?, leaving: String?): String? =
            current.takeIf { it != leaving }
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

    /**
     * True while a runner holds an open transport for this session. A request the
     * server refused is not the same event as a transport that stopped existing:
     * the first belongs in the transcript, the second ends the session, and the
     * status policy decides what the row looks like afterwards from that flag.
     */
    fun transportIsLive(sessionId: String): Boolean = live.containsKey(sessionId)

    /**
     * The session whose chat screen the user is looking at, or null when the app is
     * backgrounded or showing another screen. A turn that finishes in front of the
     * user is not something to buzz them about; the screen sets this on resume and
     * clears it on pause, so leaving the app starts notifying again.
     */
    @Volatile private var viewedSessionId: String? = null

    fun markViewed(sessionId: String) {
        viewedSessionId = sessionId
    }

    /**
     * Clear the marker only if it is still this session's. During a navigation
     * handover the outgoing chat screen is paused **after** the incoming one has
     * claimed the marker, so an unguarded clear would silence notifications for the
     * session the user just opened.
     */
    fun clearViewed(sessionId: String) {
        viewedSessionId = nextViewedAfterClear(viewedSessionId, sessionId)
    }

    /**
     * The last answer each runner saw, for the finished-turn notification. Kept here
     * rather than in the runner because this is also the class that starts a turn:
     * clearing on send is what stops a notification from quoting the answer of an
     * older turn when the new one produced no text.
     *
     * Capped well below an answer's size: only the tail is ever read, and a session's
     * worth of full text would be memory this app deliberately does not hold.
     */
    private val lastAnswers = ConcurrentHashMap<String, String>()

    fun noteAnswer(sessionId: String, text: String) {
        if (text.isBlank()) return
        lastAnswers[sessionId] = text.takeLast(LAST_ANSWER_TAIL_CHARS)
    }

    fun lastAnswer(sessionId: String): String? = lastAnswers[sessionId]

    /**
     * The viewed marker, and the answer a notification may quote: both belong to the
     * session the user is working with, so both go when it does.
     */
    fun forgetAlertState(sessionId: String) {
        lastAnswers.remove(sessionId)
        clearViewed(sessionId)
    }

    /** A new turn has started: whatever the harness answered before is no longer quotable. */
    fun startTurnForAlert(sessionId: String) {
        lastAnswers.remove(sessionId)
    }

    val viewedSession: String? get() = viewedSessionId

    fun session(sessionId: String): AgentSession? = _sessions.value.firstOrNull { it.id == sessionId }

    fun timeline(sessionId: String): AgentTimeline =
        _timelines.value[sessionId] ?: AgentTimeline()

    /**
     * Rebuild the page of rows immediately older than [before] from the persisted
     * JSONL event log. The live timeline stays bounded; paging reads only up to
     * the matching event and replays through the same bounded reducer.
     */
    suspend fun olderTimelinePage(
        sessionId: String,
        before: AgentTimelineEntry,
        excludeIds: Set<String> = emptySet(),
    ): AgentTimelinePage? {
        if (!isSafeSessionId(sessionId)) return null
        return withContext(Dispatchers.IO) {
            AgentTimelinePager.pageBefore(
                events = eventLogSequence(sessionId),
                before = before,
                excludeIds = excludeIds,
            )
        }
    }

    suspend fun create(session: AgentSession) {
        require(isSafeSessionId(session.id)) { "agent session id must be a UUID" }
        withContext(Dispatchers.IO) {
            lockFor(session.id).withLock {
                metadataLock.withLock { createLocked(session) }
            }
        }
    }

    /**
     * Insert a session into the list and reset its log. The caller must
     * already hold [metadataLock] (Kotlin mutexes are not re-entrant), so
     * [openSubagent] can dedup and insert atomically under one lock.
     */
    private suspend fun createLocked(session: AgentSession) {
        closeWriter(session.id)
        logFile(session.id).delete()
        File(logFile(session.id).path + ".1").delete()
        loadedTimelines += session.id
        _timelines.update { it + (session.id to AgentTimeline()) }
        _sessions.update { current ->
            current.filterNot { it.id == session.id } + session
        }
        persist()
    }

    /**
     * Open a sub-agent's child session as a session of its own.
     *
     * A child inherits the parent's connection, workspace, permission mode
     * and effort and attaches with its own remote id; the parent row keeps
     * recording where it came from. Opening the same child twice reuses the
     * row, so a job list that refreshes never mints a second transcript for
     * one remote child. OpenCode children are live sessions, Codex children
     * are live threads, and Claude children are read-only transcripts: the
     * harness has no resumable child process, only a JSONL file on the host.
     */
    /**
     * Returns the child and whether this call created it. The caller must
     * start a newly created (or non-live) child: a fresh row is
     * [AgentSessionStatus.DISCONNECTED], never `CONNECTING`, because no
     * transport exists until the service is started.
     */
    suspend fun openSubagent(
        parentSessionId: String,
        childRemoteSessionId: String,
        titleHint: String?,
    ): Pair<AgentSession, Boolean> = withContext(Dispatchers.IO) {
        // Dedup and insert under one metadataLock hold: two taps racing on
        // the same child must mint exactly one row.
        metadataLock.withLock {
            val parent = session(parentSessionId)
                ?: throw AgentException("Parent session is missing")
            if (parent.harness == AgentHarness.CLAUDE && parent.parentSessionId != null) {
                throw AgentException("Claude sub-agents do not nest in ScreenLink")
            }
            val remoteId = childRemoteSessionId.trim().takeIf { it.isNotBlank() }
                ?: throw AgentException("The sub-agent has no child session id")
            val existing = _sessions.value.firstOrNull {
                it.parentSessionId == parentSessionId && it.remoteSessionId == remoteId
            }
            if (existing != null) return@withLock Pair(existing, false)
            val now = System.currentTimeMillis()
            val child = AgentSession(
                id = UUID.randomUUID().toString(),
                connectionId = parent.connectionId,
                connectionName = parent.connectionName,
                harness = parent.harness,
                workspace = parent.workspace,
                model = parent.model,
                permissionMode = parent.permissionMode,
                thinkingEffort = parent.thinkingEffort,
                profile = parent.profile,
                remoteSessionId = remoteId,
                title = AgentSessionTitles.resolve(
                    custom = titleHint.orEmpty(),
                    workspace = parent.workspace,
                    fallback = parent.title,
                ),
                status = AgentSessionStatus.DISCONNECTED,
                createdAt = now,
                updatedAt = now,
                version = parent.version,
                parentSessionId = parentSessionId,
                parentRemoteSessionId = parent.remoteSessionId,
                readOnly = parent.harness == AgentHarness.CLAUDE,
                // A live OpenCode child lives on the parent's server, not a new
                // one; private servers are handed off by owner session id.
                externalServerPort = subagentServerHandoff(parent, parentSessionId).port,
                externalServerOwnerId = subagentServerHandoff(parent, parentSessionId).ownerSessionId,
            )
            createLocked(child)
            Pair(child, true)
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

    /**
     * Drop a session's reduced timeline and its open log writer once no screen is
     * showing it. The JSONL log stays on disk, so reopening the chat reloads it;
     * without this, every session ever opened would keep its timeline (up to
     * 1M characters) and a file descriptor for the life of the process.
     *
     * A live session is skipped: its timeline is what the status policy reduces
     * incoming events against.
     */
    suspend fun releaseTimeline(sessionId: String) {
        if (!isSafeSessionId(sessionId)) return
        withContext(Dispatchers.IO) {
            lockFor(sessionId).withLock {
                if (session(sessionId)?.status?.isLive == true) return@withLock
                closeWriter(sessionId)
                loadedTimelines.remove(sessionId)
                _timelines.update { it - sessionId }
                forgetAlertState(sessionId)
            }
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
                // A reconnect history read can return the same answer every time
                // a transcript opens. When the loaded timeline says it changed
                // nothing, it is not a new event: do not grow the log and do not
                // let it rewrite the status of a turn that is currently running.
                val loaded = loadedTimelines.contains(sessionId)
                val current = if (loaded) _timelines.value[sessionId] ?: AgentTimeline() else null
                val next = current?.apply(event)
                if (loaded && next == current && when (event) {
                        is AgentEvent.AssistantMessage -> event.history
                        is AgentEvent.UserMessage -> event.history
                        else -> false
                    }
                ) {
                    return@withLock
                }
                appendLog(sessionId, event)
                // If the chat screen has not loaded the persisted history yet, only
                // the log is updated; ensureTimeline() will reduce the complete log
                // when the screen opens. Reducing a partial stream here would lose
                // earlier events.
                val timeline = if (next != null) {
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

    /**
     * Rename a session. A blank name is ignored: the list must never lose the
     * label it is showing. `updatedAt` deliberately does NOT move - renaming a
     * session is not using it, and bumping the stamp would reorder the list for
     * a typo fix.
     */
    suspend fun rename(sessionId: String, title: String) {
        val value = AgentSessionTitles.normalize(title)
        if (value.isEmpty()) return
        withContext(Dispatchers.IO) {
            metadataLock.withLock {
                val current = _sessions.value
                val updated = current.map { s ->
                    if (s.id != sessionId || s.title == value) s else s.copy(title = value)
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
        startTurnForAlert(sessionId)
        appendEvent(
            sessionId,
            AgentEvent.UserMessage(text = text),
        )
        handle.sendPrompt(text)
    }

    /**
     * Run a `/command` line. The typed line always lands in the transcript
     * first, so the command and its answer read like a conversation even when
     * the answer is a local notice.
     */
    suspend fun runSlashCommand(sessionId: String, text: String): SlashOutcome {
        val session = session(sessionId) ?: throw AgentException(noLiveMessage())
        val invocation = SlashCommands.parse(text)
            ?: return SlashOutcome.HANDLED
        appendEvent(sessionId, AgentEvent.UserMessage(text = text))
        val command = SlashCommands.resolve(session.harness, invocation.name)
        if (command == null) {
            appendEvent(
                sessionId,
                AgentEvent.Status(
                    text = appContext.getString(R.string.agent_slash_unknown, "/${invocation.name}"),
                    kind = AgentStatusKind.SLASH_UNKNOWN,
                    arg1 = "/${invocation.name}",
                ),
            )
            return SlashOutcome.HANDLED
        }
        when (command.action) {
            SlashAction.LOCAL -> when (command.name) {
                "help" -> appendEvent(
                    sessionId,
                    AgentEvent.Status(text = helpText(session.harness)),
                )
                "status" -> appendEvent(
                    sessionId,
                    AgentEvent.Status(text = statusText(session)),
                )
                "usage" -> appendEvent(
                    sessionId,
                    AgentEvent.Status(text = usageText(sessionId)),
                )
                "models" -> appendEvent(
                    sessionId,
                    AgentEvent.Status(text = modelInfoText(session)),
                )
                "stop" -> {
                    val handle = live[sessionId] ?: throw AgentException(noLiveMessage())
                    handle.interrupt()
                }
                "exit" -> return SlashOutcome.DISCONNECT_REQUESTED
            }
            SlashAction.FORWARD -> {
                val handle = live[sessionId] ?: throw AgentException(noLiveMessage())
                startTurnForAlert(sessionId)
                // Forward the canonical name: an alias such as /summarize is this
                // app's spelling, and the harness only knows /compact.
                handle.sendPrompt(
                    buildString {
                        append('/').append(command.name)
                        if (invocation.args.isNotBlank()) {
                            append(' ').append(invocation.args)
                        }
                    }
                )
                if (command.name == "clear") {
                    // A cleared conversation retires its approval requests; their
                    // cards can no longer be answered. The confirmation itself is
                    // the harness's own (Claude emits `conversation_reset`), so
                    // this app does not claim the reset before it happens.
                    clearPendingApprovals(sessionId)
                }
            }
            SlashAction.REMOTE -> {
                val handle = live[sessionId] ?: throw AgentException(noLiveMessage())
                // Model ids and permission modes are machine values: they go into
                // a protocol payload verbatim, so they must be bounded and free of
                // control characters. Free-text arguments (a /review target) are
                // passed as typed.
                if (command.name == "model" || command.name == "permissions" || command.name == "effort") {
                    val value = invocation.args.trim()
                    if (value.isNotEmpty() && !SlashCommands.isSafeMachineValue(value)) {
                        throw AgentException("That value contains unsupported characters")
                    }
                }
                if (command.name == "effort") {
                    // The ladder is this app's, not the harness's: Codex types
                    // the turn effort as a free string, so a level no CLI here
                    // knows must not reach a payload. Both the "what is it
                    // now" and the unknown-level answers are this app's own,
                    // in the user's language, and never spend a model turn.
                    val value = invocation.args.trim()
                    if (value.isEmpty()) {
                        val current = session.thinkingEffort
                        appendEvent(
                            sessionId,
                            AgentEvent.Status(
                                text = if (current == AgentThinkingEffort.DEFAULT) {
                                    appContext.getString(R.string.agent_slash_effort_default)
                                } else {
                                    appContext.getString(
                                        R.string.agent_slash_effort_current,
                                        appContext.getString(current.labelRes),
                                    )
                                },
                            ),
                        )
                        return SlashOutcome.HANDLED
                    }
                    val effort = AgentThinkingEffort.wireOrNull(value)
                    if (effort == null) {
                        appendEvent(
                            sessionId,
                            AgentEvent.Status(
                                text = appContext.getString(
                                    R.string.agent_slash_effort_invalid,
                                    value,
                                    AgentThinkingEffort.offered.joinToString(", ") {
                                        appContext.getString(it.labelRes)
                                    },
                                ),
                            ),
                        )
                        return SlashOutcome.HANDLED
                    }
                    handle.runCommand("effort", effort.id)
                    // The adapter applied the level (Codex keeps it for the next
                    // turn/start), so the metadata follows, like /model.
                    setThinkingEffort(sessionId, effort)
                    val label = appContext.getString(effort.labelRes)
                    appendEvent(
                        sessionId,
                        AgentEvent.Status(
                            text = appContext.getString(R.string.agent_slash_effort_switched, label),
                            kind = AgentStatusKind.SLASH_EFFORT_SWITCHED,
                            arg1 = label,
                        ),
                    )
                    return SlashOutcome.HANDLED
                }
                handle.runCommand(command.name, invocation.args)
                if (command.name == "clear") {
                    // Codex and OpenCode answered with a replacement session (the
                    // adapter emitted SessionStarted, which the metadata reducer
                    // has already adopted). Old approvals died with the old
                    // conversation, and the transcript gets one localized notice.
                    clearPendingApprovals(sessionId)
                    if (session.harness == AgentHarness.OPENCODE &&
                        session.thinkingEffort != AgentThinkingEffort.DEFAULT
                    ) {
                        // The replacement session is created with the plain model
                        // ref, so the effort variant is gone; the stored level must
                        // not keep claiming a setting the session no longer runs.
                        setThinkingEffort(sessionId, AgentThinkingEffort.DEFAULT)
                    }
                    appendEvent(
                        sessionId,
                        AgentEvent.Status(
                            text = appContext.getString(R.string.agent_slash_cleared),
                            kind = AgentStatusKind.SLASH_CLEARED,
                        ),
                    )
                }
                // The adapter proved the harness accepted the change, so the
                // metadata (used for reconnect and the details row) follows.
                if (command.name == "model" && invocation.args.isNotBlank()) {
                    setModel(sessionId, invocation.args.trim())
                    // Measured on `opencode v2.4.2`: the switch body replaces the
                    // session's whole model ref, so a plain switch drops the
                    // effort variant with it. The transcript already says so (the
                    // adapter's /model answer); the stored level must not keep
                    // claiming a setting the session no longer runs with.
                    if (session.harness == AgentHarness.OPENCODE &&
                        session.thinkingEffort != AgentThinkingEffort.DEFAULT
                    ) {
                        setThinkingEffort(sessionId, AgentThinkingEffort.DEFAULT)
                    }
                }
                if (command.name == "permissions" && invocation.args.isNotBlank()) {
                    setPermissionMode(sessionId, claudePermissionMode(invocation.args.trim()))
                }
            }
            SlashAction.UNSUPPORTED -> appendEvent(
                sessionId,
                AgentEvent.Status(
                    text = appContext.getString(R.string.agent_slash_unsupported, "/${invocation.name}"),
                    kind = AgentStatusKind.SLASH_UNSUPPORTED,
                    arg1 = "/${invocation.name}",
                ),
            )
        }
        return SlashOutcome.HANDLED
    }

    /** Persist the permission mode a live harness just switched to. */
    suspend fun setPermissionMode(sessionId: String, mode: AgentPermissionMode) {
        withContext(Dispatchers.IO) {
            metadataLock.withLock {
                val current = _sessions.value
                val updated = current.map { s ->
                    if (s.id != sessionId || s.permissionMode == mode) s
                    else s.copy(permissionMode = mode, updatedAt = System.currentTimeMillis())
                }
                if (updated != current) {
                    _sessions.value = updated
                    persist()
                }
            }
        }
    }

    /**
     * Persist the thinking effort a live harness just switched to. Only called
     * after the adapter applied the level, so the stored choice is one the
     * session actually runs with (and reconnects with).
     */
    suspend fun setThinkingEffort(sessionId: String, effort: AgentThinkingEffort) {
        withContext(Dispatchers.IO) {
            metadataLock.withLock {
                val current = _sessions.value
                val updated = current.map { s ->
                    if (s.id != sessionId || s.thinkingEffort == effort) s
                    else s.copy(thinkingEffort = effort, updatedAt = System.currentTimeMillis())
                }
                if (updated != current) {
                    _sessions.value = updated
                    persist()
                }
            }
        }
    }

    /**
     * Claude's control-protocol mode names map back onto the app's modes. The
     * adapter normalizes what the user typed (`accept-edits`, `Accept Edits`),
     * so the same normalization is applied here; otherwise a mode the harness
     * accepted would be persisted as ASK and lost on reconnect.
     */
    private fun claudePermissionMode(argument: String): AgentPermissionMode =
        when (ClaudeStreamJsonProtocol.claudeModeOf(argument)) {
            "plan" -> AgentPermissionMode.PLAN
            "acceptEdits" -> AgentPermissionMode.ACCEPT_EDITS
            else -> AgentPermissionMode.ASK
        }

    private fun helpText(harness: AgentHarness): String {
        val builder = StringBuilder()
        builder.appendLine(appContext.getString(R.string.agent_slash_help_title))
        SlashCommands.forHarness(harness).forEach { command ->
            builder.append("/").append(command.name)
            builder.append(" — ")
            builder.append(appContext.getString(command.descriptionRes))
            if (command.action == SlashAction.UNSUPPORTED) {
                builder.append(" (")
                builder.append(appContext.getString(R.string.agent_slash_unsupported_short))
                builder.append(")")
            }
            builder.appendLine()
        }
        return builder.toString().trimEnd()
    }

    private fun statusText(session: AgentSession): String {
        val builder = StringBuilder()
        fun line(labelRes: Int, value: String) {
            builder.append(appContext.getString(labelRes)).append(": ").appendLine(value)
        }
        line(R.string.agent_harness, appContext.getString(session.harness.labelRes))
        session.version?.let { line(R.string.agent_version, it) }
        line(R.string.agent_connection_label, session.connectionName)
        line(R.string.agent_workspace_label, session.workspace)
        line(
            R.string.agent_model_label,
            session.model ?: appContext.getString(R.string.agent_error_no_model),
        )
        line(R.string.agent_permission_mode, appContext.getString(session.permissionMode.labelRes))
        // DEFAULT means "no choice was made", so the line only appears once a
        // level is actually in effect; OpenCode sessions never leave DEFAULT.
        if (session.thinkingEffort != AgentThinkingEffort.DEFAULT) {
            line(R.string.agent_effort_label, appContext.getString(session.thinkingEffort.labelRes))
        }
        // The context line follows the same honesty rule as the rest of the
        // feature: it appears only once a turn reported both the tokens and
        // the model's window.
        latestContext(session.id)?.let { (tokens, window) ->
            line(
                R.string.agent_context_label,
                "${AgentTokenFormat.count(tokens)}/${AgentTokenFormat.count(window)} " +
                    "(${AgentTokenFormat.percent(tokens, window)})",
            )
        }
        line(R.string.agent_status, appContext.getString(session.status.labelRes))
        session.remoteSessionId?.let { line(R.string.agent_remote_session, it) }
        return builder.toString().trimEnd()
    }

    /**
     * The newest turn boundary that reported both a context usage and the
     * model's window, or null when no turn reported them. Shared by `/status`
     * and the session details dialog.
     */
    internal fun latestContext(sessionId: String): Pair<Long, Long>? {
        val usage = timeline(sessionId).latestContextUsage ?: return null
        return usage.contextTokens!! to usage.contextWindow!!
    }

    private fun usageText(sessionId: String): String {
        val timeline = timeline(sessionId)
        val usage = timeline.entries
            .filterIsInstance<AgentTimelineEntry.TurnBoundary>()
            .mapNotNull { it.usage }
        val input = usage.mapNotNull { it.inputTokens }.sum().takeIf { usage.isNotEmpty() }
        val output = usage.mapNotNull { it.outputTokens }.sum().takeIf { usage.isNotEmpty() }
        if (usage.isEmpty() || (input == 0L && output == 0L)) {
            return appContext.getString(R.string.agent_slash_usage_none)
        }
        val builder = StringBuilder(
            appContext.getString(
                R.string.agent_slash_usage_total,
                input?.toString() ?: "?",
                output?.toString() ?: "?",
            )
        )
        // The context line follows the header indicator exactly
        // ([AgentTimeline.latestContextUsage]): the newest turn that reported
        // both a usage and the model's window, retired by a completed
        // compaction until a newer turn reports. A session where the harness
        // never reported a window simply has no line, and none is invented
        // for it.
        val context = timeline.latestContextUsage
        if (context != null) {
            builder.appendLine()
            builder.append(
                appContext.getString(
                    R.string.agent_slash_usage_context,
                    AgentTokenFormat.count(context.contextTokens ?: 0L),
                    AgentTokenFormat.count(context.contextWindow ?: 0L),
                    AgentTokenFormat.percent(context.contextTokens ?: 0L, context.contextWindow ?: 0L),
                )
            )
        }
        return builder.toString()
    }

    private fun modelInfoText(session: AgentSession): String {
        val current = session.model?.takeIf { it.isNotBlank() }
        val head = if (current == null) {
            appContext.getString(R.string.agent_slash_model_default)
        } else {
            appContext.getString(R.string.agent_slash_model_current, current)
        }
        return "$head\n${appContext.getString(R.string.agent_slash_model_hint)}"
    }

    /**
     * Ask the live harness what background work this session still owns. The
     * adapter publishes the answer as a BackgroundJobs row on the session's
     * event stream, so an unviewed session keeps the same transcript as a
     * session that is on screen.
     */
    suspend fun refreshBackgroundJobs(sessionId: String) {
        val handle = live[sessionId] ?: throw AgentException(noLiveMessage())
        handle.refreshBackgroundJobs()
    }

    /** Cancel one background job. The job's own end state arrives over the event stream. */
    suspend fun cancelBackgroundJob(sessionId: String, jobId: String) {
        val handle = live[sessionId] ?: throw AgentException(noLiveMessage())
        handle.cancelBackgroundJob(jobId)
    }

    /** The child sessions this session spawned, loaded on demand for its details. */
    suspend fun listSubagents(sessionId: String): List<AgentBackgroundJob> {
        val handle = live[sessionId] ?: throw AgentException(noLiveMessage())
        return handle.listSubagents()
    }

    /**
     * Repair the transcript from the harness's own history. Called when a chat
     * screen opens on an already-live session, where a reconnect never happened
     * but the turn may have completed while the screen was away.
     */
    suspend fun refreshHistory(sessionId: String) {
        val handle = live[sessionId] ?: return
        handle.refreshHistory()
    }

    /**
     * The slash commands this session's server has already refused for want of a
     * route. Empty for a session that is not live: without a transport there is
     * nothing measured, and the composer should not hide commands on a guess.
     */
    fun unavailableSlashCommands(sessionId: String): Set<String> =
        live[sessionId]?.unavailableSlashCommands().orEmpty()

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

    /**
     * Ends a session's detached harness when there is no live handle to ask
     * (the common case: the user disconnected first, then deleted). Wired by the
     * application, which owns the SSH stack; the store only knows the session.
     */
    var remoteTerminator: (suspend (AgentSession) -> Unit)? = null

    suspend fun delete(sessionId: String) {
        if (!isSafeSessionId(sessionId)) return
        val session = session(sessionId)
        withContext(Dispatchers.IO) {
            val lock = lockFor(sessionId)
            lock.withLock {
                // Deleting the session is the one action that must also end the
                // detached harness on the server; closing the channel alone only
                // detaches from it. When no live handle is registered (already
                // disconnected, or the service detached it first) the remote
                // process would otherwise outlive the row that could stop it, so
                // the application's terminator is used instead.
                val handle = live[sessionId]
                if (handle != null) {
                    handle.terminateRemote()
                } else if (session != null) {
                    remoteTerminator?.let { terminate ->
                        runCatching { terminate(session) }
                    }
                }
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
        // Each entry is parsed on its own so one damaged row cannot take the
        // whole list with it. A blob that is not a JSON array at all is kept under
        // a backup key before the empty list is written: a single corrupt write
        // must not destroy every session permanently.
        val parsed = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                runCatching {
                    arr.optJSONObject(i)
                        ?.let(AgentSessionCodec::fromJson)
                        ?.takeIf { isSafeSessionId(it.id) }
                }.getOrNull()
            }
        }.getOrNull()
        if (parsed == null) {
            prefs.edit { putString(KEY_SESSIONS_BACKUP, raw) }
            _sessions.value = emptyList()
            persist()
            return
        }
        if (parsed.size != runCatching { JSONArray(raw).length() }.getOrDefault(parsed.size)) {
            prefs.edit { putString(KEY_SESSIONS_BACKUP, raw) }
        }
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
            // lastError is shown verbatim in the session header, so it crosses the
            // same sanitizer as the transcript and is bounded to a line or two.
            is AgentEvent.Error ->
                if (event.terminal) AgentSanitizer.clean(event.message, 400) else existing.lastError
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
        var timeline = AgentTimeline()
        for (event in eventLogSequence(sessionId)) {
            timeline = timeline.apply(event)
        }
        return timeline
    }

    /** Stream persisted events across the rotated log and current log, oldest first. */
    private fun eventLogSequence(sessionId: String): Sequence<AgentEvent> = sequence {
        val files = listOf(File(logFile(sessionId).path + ".1"), logFile(sessionId))
            .filter { it.isFile }
        for (file in files) {
            try {
                file.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        AgentEventCodec.fromJson(line)?.let { yield(it) }
                    }
                }
            } catch (_: Exception) {
                // A damaged/truncated tail is treated like a missing line; never
                // let one bad log line block opening or paging the transcript.
            }
        }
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


/** The OpenCode server a child row must borrow from its parent. */
internal data class SubagentServerHandoff(
    val port: Int?,
    val ownerSessionId: String?,
)

/**
 * Where a sub-agent child finds its live harness server.
 *
 * - OpenCode private parent: owner is the parent session (its screen has the port/env).
 * - OpenCode discovered parent: copy the parent's external port and owner as-is.
 * - OpenCode child of a child: keep the root owner instead of nesting ownership.
 * - Codex/Claude: no OpenCode server handoff.
 */
internal fun subagentServerHandoff(
    parent: AgentSession,
    parentSessionId: String,
): SubagentServerHandoff {
    if (parent.harness != AgentHarness.OPENCODE) {
        return SubagentServerHandoff(port = null, ownerSessionId = null)
    }
    val owner = parent.externalServerOwnerId
        ?: if (parent.externalServerPort == null) parentSessionId else null
    return SubagentServerHandoff(
        port = parent.externalServerPort,
        ownerSessionId = owner,
    )
}
