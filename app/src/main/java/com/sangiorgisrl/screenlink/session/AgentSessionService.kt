package com.sangiorgisrl.screenlink.session

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.MainActivity
import com.sangiorgisrl.screenlink.NotificationIntents
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.i18n.resolve
import com.sangiorgisrl.screenlink.ssh.friendlySshError
import com.sangiorgisrl.screenlink.ScreenLinkApp
import com.sangiorgisrl.screenlink.agent.AgentAdapter
import com.sangiorgisrl.screenlink.agent.AgentEvent
import com.sangiorgisrl.screenlink.agent.AgentEventSink
import com.sangiorgisrl.screenlink.agent.AgentException
import com.sangiorgisrl.screenlink.agent.AgentLiveHandle
import com.sangiorgisrl.screenlink.agent.AgentRunnerOwnership
import com.sangiorgisrl.screenlink.agent.AgentSession
import com.sangiorgisrl.screenlink.agent.AgentSessionStatus
import com.sangiorgisrl.screenlink.agent.AgentSessionStore
import com.sangiorgisrl.screenlink.agent.ApprovalDecision
import com.sangiorgisrl.screenlink.i18n.AppLocale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Foreground service that OWNS live agent transports.
 *
 * A chat screen can be destroyed, rotated, or backgrounded without killing the
 * agent process. The service keeps one [AgentRunner] per session; the runner owns
 * the SSH session + protocol adapter and publishes normalized events into the
 * application-scoped [AgentSessionStore].
 */
@SuppressLint("InlinedApi")
class AgentSessionService : Service() {

    companion object {
        private const val CHANNEL_ID = "screenlink_agents"
        private const val NOTIFICATION_ID = 3

        const val ACTION_START = "com.sangiorgisrl.screenlink.action.AGENT_START"
        const val ACTION_STOP = "com.sangiorgisrl.screenlink.action.AGENT_STOP"
        const val ACTION_STOP_ALL = "com.sangiorgisrl.screenlink.action.AGENT_STOP_ALL"
        const val EXTRA_SESSION_ID = "agentSessionId"
        /**
         * Set on [ACTION_STOP] when the user is deleting the session. A plain
         * stop only detaches from the detached harness; deleting must also end
         * the remote process, or the Screen session, its holders and its secret
         * stay on the host with no row left to clean them up.
         */
        const val EXTRA_TERMINATE = "agentTerminateRemote"

        /**
         * Process-wide ownership tokens. A runner may outlive its service
         * instance (cleanup is asynchronous), so a newer runner must be able to
         * take over a session without the old cleanup detaching the new live
         * handle or overwriting its status.
         */
        private val runnerOwnership = AgentRunnerOwnership()

        fun start(context: Context, sessionId: String) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, AgentSessionService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_SESSION_ID, sessionId)
                },
            )
        }

        fun stop(context: Context, sessionId: String, terminateRemote: Boolean = false) {
            context.startService(
                Intent(context, AgentSessionService::class.java).apply {
                    action = ACTION_STOP
                    putExtra(EXTRA_SESSION_ID, sessionId)
                    putExtra(EXTRA_TERMINATE, terminateRemote)
                },
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val runners = ConcurrentHashMap<String, AgentRunner>()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var destroyed = false

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(AppLocale.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
                val terminate = intent.getBooleanExtra(EXTRA_TERMINATE, false)
                if (sessionId != null) {
                    runners.remove(sessionId)?.let { runner ->
                        runner.detachLiveHandle()
                        runner.shutdown(terminate)
                    }
                } else {
                    stopAll(terminate)
                }
                maybeStop()
                return START_NOT_STICKY
            }

            ACTION_STOP_ALL -> {
                stopAll()
                maybeStop()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: return START_NOT_STICKY
                val app = application as ScreenLinkApp
                val session = app.agents.session(sessionId)
                if (session == null) {
                    // Never stop a service that is also carrying other sessions.
                    if (runners.isEmpty()) {
                        startForegroundWith(
                            getString(R.string.agent_title),
                            getString(R.string.agent_error_session_missing),
                        )
                        stopSelf()
                    } else {
                        refreshNotification()
                    }
                    return START_NOT_STICKY
                }
                // Android 12+ requires startForeground within five seconds of a
                // startForegroundService() call; do it before any duplicate check.
                if (runners.isEmpty()) {
                    startForegroundWith(
                        getString(R.string.agent_title),
                        getString(R.string.agent_starting),
                    )
                }
                val existing = runners[sessionId]
                if (existing != null) {
                    // A live row means this is a duplicate start. If the row is
                    // no longer live (for example it is ERROR while the old
                    // runner is still finishing), Reconnect is a deliberate
                    // replacement request; start a fresh epoch and let the old
                    // cleanup become inert.
                    //
                    // The runner check closes the window before the status flips
                    // to CONNECTING: two fast Reconnect taps must not attach a
                    // second reader to the same pipes, which would split the
                    // harness's output between two adapters.
                    val live = app.agents.session(sessionId)?.status?.isLive == true
                    if (live || (!existing.isStopping && !existing.isFinished)) {
                        refreshNotification()
                        return START_NOT_STICKY
                    }
                    runners.remove(sessionId, existing)
                    existing.detachLiveHandle()
                    existing.shutdown()
                }
                val epoch = runnerOwnership.begin(sessionId)
                val runner = AgentRunner(sessionId, session, epoch) { stopped ->
                    // Conditional removal: an old runner must never remove the
                    // replacement that took over the same session.
                    runners.remove(sessionId, stopped)
                    requestStopCheck()
                }
                runners[sessionId] = runner
                refreshNotification()
                scope.launch { runner.run() }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        stopAll()
        scope.cancel()
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        super.onTimeout(startId, fgsType)
        stopAll()
        maybeStop()
    }

    private fun stopAll(terminateRemote: Boolean = false) {
        runners.values.forEach { runner ->
            runner.detachLiveHandle()
            runner.shutdown(terminateRemote)
        }
        runners.clear()
    }

    private fun maybeStop() {
        if (destroyed) return
        if (runners.isEmpty()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /**
     * Runner cleanup runs on an IO coroutine. Serialize the stop/refresh decision
     * with onStartCommand on the main thread so a new session cannot be added
     * between "runners is empty" and stopSelf().
     */
    private fun requestStopCheck() {
        mainHandler.post {
            if (destroyed) return@post
            if (runners.isEmpty()) maybeStop() else refreshNotification()
        }
    }

    private fun refreshNotification() {
        val count = runners.size.coerceAtLeast(1)
        val singleSession = runners.keys.singleOrNull()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(
                resources.getQuantityString(R.plurals.agent_notification_running, count, count),
                getString(R.string.agent_notification_tap),
                singleSession,
            ),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun startForegroundWith(title: String, line: String) {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(title, line, null),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun buildNotification(title: String, line: String, sessionId: String?): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            NotificationIntents.OPEN_AGENTS,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(MainActivity.EXTRA_OPEN_AGENTS, true)
                if (sessionId != null) putExtra(MainActivity.EXTRA_AGENT_SESSION_ID, sessionId)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopAll = PendingIntent.getService(
            this,
            NotificationIntents.AGENTS_STOP_ALL,
            Intent(this, AgentSessionService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(line)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, getString(R.string.agent_notification_stop_all), stopAll)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.agent_notification_channel),
                NotificationManager.IMPORTANCE_LOW,
            )
        )
    }

    private inner class AgentRunner(
        private val sessionId: String,
        private val agent: AgentSession,
        private val epoch: Long,
        private val onStopped: (AgentRunner) -> Unit,
    ) {
        private val app get() = application as ScreenLinkApp
        private val store: AgentSessionStore get() = app.agents
        private val runScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val stopping = AtomicBoolean(false)
        private val cleanupLock = Mutex()
        /** Serializes the live-handle field with the service's immediate detach path. */
        private val handleLock = Any()
        private var cleanupDone = false
        /** A runner that is shutting down may be replaced; one that is not may not. */
        val isStopping: Boolean get() = stopping.get()
        val isFinished: Boolean get() = cleanupDone
        private var stoppedNotified = false
        @Volatile private var jschSession: Session? = null
        @Volatile private var adapter: AgentAdapter? = null
        @Volatile private var sink: AgentEventSink? = null
        @Volatile private var liveHandle: AgentLiveHandle? = null
        @Volatile private var terminateOnCleanup = false
        private var runJob: Job? = null

        /** True while this runner is still the one that owns the session's row. */
        private fun ownsSession(): Boolean = runnerOwnership.isCurrent(sessionId, epoch)

        fun run() {
            runJob = runScope.launch {
                var endpoint: String? = null
                try {
                    if (stopping.get()) return@launch
                    // Load the prior transcript before any live event can update
                    // the status, so an approval answer sees the whole pending set.
                    store.ensureTimeline(sessionId)
                    if (!ownsSession()) return@launch
                    store.markStatus(sessionId, AgentSessionStatus.CONNECTING)
                    val connection = app.repository.getSshConnection(agent.connectionId)
                        ?: throw AgentException(getString(R.string.agent_error_connection_missing))
                    val keys = app.repository.getSshKeysForConnection(agent.connectionId)
                    ensureActive()
                    endpoint = "${connection.host}:${connection.port}"
                    val session = app.sshConnector.connect(connection, keys)
                    jschSession = session
                    ensureActive()
                    val eventSink = AgentEventSink(tag = "Agent-${agent.harness.id}")
                    sink = eventSink
                    val liveAdapter = app.agentAdapters.create(session, agent, eventSink)
                    adapter = liveAdapter
                    // A harness that is still running is still waiting on any
                    // approval it asked for. Clearing those cards would resolve
                    // them in the UI while the remote turn stays blocked forever,
                    // so only a fresh process has its pending approvals cleared.
                    val reattaching = runCatching { liveAdapter.remoteIsAlive() }.getOrDefault(false)
                    if (!reattaching) {
                        store.clearPendingApprovals(sessionId)
                    }
                    liveAdapter.connect()
                    ensureActive()
                    val handle = object : AgentLiveHandle {
                        override suspend fun sendPrompt(text: String) = liveAdapter.sendPrompt(text)
                        override suspend fun runCommand(name: String, args: String) =
                            liveAdapter.runCommand(name, args)
                        override suspend fun respondApproval(id: String, decision: ApprovalDecision) =
                            liveAdapter.respondApproval(id, decision)
                        override suspend fun respondUserInput(
                            id: String,
                            answers: Map<String, List<String>>,
                        ) = liveAdapter.respondUserInput(id, answers)
                        override suspend fun respondForm(
                            id: String,
                            answers: Map<String, com.sangiorgisrl.screenlink.agent.AgentFormValue>,
                        ) = liveAdapter.respondForm(id, answers)
                        override suspend fun cancelForm(id: String) = liveAdapter.cancelForm(id)
                        override suspend fun interrupt() = liveAdapter.interrupt()
                        override suspend fun terminateRemote() = liveAdapter.terminateRemote()
                        override fun close() = shutdown()
                    }
                    liveHandle = handle
                    var registered = false
                    cleanupLock.withLock {
                        if (stopping.get() || cleanupDone) return@withLock
                        val registeredNow = synchronized(handleLock) {
                            if (stopping.get() || cleanupDone) {
                                false
                            } else {
                                liveHandle = handle
                                store.registerLive(sessionId, handle)
                                true
                            }
                        }
                        if (registeredNow) {
                            store.markStatus(sessionId, AgentSessionStatus.CONNECTED)
                            liveAdapter.remoteSessionId?.let {
                                store.setRemoteSessionId(sessionId, it)
                            }
                            registered = true
                        }
                    }
                    if (!registered) return@launch
                    liveAdapter.events.collect { event ->
                        // A replacement runner may own the session by now; its
                        // events are the ones the row should reflect.
                        if (!ownsSession()) return@collect
                        // appendEvent() applies the same AgentStatusPolicy that
                        // the JVM tests exercise, so the collector must not issue
                        // a second, unconditional status write that could override
                        // a preserved ERROR or a pending approval.
                        store.appendEvent(sessionId, event)
                        if (event is AgentEvent.SessionStarted) {
                            // appendEvent() already persisted the remote id; only
                            // the harness-reported model needs an extra write.
                            event.model?.let { store.setModel(sessionId, it) }
                        }
                    }
                } catch (e: CancellationException) {
                    // Expected when the user disconnects or the service stops.
                    throw e
                } catch (e: Exception) {
                    if (!stopping.get() && ownsSession() &&
                        store.session(sessionId)?.status != AgentSessionStatus.ERROR
                    ) {
                        // Keep a detailed harness/transport error that the event
                        // collector already persisted instead of replacing it with
                        // the generic exception text from this catch.
                        store.markStatus(
                            sessionId,
                            AgentSessionStatus.ERROR,
                            friendlySshError(e, endpoint).resolve(resources),
                        )
                    }
                } finally {
                    withContext(NonCancellable) { cleanupOnce() }
                }
            }
        }

        /**
         * Remove this runner's live handle immediately when a replacement is
         * starting, so the UI cannot send a prompt into the transport that is
         * about to be closed.
         */
        fun detachLiveHandle() {
            synchronized(handleLock) {
                liveHandle?.let { store.detachLive(sessionId, it) }
                liveHandle = null
            }
        }

        fun shutdown(terminateRemote: Boolean = false) {
            if (terminateRemote) terminateOnCleanup = true
            if (!stopping.compareAndSet(false, true)) return
            runJob?.cancel()
            runScope.launch {
                withContext(NonCancellable) { cleanupOnce() }
            }
        }

        private suspend fun cleanupOnce() = cleanupLock.withLock {
            if (cleanupDone) return@withLock
            cleanupDone = true
            // Deleting a session must also end the detached harness; a plain stop
            // only detaches from it.
            if (terminateOnCleanup) runCatching { adapter?.terminateRemote() }
            runCatching { sink?.close() }
            sink = null
            // Detach, rather than closeLive(): closeLive() invokes the
            // handle's close(), which would set stopping=true even for a
            // natural process exit and turn it into a misleading STOPPED
            // status. The conditional overload keeps a replacement runner's
            // newer handle intact.
            synchronized(handleLock) {
                liveHandle?.let { store.detachLive(sessionId, it) }
                liveHandle = null
            }
            runCatching { adapter?.close() }
            adapter = null
            runCatching { jschSession?.disconnect() }
            jschSession = null
            // Closing the adapter and disconnecting SSH take real time. A
            // replacement runner may have started (and marked CONNECTED) in that
            // window, so ownership is sampled here, after the slow work, and not
            // before it.
            if (runnerOwnership.isCurrent(sessionId, epoch)) {
                if (stopping.get()) {
                    store.markStatus(sessionId, AgentSessionStatus.STOPPED)
                } else {
                    val current = store.session(sessionId)?.status
                    if (current != AgentSessionStatus.ERROR) {
                        // A clean process exit is not an error. The adapter already
                        // put a localized PROCESS_ENDED notice in the transcript;
                        // leave the header free of a red error string.
                        store.markStatus(sessionId, AgentSessionStatus.DISCONNECTED)
                    }
                }
                runnerOwnership.finish(sessionId, epoch)
            }
            notifyStoppedOnce()
            // The runner has no further work once cleanup has completed.
            runScope.cancel()
        }

        private fun notifyStoppedOnce() {
            if (stoppedNotified) return
            stoppedNotified = true
            onStopped(this)
        }
    }
}
