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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.MainActivity
import com.sangiorgisrl.screenlink.NotificationIntents
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.i18n.UiText
import com.sangiorgisrl.screenlink.i18n.resolve
import com.sangiorgisrl.screenlink.net.Connectivity
import com.sangiorgisrl.screenlink.net.NetworkPath
import com.sangiorgisrl.screenlink.net.DialDiagnosis
import com.sangiorgisrl.screenlink.net.TimeoutPhase
import com.sangiorgisrl.screenlink.ssh.BannerRecord
import com.sangiorgisrl.screenlink.ssh.HandshakeWindow
import com.sangiorgisrl.screenlink.ssh.friendlySshError
import com.sangiorgisrl.screenlink.ssh.isDeadTransport
import com.sangiorgisrl.screenlink.settings.VpnSafePolicy
import com.sangiorgisrl.screenlink.ScreenLinkApp
import com.sangiorgisrl.screenlink.agent.AgentAdapter
import com.sangiorgisrl.screenlink.agent.AgentApprovalKind
import com.sangiorgisrl.screenlink.agent.AgentAskAlert
import com.sangiorgisrl.screenlink.agent.AgentAskAlertPolicy
import com.sangiorgisrl.screenlink.agent.AgentEvent
import com.sangiorgisrl.screenlink.agent.AgentEventSink
import com.sangiorgisrl.screenlink.agent.AgentException
import com.sangiorgisrl.screenlink.agent.AgentLiveHandle
import com.sangiorgisrl.screenlink.agent.AgentRunnerOwnership
import com.sangiorgisrl.screenlink.agent.AgentStartAction
import com.sangiorgisrl.screenlink.agent.AgentStartDecision
import com.sangiorgisrl.screenlink.agent.AgentSanitizer
import com.sangiorgisrl.screenlink.agent.AgentSession
import com.sangiorgisrl.screenlink.agent.AgentStreamDeath
import com.sangiorgisrl.screenlink.agent.AgentSessionStatus
import com.sangiorgisrl.screenlink.agent.AgentSessionStore
import com.sangiorgisrl.screenlink.agent.AgentSessionTitles
import com.sangiorgisrl.screenlink.agent.AgentTurnAlert
import com.sangiorgisrl.screenlink.agent.AgentTurnAlertPolicy
import com.sangiorgisrl.screenlink.agent.ApprovalDecision
import com.sangiorgisrl.screenlink.i18n.AppLocale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
        private const val TAG = "AgentSession"
        private const val CHANNEL_ID = "screenlink_agents"
        private const val NOTIFICATION_ID = 3

        const val ACTION_START = "com.sangiorgisrl.screenlink.action.AGENT_START"
        const val ACTION_STOP = "com.sangiorgisrl.screenlink.action.AGENT_STOP"
        const val ACTION_STOP_ALL = "com.sangiorgisrl.screenlink.action.AGENT_STOP_ALL"
        const val EXTRA_SESSION_ID = "agentSessionId"

        /**
         * A separate channel for "this agent finished a turn": the ongoing service
         * notification must stay silent, while a finished turn is allowed to make a
         * sound and be silenced on its own from the system settings.
         */
        private const val TURN_CHANNEL_ID = "screenlink_agent_turns"

        /**
         * One notification per session, so two agents finishing at once do not
         * replace each other. The ids are handed out above the base, clear of the
         * service notification and of the other services' ids.
         */
        private const val TURN_ALERT_ID_BASE = 1000
        private val turnAlertIds = ConcurrentHashMap<String, Int>()

        /**
         * Handed out from one counter, not from `turnAlertIds.size`: reading the map
         * from inside `computeIfAbsent` can hand two sessions the same id when they
         * finish at the same moment, and then one notification would replace the other.
         */
        private val nextTurnAlertId = AtomicInteger(TURN_ALERT_ID_BASE)

        private fun turnAlertNotificationId(sessionId: String): Int =
            turnAlertIds.computeIfAbsent(sessionId) { nextTurnAlertId.getAndIncrement() }

        /** Drop a session's finished-turn notification when the session goes away. */
        fun cancelTurnAlert(context: Context, sessionId: String) {
            turnAlertIds.remove(sessionId)?.let { id ->
                context.getSystemService(NotificationManager::class.java).cancel(id)
            }
        }

        /**
         * A third channel, apart from the service's silent one and the finished-turn one:
         * a request for an answer is the only event that stops real work - nothing the
         * agent does next happens until the user replies - so it has to get a sound and a
         * heads-up, and it has to be silenceable without also silencing finished turns.
         */
        private const val ASK_CHANNEL_ID = "screenlink_agent_asks"

        /**
         * One question-notification per session, clear of the finished-turn ids: a session
         * that asks twice updates its own line instead of stacking three copies of the
         * same question, and it never replaces the notice that its turn finished.
         */
        private const val ASK_ALERT_ID_BASE = 2000
        private val askAlertIds = ConcurrentHashMap<String, Int>()
        private val nextAskAlertId = AtomicInteger(ASK_ALERT_ID_BASE)

        private fun askAlertNotificationId(sessionId: String): Int =
            askAlertIds.computeIfAbsent(sessionId) { nextAskAlertId.getAndIncrement() }

        /**
         * Drop a session's "needs an answer" notification: the question was answered, the
         * transcript is open in front of the user, or nothing is watching the session any
         * more. A notification that outlives all three says an answer is still owed when
         * it is not.
         */
        fun cancelAskAlert(context: Context, sessionId: String) {
            askAlertIds.remove(sessionId)?.let { id ->
                context.getSystemService(NotificationManager::class.java).cancel(id)
            }
        }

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

    /** The last reading of the phone's network path, to notice when it moves. */
    @Volatile private var connectivity = Connectivity.offline

    /**
     * Sessions whose tunnel died with the phone's network path, each with the number of
     * re-attachments already made for it (bounded by [NetworkPath.MAX_AUTO_DIALS]).
     *
     * The harness runs detached on the server precisely so that a dropped tunnel costs
     * nothing, so the app re-attaches it rather than leaving the row disconnected until
     * the user notices. The bound is what keeps a server that is simply down from being
     * re-attached forever.
     */
    private val heldForNetwork = ConcurrentHashMap<String, Int>()

    /** The single pump that works off [heldForNetwork]; see [pumpHeldForNetwork]. */
    private var pumpJob: Job? = null

    /**
     * Sessions whose automatic re-attaches ran out on the path they had.
     *
     * Their attempts were spent on a route that no longer answers, so the next time the
     * phone's network path changes they get one more round: a VPN coming back up over 5G
     * is new evidence, not another try at the old failure. A row the user stopped, or a
     * session that reached the harness again, leaves this set.
     */
    private val owedANewPath = ConcurrentHashMap.newKeySet<String>()

    /**
     * How long each session's NEXT dial handshake may take, once something has been
     * learned about this server. Re-attach rounds escalate it (see [HandshakeWindow]),
     * and a banner measured late widens it past the measured wait.
     */
    private val learnedHandshakeMs = ConcurrentHashMap<String, Int>()

    /** Each session's measured banner answer: see [BannerRecord]. */
    private val bannerRecord = BannerRecord()

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(AppLocale.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        watchNetworkPath()
    }

    /**
     * Follow the phone's network path.
     *
     * A tunnel stays on the network it was dialled over, so a Wi-Fi-to-cellular switch
     * or a VPN re-establishing itself over a new radio breaks it. The probe asks each
     * live tunnel one keepalive: one that survived the change (two access points on the
     * same network, say) is left running untouched, and one that did not is ended now
     * rather than after the keepalive budget, so the row stops claiming a connection
     * that no longer exists and the re-attach can start.
     *
     * Re-attaching is what the harness's detached design is for: the process never
     * stopped, and its pipes accept a new reader - the attach script waits for the
     * previous generation to stand down first, which is why starting a new runner here
     * is safe while the old one is still finishing its cleanup.
     */
    private fun watchNetworkPath() {
        val monitor = (application as ScreenLinkApp).connectivity
        monitor.start()
        connectivity = monitor.current.value
        scope.launch {
            monitor.current.collect { next ->
                val before = connectivity
                connectivity = next
                if (before == next) return@collect
                // Ask every tunnel whether it survived; the ones that did not end
                // themselves, and their rows are held for the pump below.
                runners.values.forEach { it.probeNetworkPath() }
                // And a session that ran out of attempts on the OLD path gets a fresh set
                // on the new one.
                owedANewPath.forEach { sessionId ->
                    owedANewPath.remove(sessionId)
                    heldForNetwork.putIfAbsent(sessionId, 0)
                }
                pumpHeldForNetwork()
            }
        }
    }

    /**
     * Re-attach every session this service is holding for the network, in bounded rounds.
     *
     * One pass over a list is not enough: the runner whose tunnel the probe disconnected
     * may still be finishing its cleanup when the first pass runs, and reading "a runner
     * still holds a transport" as "this session recovered" would drop the hold and leave
     * the row disconnected until the next network event. So a hold is only dropped when it
     * is resolved - the row is gone, the attempts ran out, or a runner is genuinely
     * attached again - and the pump keeps checking until none are left.
     */
    /**
     * The handshake window for this session's next dial: the escalated re-attach
     * window, widened by anything measured about this server.
     */
    private fun handshakeFor(sessionId: String): Int =
        maxOf(
            learnedHandshakeMs[sessionId] ?: 0,
            HandshakeWindow.forAttempt((heldForNetwork[sessionId] ?: 0) + 1),
        )

    /**
     * Hold an automatic re-attach until a VPN this phone has is actually carrying THIS
     * app: over a handover the radio changes first and the tunnel follows a moment later,
     * and a dial inside that window leaves over the plain network and stalls in silence.
     * Same rule (and same reasoning) as the terminal's; a public-address connection sees
     * "no tunnel at all" and dials straight away.
     */
    private suspend fun awaitVpnCarriesThisApp() = withContext(Dispatchers.IO) {
        val path = (application as ScreenLinkApp).connectivity.snapshot()
        if (!(path.capsKnown && path.hasVpnPath && !path.viaVpn)) return@withContext
        val until = System.currentTimeMillis() + NetworkPath.SETTLE_MS * 3
        while (System.currentTimeMillis() < until) {
            delay(NetworkPath.SETTLE_MS)
            val fresh = (application as ScreenLinkApp).connectivity.snapshot()
            if (!fresh.capsKnown || !fresh.hasVpnPath || fresh.viaVpn) return@withContext
        }
        // Still excluded: dial anyway - a split-tunnel choice is the user's, and the
        // failure wording names that case.
    }

    private fun pumpHeldForNetwork() {
        if (destroyed || pumpJob?.isActive == true) return
        pumpJob = scope.launch {
            // The first round waits for the VPN to be re-established over the new radio;
            // later rounds back off against a host that is simply down.
            var round = 0
            while (heldForNetwork.isNotEmpty()) {
                delay(
                    if (round == 0) {
                        NetworkPath.SETTLE_MS * 2
                    } else {
                        NetworkPath.dialDelayMs(round)
                    },
                )
                if (destroyed) return@launch
                val app = application as ScreenLinkApp
                for ((sessionId, made) in heldForNetwork.toMap()) {
                    // The row is gone (deleted): nothing to re-attach, and asking for it
                    // would put a "session missing" line in front of the user.
                    if (app.agents.session(sessionId) == null) {
                        heldForNetwork.remove(sessionId)
                        continue
                    }
                    val runner = runners[sessionId]
                    if (runner != null && runner.isStopping) {
                        // Still tearing down. Its own end puts the hold back and restarts
                        // this pump, so waiting here costs nothing.
                        continue
                    }
                    if (runner != null && runner.hasOpenTransport()) {
                        // Reached the harness again: nothing more is owed to this row.
                        heldForNetwork.remove(sessionId)
                        continue
                    }
                    if (made >= NetworkPath.MAX_AUTO_DIALS) {
                        // Out of automatic attempts: drop the hold so the row is left with
                        // its Reconnect button, and so a foreground service is not kept
                        // alive for a session nothing can bring back (a host that is simply
                        // down, say).
                        heldForNetwork.remove(sessionId)
                        owedANewPath.add(sessionId)
                        continue
                    }
                    heldForNetwork[sessionId] = made + 1
                    awaitVpnCarriesThisApp()
                    // The start path owns the guards (duplicate, replacing a finishing
                    // runner), so this is the same action the Reconnect button takes - not a
                    // second way into a session. A refused start (the app lost the right to
                    // raise a service) leaves the session held, and the button there.
                    runCatching { start(this@AgentSessionService, sessionId) }
                }
                round++
            }
            // Everything resolved (or given up): the text the notification reports is
            // whatever the runners now are, and the service may stop if none are left.
            runCatching { refreshNotification() }
            requestStopCheck()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
                val terminate = intent.getBooleanExtra(EXTRA_TERMINATE, false)
                if (sessionId != null) {
                    // A session the user stopped is not one to bring back on the next
                    // network event.
                    heldForNetwork.remove(sessionId)
                    owedANewPath.remove(sessionId)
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
                // A live row means this is a duplicate start. If the row is no
                // longer live (for example it is ERROR while the old runner is
                // still finishing), Reconnect is a deliberate replacement request;
                // start a fresh epoch and let the old cleanup become inert.
                //
                // The runner check closes the window before the status flips to
                // CONNECTING: two fast Reconnect taps must not attach a second
                // reader to the same pipes, which would split the harness's output
                // between two adapters.
                when (
                    AgentStartDecision.decide(
                        runnerPresent = existing != null,
                        rowIsLive = app.agents.session(sessionId)?.status?.isLive == true,
                        runnerStopping = existing?.isStopping == true,
                        runnerFinished = existing?.isFinished == true,
                        transportIsOpen = existing?.hasOpenTransport() == true,
                    )
                ) {
                    AgentStartAction.START -> Unit

                    AgentStartAction.KEEP -> {
                        refreshNotification()
                        return START_NOT_STICKY
                    }

                    // The row claims the session ended while its transport is still
                    // open, so what the user pressed describes the row, not the
                    // transport. Correct the row rather than refusing in silence:
                    // with a dead-looking row the screen refuses prompts and every
                    // Reconnect does nothing.
                    AgentStartAction.RESTATE_ROW -> {
                        scope.launch {
                            app.agents.markStatus(sessionId, AgentSessionStatus.CONNECTED)
                        }
                        refreshNotification()
                        return START_NOT_STICKY
                    }

                    AgentStartAction.REPLACE_RUNNER -> {
                        existing?.let { stale ->
                            runners.remove(sessionId, stale)
                            stale.detachLiveHandle()
                            stale.shutdown()
                        }
                    }
                }
                val epoch = runnerOwnership.begin(sessionId)
                val runner = AgentRunner(sessionId, session, epoch) { stopped ->
                    // Conditional removal: an old runner must never remove the
                    // replacement that took over the same session.
                    runners.remove(sessionId, stopped)
                    if (stopped.endedByNetworkPath && !stopped.isStopping) {
                        // The network, not the user, ended this tunnel: hold it so the
                        // next pass on the new path re-attaches it. putIfAbsent keeps the
                        // attempt count a previous re-attach already earned.
                        heldForNetwork.putIfAbsent(sessionId, 0)
                        // This is the moment the re-attach becomes possible: the previous
                        // runner is off the map, so the pump can take the row over.
                        pumpHeldForNetwork()
                        // The runner count the notification reports just changed, and a
                        // session held for the network is not a running session.
                        runCatching { refreshNotification() }
                    }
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
        // Everything stopped here was stopped on purpose: none of it is owed a
        // re-attach on the next network event.
        heldForNetwork.clear()
        owedANewPath.clear()
        learnedHandshakeMs.clear()
        runners.values.forEach { runner ->
            runner.detachLiveHandle()
            runner.shutdown(terminateRemote)
        }
        runners.clear()
    }

    private fun maybeStop() {
        if (destroyed) return
        // A session held for the network is still this service's business: stopping here
        // would drop the connectivity reader that re-attaches it, and the row would sit
        // disconnected until the user happened to come back.
        if (runners.isEmpty() && heldForNetwork.isEmpty() && owedANewPath.isEmpty()) {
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
        // A session held for the network has no runner: the notification must not claim a
        // running session over a phone whose tunnels are gone.
        val heldOnly = runners.isEmpty() && (heldForNetwork.isNotEmpty() || owedANewPath.isNotEmpty())
        val count = runners.size.coerceAtLeast(1)
        val singleSession = runners.keys.singleOrNull()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(
                title = if (heldOnly) {
                    getString(R.string.app_name)
                } else {
                    resources.getQuantityString(R.plurals.agent_notification_running, count, count)
                },
                line = if (heldOnly) {
                    getString(R.string.notif_reconnecting)
                } else {
                    getString(R.string.agent_notification_tap)
                },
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
        manager.createNotificationChannel(
            NotificationChannel(
                TURN_CHANNEL_ID,
                getString(R.string.agent_notification_channel_turns),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = getString(R.string.agent_notification_channel_turns_help)
            }
        )
        // Higher importance than the finished-turn channel on purpose: a finished turn can
        // wait to be read, an unanswered question holds the agent - and anything it was
        // mid-way through doing - indefinitely.
        manager.createNotificationChannel(
            NotificationChannel(
                ASK_CHANNEL_ID,
                getString(R.string.agent_notification_channel_asks),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = getString(R.string.agent_notification_channel_asks_help)
            }
        )
    }

    /**
     * Tell the user which agent finished, with the end of its answer, so they can
     * decide whether to go and read now. Tapping opens that session's chat.
     */
    private fun postTurnAlert(session: AgentSession, alert: AgentTurnAlert) {
        val contentIntent = agentSessionIntent(session)
        val body = alert.snippet
            ?.let { AgentSanitizer.clean(it, AgentTurnAlertPolicy.SNIPPET_CHARS) }
            ?: getString(session.harness.labelRes)
        getSystemService(NotificationManager::class.java).notify(
            turnAlertNotificationId(session.id),
            NotificationCompat.Builder(this, TURN_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(
                    getString(
                        if (alert.failed) R.string.agent_turn_failed_title else R.string.agent_turn_done_title,
                        agentRowName(session), // "<harness> · <session name>", as the row reads it
                    )
                )
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .build(),
        )
    }

    /**
     * Tell the user an agent has stopped until they answer it, with the question itself
     * in the line, so the answer can be given from wherever the notification is tapped.
     *
     * Deliberately no inline answers: approving a command or a permission is a decision
     * this app renders on purpose (the exact command, what "allow for session" would
     * grant, the form's validation), and a button in the shade would be a second,
     * unguarded path to the same wire call.
     */
    private fun postAskAlert(session: AgentSession, alert: AgentAskAlert) {
        val contentIntent = agentSessionIntent(session)
        val kind = when (alert.kind) {
            AgentApprovalKind.PERMISSION -> R.string.agent_ask_permission
            AgentApprovalKind.USER_INPUT -> R.string.agent_ask_user_input
            AgentApprovalKind.FORM -> R.string.agent_ask_form
        }
        val question = alert.headline ?: getString(kind)
        // A plural, not "%d more waiting": the count inflects in the language that is
        // active when the notification is read (Italian has one/other forms here), and the
        // question text rides along as the first argument.
        val body = if (alert.waiting > 0) {
            resources.getQuantityString(
                R.plurals.agent_ask_body_more,
                alert.waiting,
                question,
                alert.waiting,
            )
        } else {
            question
        }
        getSystemService(NotificationManager::class.java).notify(
            askAlertNotificationId(session.id),
            NotificationCompat.Builder(this, ASK_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(getString(R.string.agent_ask_title, agentRowName(session)))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .build(),
        )
    }

    /**
     * The intent both agent notifications use: one session's chat, and only that one.
     *
     * The component and the extras are identical for every session and PendingIntent.lookup
     * ignores extras, so the data URI is what keeps one session's tap from opening another
     * one's transcript - which, for a question notification, would put the answer in the
     * wrong session.
     */
    private fun agentSessionIntent(session: AgentSession): PendingIntent =
        PendingIntent.getActivity(
            this,
            NotificationIntents.OPEN_AGENT_SESSION,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                data = "screenlink://agent/${session.id}".toUri()
                putExtra(MainActivity.EXTRA_OPEN_AGENTS, true)
                putExtra(MainActivity.EXTRA_AGENT_SESSION_ID, session.id)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** Name the agent the way the list row does: harness first, then the session name. */
    private fun agentRowName(session: AgentSession): String =
        "${getString(session.harness.labelRes)} · " +
            AgentSessionTitles.withModel(session.title, session.model)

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
        @Volatile private var liveRegistered = false
        private var runJob: Job? = null
        private var eventCollector: Deferred<Unit>? = null

        /** True while this runner is still the one that owns the session's row. */
        private fun ownsSession(): Boolean = runnerOwnership.isCurrent(sessionId, epoch)

        fun run() {
            runJob = runScope.launch {
                var endpoint: String? = null
                // Dialed address, kept for the banner probe: a handshake that went quiet
                // has to be asked whether the host ever speaks at all.
                var dialHost: String? = null
                var dialPort = 0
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
                    dialHost = connection.host
                    dialPort = connection.port
                    // The re-attach rounds escalate the handshake window, and a banner
                    // measured late (or a server that never speaks) is remembered per
                    // session: a host slow to START a session must not keep meeting a
                    // 15 s give-up while slower SSH apps wait it out silently.
                    val handshakeMs = handshakeFor(sessionId)
                    // Network-aware transport: Wi-Fi has the headroom for the
                    // post-quantum KEX and normal packets; mobile data gets the
                    // MSS clamp and small channel packets. The user can override
                    // both from Settings.
                    val path = app.connectivity.snapshot()
                    val settings = app.settings
                    val smallMss = VpnSafePolicy.shouldClamp(settings.vpnSafeMode, path)
                    val postQuantum = VpnSafePolicy.postQuantum(settings.postQuantumOnWifi, path)
                    val session = app.sshConnector.connect(
                        connection,
                        keys,
                        handshakeMs,
                        smallMss = smallMss,
                        postQuantum = postQuantum,
                    )
                    jschSession = session
                    bannerRecord.clear(sessionId)
                    ensureActive()
                    val eventSink = AgentEventSink(tag = "Agent-${agent.harness.id}")
                    sink = eventSink
                    val liveAdapter = app.agentAdapters.create(
                        session,
                        agent,
                        eventSink,
                        vpnSafe = smallMss,
                    )
                    adapter = liveAdapter
                    // Start draining the event sink BEFORE connect(). Child
                    // history hydration emits many events during connect(); with no
                    // consumer they fill the bounded channel, block the connecting
                    // thread for 5 s per event and are then dropped.
                    // UNDISPATCHED starts collection immediately until receive()
                    // suspends, so a consumer is guaranteed ready before connect().
                    // async (not launch on SupervisorJob) preserves a collector
                    // failure so await() rethrows it into the runner's catch.
                    eventCollector = runScope.async(start = CoroutineStart.UNDISPATCHED) {
                        liveAdapter.events.collect { event ->
                            // A replacement runner may own the session by now; its
                            // events are the ones the row should reflect.
                            if (!ownsSession()) return@collect
                            // appendEvent() applies the same AgentStatusPolicy that
                            // the JVM tests exercise, so the collector must not issue
                            // a second, unconditional status write that could override
                            // a preserved ERROR or a pending approval.
                            store.appendEvent(sessionId, event)
                            when (event) {
                                is AgentEvent.AssistantMessage -> store.noteAnswer(sessionId, event.text)
                                is AgentEvent.TurnFinished ->
                                    if (liveRegistered) raiseTurnAlert(event)
                                is AgentEvent.ApprovalRequest ->
                                    if (liveRegistered) raiseAskAlert(event)
                                is AgentEvent.ApprovalResolved ->
                                    if (liveRegistered) settleAskAlert(event)
                                else -> Unit
                            }
                            if (event is AgentEvent.SessionStarted) {
                                // appendEvent() already persisted the remote id; only
                                // the harness-reported model needs an extra write.
                                event.model?.let { store.setModel(sessionId, it) }
                            }
                        }
                    }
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
                        override suspend fun refreshBackgroundJobs() =
                            liveAdapter.refreshBackgroundJobs()
                        override suspend fun listSubagents() =
                            liveAdapter.listSubagents()
                        override suspend fun cancelBackgroundJob(id: String) =
                            liveAdapter.cancelBackgroundJob(id)
                        override suspend fun refreshHistory() =
                            liveAdapter.refreshHistory()
                        override fun unavailableSlashCommands(): Set<String> =
                            liveAdapter.unavailableSlashCommands()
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
                            // Hydration events may already have moved the row to
                            // IDLE/WAITING/ERROR/RUNNING; only a still-CONNECTING row
                            // is promoted, never clobbering a meaningful status.
                            if (store.session(sessionId)?.status == AgentSessionStatus.CONNECTING) {
                                store.markStatus(sessionId, AgentSessionStatus.CONNECTED)
                            }
                            liveAdapter.remoteSessionId?.let {
                                store.setRemoteSessionId(sessionId, it)
                            }
                            liveRegistered = true
                            registered = true
                        }
                    }
                    if (!registered) return@launch
                    // Wait for the drain started before connect() to finish. It ends
                    // when the harness stream ends or cleanup closes the sink.
                    eventCollector?.await()
                    // The harness's event stream ended while this runner still owned the
                    // row. If the SSH session still CLAIMS to be connected, that claim is
                    // the zombie shape: over a handover a stale socket keeps accepting
                    // WRITES (even the keepalive probe answers) while nothing is ever
                    // read back - and the harness stream is the only part of the stack
                    // that reads. Treat it as a path death so the pump re-dials, instead
                    // of leaving the row attached to a transport that answers every
                    // prompt with a loopback error. See AgentStreamDeath.
                    if (AgentStreamDeath.decideReattach(
                            streamBroke = liveAdapter.transportBroke,
                            sshStillConnected = jschSession?.isConnected == true,
                            userStopped = stopping.get(),
                        )
                    ) {
                        endedByNetworkPath = true
                    }
                } catch (e: CancellationException) {
                    // Expected when the user disconnects or the service stops.
                    throw e
                } catch (e: Exception) {
                    // Let already-buffered transport/hydration events drain before
                    // writing the connection error, so transcript order stays real
                    // and pre-error alerts are not racing the failure path.
                    runCatching { sink?.close() }
                    eventCollector?.let { collector ->
                        withTimeoutOrNull(500L) { collector.join() }
                    }
                    if (!stopping.get() && ownsSession() &&
                        store.session(sessionId)?.status != AgentSessionStatus.ERROR
                    ) {
                        // A connect that failed because the app's own forward is gone
                        // is a path death, not a bad profile: hold it so the pump
                        // re-dials on the new path instead of parking the row in ERROR
                        // with a Reconnect button. The adapter reports the same event
                        // through AgentStreamDeath.BROKE_MESSAGE.
                        if (AgentStreamDeath.isLocalForwardDeath(e.message) ||
                            e.message == AgentStreamDeath.BROKE_MESSAGE ||
                            isDeadTransport(e)
                        ) {
                            endedByNetworkPath = true
                        }
                        // Keep a detailed harness/transport error that the event
                        // collector already persisted instead of replacing it with
                        // the generic exception text from this catch.
                        val detail = dialFailureReason(e, dialHost, dialPort, endpoint).resolve(resources)
                        // A start that failed before the harness spoke produces no
                        // harness events at all, so without this row the transcript
                        // stays empty and the only trace of the reason is one small
                        // line under the status chip.
                        store.appendEvent(sessionId, AgentEvent.Error(message = detail))
                        store.markStatus(sessionId, AgentSessionStatus.ERROR, detail)
                    }
                } finally {
                    withContext(NonCancellable) { cleanupOnce() }
                }
            }
        }

        /**
         * The sentence for a dial that failed, including the banner question a stalled
         * handshake has to be asked (see [BannerRecord]): a server slow to start a
         * session gets a wider window on the next round, and a port that never speaks is
         * named as a path that eats sessions rather than guessed at.
         */
        private suspend fun dialFailureReason(
            error: Exception,
            host: String?,
            port: Int,
            endpoint: String?,
        ): UiText {
            // The JDK's loopback refusal names a port nobody chose; say what it means
            // before any SSH-shaped diagnosis can claim it.
            if (AgentStreamDeath.isLocalForwardDeath(error.message) ||
                error.message == AgentStreamDeath.BROKE_MESSAGE ||
                isDeadTransport(error)
            ) {
                return UiText.Resource(R.string.agent_stream_dead)
            }
            val path = app.connectivity.snapshot()
            if (DialDiagnosis.phaseOf(error) != TimeoutPhase.HandshakeStalled) {
                return friendlySshError(error, endpoint, path)
            }
            val address = host ?: return friendlySshError(error, endpoint, path)
            // Fresh ask per attempt: the network moved since the last one, and a cached
            // answer would rewrite later failures with words that no longer fit.
            val latency = withContext(Dispatchers.IO) { bannerRecord.probe(sessionId, address, port) }
            when (DialDiagnosis.bannerVerdict(latency)) {
                DialDiagnosis.BannerVerdict.Silence ->
                    return UiText.Resource(R.string.err_timeout_no_banner)
                DialDiagnosis.BannerVerdict.PostBannerStall -> {
                    // Which network this attempt left on: see the terminal service.
                    val state = DialDiagnosis.pathStateRes(path)
                    if (state == null) {
                        return UiText.Resource(R.string.err_timeout_post_banner)
                    }
                    return UiText.Resource(
                        R.string.err_timeout_post_banner_on,
                        UiText.Resource(state),
                    )
                }
                DialDiagnosis.BannerVerdict.LateBanner -> {
                    learnedHandshakeMs[sessionId] = HandshakeWindow.learnedFrom(latency)
                    return UiText.Resource(
                        R.string.err_timeout_banner_late,
                        UiText.Literal("${(latency / 1000).coerceAtLeast(1)} s"),
                    )
                }
            }
        }

        /** Whether this runner still holds a transport that reached the harness.
         * It separates "a request failed on a live session" from "an attempt is
         * still dialing", which are answered differently.
         */
        fun hasOpenTransport(): Boolean = synchronized(handleLock) { liveHandle != null }

        /**
         * True when this runner's tunnel ended because the phone's network path moved.
         * It is the difference between a session the app should re-attach by itself and
         * one the user stopped or the harness ended.
         */
        @Volatile var endedByNetworkPath = false
            private set

        /**
         * Ask this session's tunnel one keepalive: did it survive the handover?
         *
         * A tunnel that answers is left exactly as it was - a handover does not imply a
         * broken connection, and tearing down a working harness transport would drop the
         * user's view of a running turn for nothing. A tunnel that does not answer is
         * disconnected here, which is the honest reading (Android keeps a socket on the
         * network it was created on, so it cannot follow the phone) and is what makes
         * the row stop claiming a connection that no longer exists within a second
         * instead of after the keepalive budget.
         */
        fun probeNetworkPath() {
            val session = jschSession ?: return
            runScope.launch {
                val answered = runCatching { session.sendKeepAliveMsg() }
                if (answered.isSuccess) return@launch
                Log.i(TAG, "Keepalive probe failed for $sessionId: ${answered.exceptionOrNull()?.message}")
                endedByNetworkPath = true
                runCatching { session.disconnect() }
                // The mark alone is not enough: this runner may still be sitting in
                // its event collect on a stream whose socket the disconnect did not
                // close (a stale handover socket keeps accepting writes). End the run
                // so cleanup and the held-for-network pump actually start; otherwise
                // the row stays "connected" while every prompt fails with the JDK's
                // loopback refusal.
                runJob?.cancel()
            }
        }

        /**
         * The turn this runner has already notified about. The answer it quotes is
         * kept in the store, not here: the store only holds a timeline for sessions
         * whose chat screen has been opened, so the notification has to follow the
         * event stream instead - see AgentTurnAlertPolicy.
         */
        private var alertedTurnId: String? = null

        private fun raiseTurnAlert(turn: AgentEvent.TurnFinished) {
            val alert = AgentTurnAlertPolicy.alertFor(
                turn = turn,
                answer = store.lastAnswer(sessionId),
                viewed = store.viewedSession == sessionId,
                lastTurnKey = alertedTurnId,
            ) ?: return
            alertedTurnId = turn.eventId
            // The live row, not the row captured at start: the session may have been
            // renamed while it ran, and the notification has to name it correctly.
            postTurnAlert(store.session(sessionId) ?: agent, alert)
        }

        /**
         * The requests this transport is still waiting on, and the ones it has already
         * notified about. Per runner rather than per session: a reconnect is a new runner,
         * and the still-unanswered question its snapshot re-lists is a question the user
         * genuinely still owes an answer to.
         */
        private val pendingAsks = mutableSetOf<String>()
        private val alertedAsks = mutableSetOf<String>()

        private fun raiseAskAlert(request: AgentEvent.ApprovalRequest) {
            pendingAsks += request.approval.id
            val alert = AgentAskAlertPolicy.alertFor(
                approval = request.approval,
                viewed = store.viewedSession == sessionId,
                alreadyAlerted = alertedAsks,
                // The other requests still open beside this one, so one notification can
                // say "and 2 more" rather than looking like the only question there is.
                waiting = pendingAsks.size - 1,
            ) ?: return
            alertedAsks += request.approval.id
            postAskAlert(store.session(sessionId) ?: agent, alert)
        }

        /**
         * An answered request stops being worth a notification. The answer may have come
         * from this app or from the harness on the host; either way a line still saying
         * "waiting for an answer" is a line the user learns to ignore.
         */
        private fun settleAskAlert(resolved: AgentEvent.ApprovalResolved) {
            pendingAsks -= resolved.approvalId
            if (resolved.approvalId in alertedAsks) {
                cancelAskAlert(this@AgentSessionService, sessionId)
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
            // Detach, rather than closeLive(): closeLive() invokes the
            // handle's close(), which would set stopping=true even for a
            // natural process exit and turn it into a misleading STOPPED
            // status. The conditional overload keeps a replacement runner's
            // newer handle intact.
            synchronized(handleLock) {
                liveHandle?.let { store.detachLive(sessionId, it) }
                liveHandle = null
            }
            // Close the adapter (which closes the sink) first, then give the
            // collector a bounded moment to drain already-buffered terminal events
            // before cancelling it.
            runCatching { adapter?.close() }
            adapter = null
            runCatching { sink?.close() }
            sink = null
            val collector = eventCollector
            eventCollector = null
            if (collector != null) {
                withTimeoutOrNull(500L) { collector.join() }
                collector.cancel()
            }
            runCatching { jschSession?.disconnect() }
            jschSession = null
            // Closing the adapter and disconnecting SSH take real time. A
            // replacement runner may have started (and marked CONNECTED) in that
            // window, so ownership is sampled here, after the slow work, and not
            // before it.
            if (runnerOwnership.isCurrent(sessionId, epoch)) {
                // Nothing watches this session any more, so its "waiting for an answer"
                // line cannot be updated or answered from here: it would keep claiming a
                // question is open after a reconnect moved the transport elsewhere. Only
                // the owning runner drops it - a replacement runner re-posts it from the
                // snapshot if the question really is still open.
                cancelAskAlert(this@AgentSessionService, sessionId)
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
