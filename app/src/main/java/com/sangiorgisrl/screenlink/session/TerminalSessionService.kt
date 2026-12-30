package com.sangiorgisrl.screenlink.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.util.Log
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.MainActivity
import com.sangiorgisrl.screenlink.NotificationIntents
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.ScreenLinkApp
import com.sangiorgisrl.screenlink.net.Connectivity
import com.sangiorgisrl.screenlink.net.NetworkPath
import com.sangiorgisrl.screenlink.ssh.ScreenCommands
import com.sangiorgisrl.screenlink.ssh.TransportEnd
import com.sangiorgisrl.screenlink.ssh.endedByPath
import com.sangiorgisrl.screenlink.net.DialDiagnosis
import com.sangiorgisrl.screenlink.net.TimeoutPhase
import com.sangiorgisrl.screenlink.ssh.BannerRecord
import com.sangiorgisrl.screenlink.ssh.HandshakeWindow
import com.sangiorgisrl.screenlink.ssh.TransportEnds
import com.sangiorgisrl.screenlink.ssh.SshTermSession
import com.sangiorgisrl.screenlink.ssh.friendlySshError
import com.sangiorgisrl.screenlink.i18n.AppLocale
import com.sangiorgisrl.screenlink.i18n.UiText
import com.sangiorgisrl.screenlink.i18n.resolve
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service that OWNS the interactive SSH terminal sessions (one
 * [SessionRunner] per tab).
 *
 * Why a service: the user wants terminal sessions to survive backgrounding. If the
 * connections lived in a ViewModel, destroying the Activity (or removing the app
 * from recents) would call onCleared and tear them down. Running here - foreground
 * with a `dataSync` type - means each session's SSH channel + reader/writer threads
 * keep running while the app is backgrounded, and returning to the terminal screen
 * re-attaches the same live [SshTermSession] objects.
 *
 * The service keeps running until the last tab is disconnected or its remote side
 * closes.
 *
 * It also FOLLOWS THE NETWORK. A socket stays on the network it was dialled over, so a
 * Wi-Fi-to-cellular switch, or a VPN re-establishing itself over a new radio, breaks
 * every tunnel this service holds; the phone reporting a new network is the signal, a
 * keepalive probe separates a tunnel that survived the change from one that did not, and
 * a tab whose tunnel died is re-dialled on the new path - into the same GNU Screen
 * session - rather than reported closed. A tab with no network to dial over is held, not
 * failed. See [TerminalFollow] and [com.sangiorgisrl.screenlink.net.NetworkPath].
 *
 * NOTE (Android 15+, targetSdk 35): dataSync foreground services are capped at
 * ~6h per 24h by the platform. The service handles the cap deterministically in
 * [onTimeout] (graceful stop of every session + self-stop), so a genuinely
 * long-lived backgrounded session ends cleanly instead of ANRing. Interactive
 * terminal work rarely approaches this; treating it as the platform's explicit
 * 'your tunnel is too old, reconnect' signal is the intended design.
 */
// FOREGROUND_SERVICE_TYPE_DATA_SYNC is a compile-time inlined int; ServiceCompat
// applies it only on API 29+, so it's safe at minSdk 26.
@android.annotation.SuppressLint("InlinedApi")
class TerminalSessionService : Service() {

    companion object {
        private const val TAG = "TerminalService"

        private const val CHANNEL_ID = "screenlink_terminal"
        private const val NOTIFICATION_ID = 1

        const val ACTION_CONNECT = "com.sangiorgisrl.screenlink.action.CONNECT"
        const val ACTION_DISCONNECT = "com.sangiorgisrl.screenlink.action.DISCONNECT"
        const val EXTRA_TAB_ID = "tabId"
        const val EXTRA_CONNECTION_ID = "connectionId"
        const val EXTRA_MODE = "mode"
        const val EXTRA_SESSION_NAME = "sessionName"

        fun startConnect(
            context: Context,
            tabId: String,
            connectionId: Long,
            mode: String,
            sessionName: String?,
        ) {
            val intent = Intent(context, TerminalSessionService::class.java).apply {
                action = ACTION_CONNECT
                putExtra(EXTRA_TAB_ID, tabId)
                putExtra(EXTRA_CONNECTION_ID, connectionId)
                putExtra(EXTRA_MODE, mode)
                putExtra(EXTRA_SESSION_NAME, sessionName)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun disconnect(context: Context, tabId: String) {
            context.startService(
                Intent(context, TerminalSessionService::class.java).apply {
                    action = ACTION_DISCONNECT
                    putExtra(EXTRA_TAB_ID, tabId)
                }
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val runners = ConcurrentHashMap<String, SessionRunner>()

    /**
     * What each open tab asked for, kept so a tab can be dialled again without the
     * Intent that opened it: a network handover gives no Intent, and the whole point of
     * a GNU Screen session is that it survives the tunnel that carried it.
     */
    private data class Launch(
        val tabId: String,
        val connectionId: Long,
        val mode: String,
        val sessionName: String?,
    )

    private val launches = ConcurrentHashMap<String, Launch>()

    /** Planned re-dials, one per tab, so a burst of connectivity events cannot start two. */
    private val followJobs = ConcurrentHashMap<String, Job>()

    /** Re-dials each tab has already re-made on its own since it last worked. */
    private val attempts = ConcurrentHashMap<String, Int>()

    /** The last reading of the phone's network path, to notice when it moves. */
    @Volatile private var connectivity = Connectivity.offline

    /**
     * Tabs whose transport ended because of the NETWORK (a link that died, a link that
     * stopped taking output, a dial that failed) rather than because somebody answered -
     * the user closing the tab, the remote command finishing, a refused host key or
     * credential.
     *
     * It is the difference between a failure another dial can fix and one it cannot, and
     * it is what makes the NEXT path change worth dialling for: once the automatic budget
     * runs out the tab shows its error and stops, but a phone that later finds a working
     * route - the VPN finally coming up over 5G, say - is new information rather than
     * another attempt at the old one, so the tab gets a fresh budget.
     */
    private val networkFailedTabs = ConcurrentHashMap.newKeySet<String>()

    /**
     * How long each tab's next SSH handshake may take.
     *
     * A server that was MEASURED being slow to send its banner gets a window that fits it,
     * remembered for the tab: making the user sit through the same 15 s stall and a re-dial
     * every time they open the tab would be the app failing a test it already passed.
     */
    private val learnedHandshakeMs = ConcurrentHashMap<String, Int>()

    /** Each tab's measured banner answer (and the window it implies): see [BannerRecord]. */
    private val bannerRecord = BannerRecord()

    /**
     * A Service gets its own ContextImpl, so it does NOT inherit the language the
     * Application wrapped: without this the notification would stay in the system
     * language on Android 8.1-12.
     */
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
     * Android binds a socket to the network that was default when the socket was
     * created, and that binding never moves: a tunnel opened over Wi-Fi is not carried
     * onto cellular when the Wi-Fi goes, and a tunnel opened seconds before a VPN
     * re-established its route keeps leaving over the physical network where the
     * server's address does not answer. So the tunnels this service owns DO break on a
     * handover, and the app has to notice rather than wait for the keepalive budget.
     *
     * On a move, every live transport gets one keepalive probe: a tunnel that survived
     * the change (two access points on the same network, say) answers it and is left
     * exactly as it was, and one that did not is ended as a dead link, which puts it on
     * the re-dial path immediately instead of after 15 s x 5 windows.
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
                // A move is a question: ask the tunnels whether they survived it.
                if (NetworkPath.moved(before, next)) {
                    runners.values.forEach { it.probeNetworkPath() }
                }
                // And a new path is a fresh chance for the tabs that are waiting for one,
                // whether they are waiting patiently or already gave up.
                dialHeldTabs()
                redialTabsOwedANewPath()
            }
        }
    }

    /**
     * A tab that ran out of automatic re-dials because of the network is owed one more
     * dial when the path changes.
     *
     * Its budget was spent on the path it had; a different path is different evidence.
     * Without this, a phone that takes longer to re-establish a VPN than the backoff
     * window leaves the tab reading "timed out" for the rest of the session even after
     * the route came back - which is the complaint this whole feature exists for.
     */
    private suspend fun redialTabsOwedANewPath() {
        for (tabId in networkFailedTabs.toList()) {
            val launch = launches[tabId] ?: continue
            if (runners.containsKey(tabId) || followJobs.containsKey(tabId)) continue
            val state = LiveTerminalStore.tabOf(tabId)?.state
            if (state !is LiveTerminalStore.SessionState.Error) continue
            networkFailedTabs.remove(tabId)
            attempts.remove(tabId)
            LiveTerminalStore.updateTab(
                tabId,
                LiveTerminalStore.SessionState.Reconnecting(attempt = 1),
            )
            // A new path is a fresh attempt, so the handshake window restarts at this tab's
            // own measured floor rather than at the exhausted backoff value.
            startRunner(
                launch,
                openingLine = R.string.terminal_reconnecting,
                handshakeMs = handshakeFor(tabId, 1),
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                val tabId = intent.getStringExtra(EXTRA_TAB_ID)
                if (tabId != null) {
                    forgetTab(tabId)
                    runners.remove(tabId)?.shutdown()
                } else {
                    launches.clear()
                    attempts.clear()
                    networkFailedTabs.clear()
                    followJobs.values.forEach { it.cancel() }
                    followJobs.clear()
                    runners.values.forEach { it.shutdown() }
                    runners.clear()
                }
                maybeStop()
                return START_NOT_STICKY
            }

            ACTION_CONNECT -> {
                val tabId = intent.getStringExtra(EXTRA_TAB_ID) ?: return START_NOT_STICKY
                // Re-entry for an already-running tab is a no-op (e.g. returning to the
                // terminal screen after backgrounding - do NOT reconnect).
                //
                // A runner that is already closing is not "already running": its SSH
                // disconnect happens on the IO scope, so for a moment the tab looks
                // taken while nothing is connected. Refusing there left the tab stuck
                // at "Opening…" with no connect ever issued - which is what a user
                // hits after editing a connection, when Retry lands in that window.
                val existing = runners[tabId]
                if (!startsNewRunner(
                        hasRunnerForTab = existing != null,
                        runnerIsClosing = existing?.isClosing == true,
                    )
                ) {
                    return START_NOT_STICKY
                }
                val connectionId = intent.getLongExtra(EXTRA_CONNECTION_ID, 0L)
                val mode = intent.getStringExtra(EXTRA_MODE) ?: "shell"
                val sessionName = intent.getStringExtra(EXTRA_SESSION_NAME)
                // A dial the user asked for: it replaces any re-dial this tab had
                // planned and starts the automatic budget again. The launch is remembered
                // because a later network handover has no Intent to replay.
                followJobs.remove(tabId)?.cancel()
                attempts.remove(tabId)
                // A dial the user asked for is its own new attempt: the tab is no longer
                // owed one by the path rule.
                networkFailedTabs.remove(tabId)
                scope.launch {
                    startRunner(
                        Launch(
                            tabId = tabId,
                            connectionId = connectionId,
                            mode = mode,
                            sessionName = sessionName,
                        ),
                        openingLine = R.string.terminal_opening,
                    // A dial the user is watching: the quick window, unless this server was
                    // already measured being slow to send its banner.
                        handshakeMs = maxOf(
                            learnedHandshakeMs[tabId] ?: 0,
                            HandshakeWindow.BASE_MS,
                        ),
                        // A dial the user asked for does not wait on the tunnel: they
                        // are watching, and an immediate honest answer beats a pause.
                        waitForTunnel = false,
                    )
                }
            }
        }
        // Never restart automatically: a killed process means the sessions were really
        // lost; silently restarting tunnels with stale state would be worse.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        networkFailedTabs.clear()
        // The monitor belongs to the process, not to this service: the Overview screen
        // and any later service still need to know what path the phone has.
        followJobs.values.forEach { it.cancel() }
        followJobs.clear()
        launches.clear()
        attempts.clear()
        runners.values.forEach { it.shutdown() }
        runners.clear()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Forget everything remembered about a tab: one the user closed must not come back
     * on a later network event.
     */
    private fun forgetTab(tabId: String) {
        launches.remove(tabId)
        attempts.remove(tabId)
        networkFailedTabs.remove(tabId)
        learnedHandshakeMs.remove(tabId)
        bannerRecord.clear(tabId)
        followJobs.remove(tabId)?.cancel()
    }

    /**
     * A tab is still open even with no runner in hand while a re-dial is planned, or
     * while the phone has no network to dial over. Stopping the service there would
     * also drop the connectivity reader that re-dials the tab, so a handover that
     * briefly leaves the phone with no route would end with a permanently dead tab.
     */
    private fun maybeStop() {
        if (runners.isEmpty() && followJobs.isEmpty() && !anyTabHeldForNetwork()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /**
     * A tab this service still intends to dial: held with no path to dial over, or failed
     * on the path it had and owed another dial when one changes. Either way its launch
     * record is what makes the intent real, so a tab the user closed does not count.
     */
    private fun anyTabHeldForNetwork(): Boolean =
        LiveTerminalStore.tabs.value.any {
            launches.containsKey(it.id) &&
                (
                    it.state is LiveTerminalStore.SessionState.AwaitingNetwork ||
                        networkFailedTabs.contains(it.id)
                    )
        }

    /**
     * Open the SSH connection for [launch] and take its tab's slot.
     *
     * [handshakeMs] is how long THIS dial's handshake may take: the first one keeps the
     * snappy default, and the automatic ones that follow grow (or inherit the window a
     * measured-slow banner was seen needing). [waitForTunnel] holds an AUTOMATIC re-dial
     * until a VPN this phone has is actually carrying the app - see
     * [awaitVpnCarriesThisApp].
     */
    private suspend fun startRunner(
        launch: Launch,
        openingLine: Int,
        handshakeMs: Int,
        waitForTunnel: Boolean = true,
    ) {
        if (waitForTunnel) awaitVpnCarriesThisApp()
        if (runners.containsKey(launch.tabId)) return
        if (runners.isEmpty()) {
            startForegroundWith(getString(R.string.app_name), getString(openingLine))
        }
        val runner = SessionRunner(
            tabId = launch.tabId,
            connectionId = launch.connectionId,
            mode = launch.mode,
            sessionName = launch.sessionName,
            handshakeMs = handshakeMs,
            // Only a runner may drop ITSELF. The replacement started by a reconnect has
            // already taken the slot by the time the old one finishes disconnecting, and
            // removing that would kill a live tab.
            onStopped = { finished -> onTabStopped(finished) },
        )
        launches[launch.tabId] = launch
        runners[launch.tabId] = runner
        refreshNotification()
        scope.launch { runner.run() }
    }

    /** A runner ended: drop it if it is still the tab's own, then act on its decision. */
    private fun onTabStopped(runner: SessionRunner) {
        val tabId = runner.tabId
        runners.remove(tabId, runner)
        followTab(tabId, runner.followDecision, runner.followEnd?.endedByPath == true)
        // The count the notification reports changed, and a tab that is being held for
        // the network has to be described by something other than a session count.
        refreshNotification()
        maybeStop()
    }

    /**
     * How long the handshake of re-dial [attempt] may take for this tab: the growing
     * window, or the wider one this server's banner was measured needing. Only a banner
     * measured LATE widens it; a fast banner says the server answers instantly, and the
     * next dial must not sit 90 s in front of a path that eats sessions.
     */
    private fun handshakeFor(tabId: String, attempt: Int): Int =
        maxOf(learnedHandshakeMs[tabId] ?: 0, HandshakeWindow.forAttempt(attempt))

    /**
     * Hold an automatic re-dial until a VPN this phone has is actually carrying THIS app.
     *
     * Over a Wi-Fi/5G handover the radio changes first and the tunnel re-establishes over
     * it a moment later. A dial started inside that window leaves over the PLAIN network -
     * the SYN may even be answered by something on the way, and then the SSH handshake
     * dies quietly - which burns a re-dial on a route the user never meant and produces a
     * message about a server that is fine. So when a tunnel exists, is not yet carrying
     * this app, and the phone actually told us its capabilities, wait out the
     * re-establishment and dial over the tunnel. A connection whose address is public
     * still gets dialled through the plain network: that case is "no tunnel exists at
     * all", not "a tunnel exists and this app is not in it".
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
        // The tunnel came up but still excludes this app: dial anyway (a split-tunnel
        // choice the user made on purpose is not a bug to wait out) and let the failure
        // wording name that case.
    }

    /**
     * Carry out what a finished runner decided about its own end. The reason is already
     * on screen; this only decides whether another dial happens.
     *
     * [endedByNetwork] is what says whether the next path change is worth a dial for:
     * a link that died or a dial that could not get through is a path problem, a refused
     * key or a finished command is not.
     */
    private fun followTab(tabId: String, decision: FollowDecision, endedByNetwork: Boolean) {
        when (decision) {
            is FollowDecision.Dial -> {
                if (endedByNetwork) networkFailedTabs.add(tabId)
                followJobs[tabId]?.cancel()
                // The attempt is recorded BEFORE the dial runs, so a dial that fails is
                // already counted and the next one waits longer.
                attempts[tabId] = decision.attempt
                followJobs[tabId] = scope.launch {
                    delay(decision.delayMs)
                    followJobs.remove(tabId)
                    // The tab may have been closed, or dialled by the user, while we waited.
                    val launch = launches[tabId] ?: return@launch
                    if (runners.containsKey(tabId)) return@launch
                    startRunner(
                        launch,
                        openingLine = R.string.terminal_reconnecting,
                        handshakeMs = handshakeFor(tabId, decision.attempt),
                    )
                }
            }

            // Nothing to schedule: dialHeldTabs() dials it the moment a path exists.
            FollowDecision.AwaitNetwork -> Unit

            // Out of automatic attempts. A tab that got there because of the NETWORK is
            // still owed a dial when the path changes; one that got refused, or whose
            // command simply finished, is not.
            else -> {
                followJobs.remove(tabId)?.cancel()
                attempts.remove(tabId)
                if (endedByNetwork && decision is FollowDecision.GaveUp) {
                    networkFailedTabs.add(tabId)
                } else {
                    networkFailedTabs.remove(tabId)
                }
            }
        }
    }

    /**
     * Dial every tab this service is holding because the phone has a path again.
     *
     * A held tab did not fail a dial, so it does not inherit a failed dial's backoff:
     * the wait it was waiting out was the network, and that wait is over.
     */
    private suspend fun dialHeldTabs() {
        for (tab in LiveTerminalStore.tabs.value) {
            val state = tab.state
            if (state !is LiveTerminalStore.SessionState.AwaitingNetwork &&
                state !is LiveTerminalStore.SessionState.Reconnecting
            ) {
                continue
            }
            val launch = launches[tab.id] ?: continue
            if (runners.containsKey(tab.id)) continue
            followJobs.remove(tab.id)?.cancel()
            startRunner(
                launch,
                openingLine = R.string.terminal_reconnecting,
                handshakeMs = handshakeFor(tab.id, (attempts[tab.id] ?: 0) + 1),
            )
        }
    }

    /**
     * Android 15+ (targetSdk 35): invoked when the platform enforces the dataSync
     * foreground-service timeout (~6h per 24h). The sockets/reader threads otherwise
     * keep running with no way out, and failing to stop cleanly after onTimeout ends
     * in an ANR. So: disconnect every live runner and stop the service. Sessions are
     * reconnectable from Home; this is the platform saying the tunnel is too old.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        super.onTimeout(startId, fgsType)
        // The platform's cap ends the tunnel AND the plan to re-dial it: re-dialling
        // here would put the service straight back into the state it was just stopped for.
        followJobs.values.forEach { it.cancel() }
        followJobs.clear()
        launches.clear()
        attempts.clear()
        runners.values.forEach { it.shutdown() }
        runners.clear()
        maybeStop()
    }


    private fun refreshNotification() {
        val count = runners.size
        startForegroundIfNeeded()
        // A tab that is between tunnels (a re-dial is planned, or the phone has no
        // network yet) is not a running session, and "0 sessions running" while the app
        // is holding a tab to bring back would be a notification nobody can act on.
        val heldForNetwork = count == 0 &&
            (followJobs.isNotEmpty() || anyTabHeldForNetwork())
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(
                title = if (heldForNetwork) {
                    getString(R.string.app_name)
                } else {
                    resources.getQuantityString(R.plurals.notif_running, count, count)
                },
                line = if (heldForNetwork) {
                    getString(R.string.notif_reconnecting)
                } else {
                    getString(R.string.notif_tap_to_open)
                },
            ),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun startForegroundIfNeeded() {
        // No-op guard: startForeground() may be called repeatedly to update the text.
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(
                getString(R.string.app_name),
                getString(R.string.notif_connecting),
            ),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun startForegroundWith(title: String, line: String) {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(title, line),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun buildNotification(title: String, line: String): Notification {
        // Tapping the notification opens the app straight into the tabbed terminal
        // screen, so the live sessions are always reachable from it.
        val contentIntent = PendingIntent.getActivity(
            // The code is NOT interchangeable with the copy service's content intent:
            // both Intents point at MainActivity and differ only by their extra, which
            // `filterEquals` ignores. See NotificationIntents.
            this, NotificationIntents.OPEN_TERMINAL,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(MainActivity.EXTRA_OPEN_TERMINAL, true)
            },
            PendingIntent.FLAG_IMMUTABLE,
        )
        // A quick way to close every session from the notification.
        val disconnectAll = PendingIntent.getService(
            this, NotificationIntents.TERMINAL_DISCONNECT_ALL,
            Intent(this, TerminalSessionService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(line)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, getString(R.string.notif_disconnect), disconnectAll)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        // The channel label is created once, in whatever language the app was in at
        // the time: Android owns channel names afterwards (there is no public API to
        // rename one, and deleting + recreating it would throw away the user's own
        // channel settings). The notification's title/text - the part people actually
        // read - is re-resolved in the current language on every update.
        manager.createNotificationChannel(channel)
    }

    /**
     * Owns ONE SSH connection + [SshTermSession] for one tab. Runs inside this
     * service (not the Activity) so it survives backgrounding / Activity destruction.
     */
    private inner class SessionRunner(
        /** Read by the service when this runner ends, to find the tab it belonged to. */
        val tabId: String,
        private val connectionId: Long,
        private val mode: String,
        private val sessionName: String?,
        /** How long this attempt's SSH handshake may take: see [HandshakeWindow]. */
        private val handshakeMs: Int,
        /** Called with this runner when it is done, so only it can drop itself. */
        private val onStopped: (SessionRunner) -> Unit,
    ) {
        private val app get() = application as ScreenLinkApp
        private val repository get() = app.repository
        private val ssh get() = app.sshClient
        private val runScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        @Volatile private var jschSession: Session? = null
        @Volatile private var termSession: SshTermSession? = null

        /** Set the moment the user asks to disconnect this tab. */
        private val closed = AtomicBoolean(false)

        /**
         * What happens to this tab now that its transport is gone, decided once by
         * [finishTransport] and read by the service when the runner is off the map.
         *
         * It is stored rather than recomputed because the two audiences need the same
         * answer at different moments - the store needs it immediately (the user is
         * looking at the tab), the service needs it after the SSH disconnect finished.
         * Left to decide separately, one path reports a tab closed while the other
         * re-dials it.
         */
        @Volatile var followDecision: FollowDecision = FollowDecision.LeaveClosed
            private set

        /**
         * The [TransportEnd] that decision was made from. The service reads it to know
         * whether this tab is owed another dial when the phone finds a new network path
         * (a path problem) or not (a decision somebody made).
         */
        @Volatile var followEnd: TransportEnd? = null
            private set

        /**
         * True once this tab's session is on its way out. Its SSH disconnect runs on
         * the IO scope, so the runner stays in [runners] for a moment after the tab
         * has already been shown as closed: a reconnect tapped in that window must
         * replace it, not be read as "a session for this tab already exists".
         */
        val isClosing: Boolean get() = closed.get()

        /** The connecting/running coroutine; cancelled on shutdown so an in-flight
         *  connect can't outlive a tab that was closed mid-handshake (ghost session). */
        private var runJob: Job? = null

        fun run() {
            runJob = runScope.launch {
                var openedSession: Session? = null
                var openedTerminal: SshTermSession? = null
                // Captured before connecting so a timeout can name the address the
                // app actually dialed (the profile may have just been edited).
                var endpoint: String? = null
                // The address actually dialed, kept for the banner probe: a handshake that
                // went quiet has to be asked whether the host ever speaks at all.
                var dialHost: String? = null
                var dialPort = 0
                try {
                    val connection = repository.getSshConnection(connectionId)
                    if (connection == null) {
                        // The saved connection is gone, so there is nothing to dial
                        // again: this tab is finished, not waiting for a retry.
                        LiveTerminalStore.updateTab(
                            tabId,
                            LiveTerminalStore.SessionState.Error(
                                UiText.Resource(R.string.err_connection_missing)
                            ),
                        )
                        shutdown()
                        return@launch
                    }
                    endpoint = "${connection.host}:${connection.port}"
                    dialHost = connection.host
                    dialPort = connection.port
                    coroutineContext.ensureActive()
                    LiveTerminalStore.renameTab(
                        tabId,
                        terminalTabLabel(connection.displayName.ifBlank { connection.host }, mode, sessionName),
                    )
                    LiveTerminalStore.updateTab(tabId, LiveTerminalStore.SessionState.Connecting)
                    val keys = repository.getSshKeysForConnection(connectionId)

                    // The ONE way to open a session. SshConnector owns the whole
                    // host-key policy: a changed key is refused during the handshake
                    // (before any credential leaves the device), first contact is
                    // confirmed with the user before credentials are offered, a pin
                    // saved by an older build is upgraded rather than mistaken for a
                    // man-in-the-middle, and the key the user confirmed is the key this
                    // connection is checked against. Duplicating that here is how the
                    // terminal used to drift out of sync with the rest of the app.
                    val session = app.sshConnector.connect(connection, keys, handshakeMs)
                    openedSession = session
                    jschSession = session
                    // A dial that got a session is a dial that worked: the automatic
                    // budget starts again, so a tunnel that survives an hour and then
                    // loses the network gets its full set of re-dials, not what was left
                    // over from an earlier outage.
                    attempts.remove(tabId)
                    networkFailedTabs.remove(tabId)
                    // The server answered at the window we used, so the measured one stays;
                    // but the banner question has been answered for this outage.
                    bannerRecord.clear(tabId)
                    coroutineContext.ensureActive()

                    // A sensible door size; the attached TerminalView re-sizes it shortly after.
                    val channel = ssh.openShell(session, 80, 24)
                    coroutineContext.ensureActive()

                    val initialCommand = LiveTerminalStore.tabOf(tabId)?.request?.initialCommand
                    val terminal = SshTermSession(
                        channel = channel,
                        initialCommand = initialCommand,
                        // Posted on the main thread when the transport closes, with the
                        // reason: a remote command finishing is a closed tab, a wire that
                        // died is a tab to re-dial.
                        onFinished = { end -> finishTransport(end, reason = null) },
                    )
                    openedTerminal = terminal
                    termSession = terminal
                    coroutineContext.ensureActive()

                    LiveTerminalStore.updateTab(tabId, LiveTerminalStore.SessionState.Active(terminal))
                    releaseScreenMouseTracking(session)
                } catch (e: CancellationException) {
                    // Tab was closed while we were still opening it (shutdown() cancelled
                    // runJob). Tear down whatever already opened, then rethrow so the
                    // coroutine ends cancelled. shutdown() is responsible for onStopped().
                    runCatching { openedTerminal?.finishIfRunning() }
                    runCatching { openedSession?.disconnect() }
                    jschSession = null
                    termSession = null
                    throw e
                } catch (e: Exception) {
                    runCatching { openedTerminal?.finishIfRunning() }
                    runCatching { openedSession?.disconnect() }
                    jschSession = null
                    termSession = null
                    // A dial can fail for two very different reasons: the network did not
                    // answer (a handover, a VPN still coming back up, a dead server) and
                    // another dial is the right answer, or something REFUSED us (a host key
                    // our policy rejects, credentials the server turns down, a secret the
                    // Keystore will not open) and only the user can answer that.
                    finishTransport(
                        end = if (TransportEnds.needsAHuman(e)) TransportEnd.Refused else TransportEnd.Failed,
                        reason = dialFailureReason(e, dialHost, dialPort, endpoint),
                    )
                }
            }
        }

        /**
         * The sentence for a dial that failed, and the one piece of self-knowledge the app
         * can gain from a failure: whether this host is slow to START a session.
         *
         * A dial that reaches the port and then goes quiet has two causes that look identical
         * inside the handshake, and the SSH banner separates them without sending a single
         * credential: a host that answers after 20 s is a server doing something slow before
         * it speaks (a reverse DNS lookup for a source address it has never seen is the
         * classic one over a VPN arriving from mobile data), and a host that never speaks is
         * a path that accepts connections and eats the session. The first is worth waiting
         * out - and the measured wait sizes the next handshake window - the second is not
         * worth another dial at all.
         */
        private fun dialFailureReason(
            error: Exception,
            host: String?,
            port: Int,
            endpoint: String?,
        ): UiText {
            // The live reading, not the last published one: a data restriction the user
            // changed in Settings fires no network event, and a message built on a stale one
            // would blame the wrong thing.
            val pathAtDial = app.connectivity.snapshot()
            val base = friendlySshError(error, endpoint, pathAtDial)
            if (DialDiagnosis.phaseOf(error) != TimeoutPhase.HandshakeStalled) return base
            val address = host ?: return base

            // Ask THIS attempt - the network moved since the last one, and a cached
            // answer rewrites later failures with words that no longer fit. This is the
            // measurement that separates "server slow to start" from "path eats the
            // session" from "server instant, the handshake after it stalls".
            val latency = bannerRecord.probe(tabId, address, port)
            Log.d(TAG, "banner probe $address:$port -> ${if (latency < 0) "silent" else "${latency}ms"}")
            return when (DialDiagnosis.bannerVerdict(latency)) {
                DialDiagnosis.BannerVerdict.Silence ->
                    UiText.Resource(R.string.err_timeout_no_banner)
                DialDiagnosis.BannerVerdict.PostBannerStall -> {
                    // Answered instantly, handshake still died: do NOT widen the window.
                    // Say which network THIS attempt left on - the reading taken before
                    // the dial, not after the probe. That fact separates "the tunnel was
                    // still rebuilding and we raced it" from "the tunnel carries us and
                    // still eats the big packets", and the user cannot tell them apart
                    // from any other part of the message.
                    val state = DialDiagnosis.pathStateRes(pathAtDial)
                    if (state == null) {
                        UiText.Resource(R.string.err_timeout_post_banner)
                    } else {
                        UiText.Resource(
                            R.string.err_timeout_post_banner_on,
                            UiText.Resource(state),
                        )
                    }
                }
                DialDiagnosis.BannerVerdict.LateBanner -> {
                    // Slow, but it answers: the next dial waits past that latency
                    // instead of assuming the link died at 15 s.
                    learnedHandshakeMs[tabId] = HandshakeWindow.learnedFrom(latency)
                    UiText.Resource(
                        R.string.err_timeout_banner_late,
                        UiText.Literal("${(latency / 1000).coerceAtLeast(1)} s"),
                    )
                }
            }
        }

        /**
         * End this tab's transport: publish what the tab becomes now, and start the
         * teardown that hands the decision to the service.
         *
         * [reason] is the sentence for a state that stops and says why (a refusal, an
         * exhausted budget). It is null when the transport simply closed: there the
         * decision alone says whether the tab is closed or coming back.
         */
        /** First-winner-wins: a posted ClosedByApp must not overwrite a real failure. */
        private val transportFinished = AtomicBoolean(false)

        private fun finishTransport(end: TransportEnd, reason: UiText?) {
            if (!transportFinished.compareAndSet(false, true)) return
            val decision = TerminalFollow.decide(
                end = end,
                attempts = attempts[tabId] ?: 0,
                network = connectivity,
            )
            followDecision = decision
            followEnd = end
            when (decision) {
                is FollowDecision.Dial -> LiveTerminalStore.updateTab(
                    tabId,
                    LiveTerminalStore.SessionState.Reconnecting(decision.attempt),
                )

                FollowDecision.AwaitNetwork -> LiveTerminalStore.updateTab(
                    tabId,
                    LiveTerminalStore.SessionState.AwaitingNetwork,
                )

                FollowDecision.GaveUp -> LiveTerminalStore.updateTab(
                    tabId,
                    LiveTerminalStore.SessionState.Error(reason ?: UiText.Resource(R.string.err_connection_dropped)),
                )

                FollowDecision.NeedsHuman -> reason?.let {
                    LiveTerminalStore.updateTab(tabId, LiveTerminalStore.SessionState.Error(it))
                }

                FollowDecision.LeaveClosed -> when {
                    reason != null ->
                        LiveTerminalStore.updateTab(tabId, LiveTerminalStore.SessionState.Error(reason))
                    // A session the user was in, now gone with nothing planned to bring it
                    // back: the remote command ended (exit, logout, a Screen window that
                    // closed) or the tab was closed on purpose. A tab already showing a
                    // reason (an Error, a Finished) keeps that reason: it is more specific
                    // than "connection closed".
                    else -> {
                        val before = LiveTerminalStore.tabOf(tabId)?.state
                        if (before is LiveTerminalStore.SessionState.Active ||
                            before is LiveTerminalStore.SessionState.Connecting ||
                            before is LiveTerminalStore.SessionState.Reconnecting
                        ) {
                            LiveTerminalStore.updateTab(
                                tabId,
                                LiveTerminalStore.SessionState.Finished(
                                    UiText.Resource(R.string.session_closed),
                                ),
                            )
                        }
                    }
                }
            }
            // The terminal has already marked itself finished and started its own
            // cleanup. shutdown() is idempotent and makes sure the runner cannot be
            // removed while the SSH session/channel is still alive.
            shutdown()
        }

        /**
         * Ask this tab's tunnel one keepalive: did it survive the phone's handover?
         *
         * A tunnel is bound to the network it was dialled over, so a handover is a
         * coin toss - but two access points on the same network, or a cellular handoff
         * that kept the interface, leave a working tunnel that must NOT be torn down
         * just because the phone reported a new network. One ping answers the question
         * honestly: it costs a packet, and a tunnel that answers is left exactly as it
         * was.
         *
         * The probe is a real round-trip: a short exec channel running `true`
         * must come back with exit status 0. `Session.sendKeepAliveMsg()` only
         * writes a packet and never waits for the reply, so it would call a
         * black-holed socket "answered". A probe that times out or fails to
         * open is a dead link, same as before.
         */
        fun probeNetworkPath() {
            val session = jschSession ?: return
            runScope.launch {
                val answered = runCatching { execProbe(session) }.getOrDefault(false)
                if (answered) return@launch
                // Nothing answers on the network this socket was dialled over. Report it
                // as a dead link rather than an app-initiated close, so the tab is
                // re-dialled on the new path instead of being called closed.
                val terminal = termSession
                if (terminal != null) {
                    terminal.dropAsDeadLink()
                } else {
                    // Still handshaking on a socket that belongs to the old path: the
                    // handshake is pointless, and ending it here decides the re-dial too.
                    finishTransport(TransportEnd.LinkDied, reason = null)
                }
            }
        }

        /** Round-trip probe: open an exec channel, run `true`, require exit 0. */
        private fun execProbe(session: Session): Boolean {
            val channel = session.openChannel("exec") as com.jcraft.jsch.ChannelExec
            return try {
                channel.setCommand("true")
                channel.connect(3_000)
                val deadline = System.currentTimeMillis() + 5_000L
                while (!channel.isClosed && System.currentTimeMillis() < deadline) {
                    Thread.sleep(25L)
                }
                channel.isClosed && channel.exitStatus == 0
            } finally {
                runCatching { channel.disconnect() }
            }
        }

        fun shutdown() {
            if (!closed.compareAndSet(false, true)) return
            // Abort an in-flight connect (or any run-scope work) immediately.
            runJob?.cancel()
            // Disconnect whatever the run coroutine had already opened, off the main thread.
            runScope.launch {
                runCatching {
                    termSession?.finishIfRunning()
                    jschSession?.disconnect()
                }
                termSession = null
                jschSession = null
                // The run() CancellationException path deliberately skips the finish
                // call, so the final stop decision belongs here (idempotent).
                onStopped(this@SessionRunner)
            }
        }

        /** Tab label: plain shells show the connection; GNU Screen sessions show the
         *  screen session name (e.g. "work" for socket "1234.work"). */
        private fun terminalTabLabel(
            connectionLabel: String,
            mode: String,
            sessionName: String?,
        ): UiText {
            if (mode == "shell") return UiText.Literal(connectionLabel)
            val friendly = sessionName?.takeIf { it.isNotBlank() }?.let { ScreenCommands.friendlyScreenName(it) }
            return if (friendly.isNullOrBlank()) {
                UiText.Literal(connectionLabel)
            } else {
                UiText.Literal(friendly)
            }
        }

        /**
         * Make sure GNU Screen is not the one holding the mouse (see the work log and
         * [ScreenCommands.disableMouseTrackingCommand]).
         *
         * This used to send `mousetrack on`, which is what broke finger/trackpad scrolling
         * in every Screen session: screen then switched the outer terminal into mouse
         * reporting by itself, so the scroll router saw "the app wants pointer events"
         * even in a plain bash prompt. `off` is the safe direction - it never takes the
         * mouse away from an app that asked for it (measured), and it leaves the app's
         * own copy-mode scrolling in charge for everything else.
         *
         * Best-effort and silent: it runs on the SSH exec channel, not in the user's
         * shell, so a server without that screen option just prints nothing.
         */
        private fun releaseScreenMouseTracking(session: Session) {
            if (mode != "attach" && mode != "create") return
            val raw = sessionName ?: return
            val name = ScreenCommands.normalizeName(raw)
            if (name.isEmpty()) return
            runScope.launch {
                delay(2500)
                if (closed.get()) return@launch
                runCatching {
                    ssh.exec(session, ScreenCommands.disableMouseTrackingCommand(name), 10_000)
                }
            }
        }
    }
}

/**
 * Whether `ACTION_CONNECT` has to start a runner for a tab.
 *
 * Three states matter and only one of them is a no-op:
 *  - no runner for the tab: start one, this is a fresh connect;
 *  - a runner that is still live: no-op, so returning to the screen or a duplicate
 *    intent cannot reconnect a working tab;
 *  - a runner that is already closing: start a NEW one. Its SSH disconnect runs on
 *    the IO scope, so the map still names it while nothing is connected any more,
 *    and refusing there leaves the tab at "Opening…" with no connect ever issued -
 *    exactly what a Retry after editing a connection used to hit.
 *
 * Lives at top level so the three cases are JVM-testable; the service itself needs
 * an Android framework to exercise.
 */
internal fun startsNewRunner(hasRunnerForTab: Boolean, runnerIsClosing: Boolean): Boolean =
    !hasRunnerForTab || runnerIsClosing
