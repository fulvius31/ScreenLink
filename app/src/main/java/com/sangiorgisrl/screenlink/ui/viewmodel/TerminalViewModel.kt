package com.sangiorgisrl.screenlink.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sangiorgisrl.screenlink.ScreenLinkApp
import com.sangiorgisrl.screenlink.data.ConnectionEntity
import com.sangiorgisrl.screenlink.session.LiveTerminalStore
import com.sangiorgisrl.screenlink.session.LiveTerminalStore.isLive
import com.sangiorgisrl.screenlink.session.LiveTerminalStore.needsServiceClose
import com.sangiorgisrl.screenlink.session.RecentSessions
import com.sangiorgisrl.screenlink.session.TerminalLaunchRules
import com.sangiorgisrl.screenlink.session.TerminalLaunchRules.Half
import com.sangiorgisrl.screenlink.session.TerminalLaunchRules.OpenArgs
import com.sangiorgisrl.screenlink.session.TerminalLauncher
import com.sangiorgisrl.screenlink.session.TerminalSessionService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

/**
 * Facade for the tabbed terminal screen.
 *
 * All SSH sessions are owned by the foreground [TerminalSessionService] and exposed
 * through the app-scoped [LiveTerminalStore], so they survive backgrounding and
 * Activity destruction. This ViewModel reads the store (tabs + active tab), switches
 * tabs, and lets the UI close tabs / disconnect everything.
 *
 * It also holds the LAUNCHER - "start another session" - because that is now part of
 * this screen rather than something the connection Overview does on the user's way in.
 * The tab strip's `+` and an empty screen both come from here, and the rules they follow
 * are [TerminalLaunchRules]. The SSH probe that lists GNU Screen sessions is
 * deliberately NOT here: it belongs to a per-server view model that dies with the
 * screen, so the tab cannot leave a tunnel open behind itself.
 *
 * There is deliberately NO onCleared()/disconnect: destroying the Activity must not
 * kill the sessions. Explicit disconnect happens only from user actions.
 */
class TerminalViewModel(
    application: Application,
    initialConnectionId: Long = -1L,
) : AndroidViewModel(application) {

    private val app = application as ScreenLinkApp

    val tabs: StateFlow<List<LiveTerminalStore.Tab>> = LiveTerminalStore.tabs
    val activeId: StateFlow<String?> = LiveTerminalStore.activeId

    /** Everything the launcher can be pointed at. While-subscribed, like the other
     *  screens: the panel is the only reader, and it is not always on screen. */
    val connections: StateFlow<List<ConnectionEntity>> =
        app.repository.connections.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            emptyList(),
        )

    /** The sessions this device has opened recently, newest first. */
    val recents: StateFlow<List<RecentSessions.RecentSession>> = RecentSessions.items

    /**
     * What the launcher is showing: which server, and which half of it.
     *
     * The server arrives from the route when a connection asked for its terminal
     * (`Routes.terminal(id)`) and stays -1 when the tab was pressed with no server in
     * mind: the panel then asks, instead of choosing a server and connecting to it
     * uninvited.
     */
    data class Launcher(
        val connectionId: Long = -1L,
        val half: Half = Half.Shell,
    )

    private val _launcher = MutableStateFlow(
        Launcher(connectionId = if (initialConnectionId > 0L) initialConnectionId else -1L),
    )
    val launcher: StateFlow<Launcher> = _launcher.asStateFlow()

    init {
        RecentSessions.ensureLoaded(app)
    }

    fun select(id: String) {
        LiveTerminalStore.setActive(id)
    }

    // --- launcher -------------------------------------------------------------

    fun pickConnection(id: Long) {
        _launcher.update { it.copy(connectionId = id) }
    }

    fun pickHalf(half: Half) {
        _launcher.update { it.copy(half = half) }
    }

    /**
     * The picked server, derived reactively from the launcher and the
     * connection list. A plain method reading `.value` would only refresh on
     * the caller's own recomposition; exposing it as state guarantees the
     * picker label and the probe follow every selection.
     */
    val pickedConnection: StateFlow<ConnectionEntity?> =
        combine(connections, _launcher) { list, launcher ->
            launcher.connectionId.takeIf { it > 0L }
                ?.let { id -> list.firstOrNull { it.id == id } }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** True while the Screen half is open on a real server, i.e. worth a tunnel. */
    fun probeWanted(): Boolean =
        TerminalLaunchRules.probeWanted(_launcher.value.connectionId, _launcher.value.half)

    /** A plain shell on the picked server. */
    fun startShell(): String? = start(TerminalLaunchRules.shellArgs())

    /** Attach to a Screen session the probe listed. */
    fun attachSession(socket: String): String? = start(TerminalLaunchRules.attachArgs(socket))

    /** Create (or attach-or-create) the named Screen session. */
    fun createSession(name: String): String? = TerminalLaunchRules.createArgs(name)?.let(::start)

    /**
     * One tap on a recent row: the same session, on ITS server - which is not necessarily
     * the one the panel is showing, so the row carries its own connection id.
     */
    fun openRecent(row: RecentSessions.RecentSession): String {
        val args = TerminalLaunchRules.recentArgs(row.mode, row.sessionName)
        return TerminalLauncher.open(app, row.connectionId, args.mode, args.sessionName)
    }

    fun removeRecent(row: RecentSessions.RecentSession) {
        RecentSessions.remove(app, row.connectionId, row.mode, row.sessionName)
    }

    /**
     * Open the session and let the store publish the tab; the screen watches [tabs]
     * rather than doing anything with the id.
     *
     * No server picked is a refusal, not an error to report: the panel does not offer the
     * action until one is chosen.
     */
    private fun start(args: OpenArgs): String? {
        val id = _launcher.value.connectionId
        if (id <= 0L) return null
        return TerminalLauncher.open(app, id, args.mode, args.sessionName)
    }

    // --- tabs -----------------------------------------------------------------

    /** Re-run the SSH connect for a tab whose open failed or whose link closed.
     *  The failed runner already removed itself from the service, so re-starting
     *  the connection for the same tab identity is safe (no duplicate session).
     *
     *  A tab that is re-dialling on its own, or being held for a network that is not
     *  there yet, is also accepted: Retry means "do not wait for the app's plan - dial
     *  now", and the service cancels the planned re-dial when this intent arrives. */
    fun retryTab(id: String) {
        val tab = LiveTerminalStore.tabOf(id) ?: return
        if (tab.state is LiveTerminalStore.SessionState.Active ||
            tab.state is LiveTerminalStore.SessionState.Connecting
        ) {
            // Already up, or already on its way up: nothing to retry.
            return
        }
        // Flip back to Connecting immediately so the UI gives feedback; the service
        // will re-run the connect for this same tab.
        LiveTerminalStore.updateTab(id, LiveTerminalStore.SessionState.Connecting)
        TerminalSessionService.startConnect(
            getApplication(),
            tabId = id,
            connectionId = tab.request.connectionId,
            mode = tab.request.mode,
            sessionName = tab.request.sessionName,
        )
    }

    /** Close one tab: disconnect its transport in the service, then drop the tab. */
    fun closeTab(id: String) {
        LiveTerminalStore.tabOf(id)?.let { t ->
            if (t.state.needsServiceClose) {
                TerminalSessionService.disconnect(getApplication(), id)
            }
        }
        LiveTerminalStore.removeTab(id)
    }

    /** Disconnect ALL live tabs (used by the exit-confirmation dialog). */
    fun disconnectAll() {
        LiveTerminalStore.tabs.value.forEach { t ->
            if (t.state.needsServiceClose) {
                TerminalSessionService.disconnect(getApplication(), t.id)
            }
        }
    }
}
