package com.sangiorgisrl.screenlink.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ScreenLinkApp
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.i18n.UiText
import com.sangiorgisrl.screenlink.i18n.uiArg
import com.sangiorgisrl.screenlink.data.ConnectionEntity
import com.sangiorgisrl.screenlink.data.SshEndpoint
import com.sangiorgisrl.screenlink.data.endpoint
import com.sangiorgisrl.screenlink.net.Connectivity
import com.sangiorgisrl.screenlink.net.NetworkPath
import com.sangiorgisrl.screenlink.ssh.ScreenSession
import com.sangiorgisrl.screenlink.ssh.friendlySshError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Connects to a saved connection and drives the GNU Screen session list:
 * listing, creating, detaching and deleting sessions on the remote host.
 */
class OverviewViewModel(
    application: Application,
    private val connectionId: Long,
) : AndroidViewModel(application) {

    private val app = application as ScreenLinkApp
    private val repository = app.repository
    private val ssh = app.sshClient
    private val sshConnector = app.sshConnector

    sealed interface OverviewState {
        data object Loading : OverviewState
        data class Connected(
            val hasScreen: Boolean,
            val sessions: List<ScreenSession>,
            val fingerprint: String?,
            val isBusy: Boolean = false,
        ) : OverviewState
        data class Error(val message: UiText) : OverviewState
    }

    private val _state = MutableStateFlow<OverviewState>(OverviewState.Loading)
    val state: StateFlow<OverviewState> = _state.asStateFlow()

    private val _connection = MutableStateFlow<ConnectionEntity?>(null)
    val connection: StateFlow<ConnectionEntity?> = _connection.asStateFlow()

    private val _snackbar = Channel<UiText>(Channel.BUFFERED)
    val snackbar: Channel<UiText> = _snackbar

    private var jschSession: Session? = null

    /**
     * The endpoint [jschSession] was dialled for. Compared against the saved profile
     * on refresh, so an edit to the host or port cannot leave this screen listing the
     * machine the profile used to point at.
     */
    private var openedEndpoint: SshEndpoint? = null

    /**
     * The network path [jschSession] was dialled over. A tunnel cannot follow the phone
     * onto a new network (Android binds a socket to the network it was created on), so
     * after a Wi-Fi/cellular switch or a VPN re-start this tunnel is pointed at a route
     * that no longer answers, while JSch still reports it connected for up to its whole
     * keepalive budget. Refreshing through it would show a stale session list with no
     * explanation.
     */
    private var openedConnectivity: Connectivity? = null

    /**
     * Retry/refresh can be tapped while the previous handshake is still running.
     * One job and one mutex make that a single-flight operation instead of two
     * concurrent connects whose later result overwrites (and leaks) the earlier
     * session.
     */
    private var connectJob: Job? = null
    private val connectMutex = Mutex()

    init {
        viewModelScope.launch {
            _connection.value = repository.get(connectionId)
            startConnect()
        }
    }

    fun retry() {
        startConnect(restart = true)
    }

    private fun startConnect(restart: Boolean = false) {
        if (restart) connectJob?.cancel()
        if (!restart && connectJob?.isActive == true) return
        connectJob = viewModelScope.launch {
            connectMutex.withLock { connect() }
        }
    }

    private suspend fun connect() {
        coroutineContext.ensureActive()
        _state.value = OverviewState.Loading
        val connection = _connection.value
        if (connection == null) {
            _state.value = OverviewState.Error(UiText.Resource(R.string.err_connection_missing))
            return
        }
        var opened: Session? = null
        try {
            runCatching { jschSession?.disconnect() }
            jschSession = null
            // Decrypted credentials are produced by the repository (the only crypto
            // site); the entity flow above stays for display only.
            val sshConnection = repository.getSshConnection(connectionId)
                ?: run {
                    _state.value = OverviewState.Error(UiText.Resource(R.string.err_connection_missing))
                    return
                }
            val credentials = repository.getSshKeysForConnection(connectionId)
            // The ONE way to connect: SshConnector enforces the pin during the
            // handshake, asks the user to confirm a key that has never been seen,
            // and writes the pin only for a key that was confirmed or already
            // trusted. A genuinely changed key throws before this line returns,
            // so the pin can never be silently overwritten from here.
            val session = sshConnector.connect(sshConnection, credentials)
            opened = session
            coroutineContext.ensureActive()
            runCatching { jschSession?.disconnect() }
            jschSession = session
            openedEndpoint = sshConnection.endpoint()
            // The path this socket now belongs to. A later refresh compares it: a
            // handover leaves this tunnel on a route that no longer answers.
            openedConnectivity = app.connectivity.snapshot()
            opened = null
            // What is left is the display copy of the fingerprint, which the
            // connector has already verified against the pin.
            val fingerprint = withContext(Dispatchers.IO) { ssh.serverFingerprint(session) }
            _connection.value = repository.get(connectionId)
                ?: connection.copy(serverFingerprint = fingerprint)
            refreshSessions(session)
        } catch (e: CancellationException) {
            runCatching { opened?.disconnect() }
            runCatching { jschSession?.disconnect() }
            jschSession = null
            throw e
        } catch (e: Exception) {
            runCatching { opened?.disconnect() }
            // The address and the path it was dialled over are the two halves of a
            // timeout worth naming: "no answer" over a VPN-only address usually means the
            // tunnel was not carrying this app, not that the address is wrong.
            _state.value = OverviewState.Error(
                friendlySshError(
                    e,
                    "${connection.host}:${connection.port}",
                    app.connectivity.snapshot(),
                ),
            )
        }
    }

    private suspend fun refreshSessions(session: Session) {
        try {
            val hasScreen = withContext(Dispatchers.IO) { ssh.isScreenInstalled(session) }
            val sessions = if (hasScreen) {
                withContext(Dispatchers.IO) { ssh.listScreenSessions(session) }
            } else {
                emptyList()
            }
            _state.value = OverviewState.Connected(
                hasScreen = hasScreen,
                sessions = sessions,
                fingerprint = _connection.value?.serverFingerprint,
            )
        } catch (e: Exception) {
            _state.value = OverviewState.Error(friendlySshError(e))
        }
    }

    fun refresh() = viewModelScope.launch {
        _state.value = (_state.value as? OverviewState.Connected)?.copy(isBusy = true) ?: _state.value
        val session = jschSession
        // The saved profile may have moved while this screen was open: a VPN switch,
        // a DHCP lease, an edit in the connection form. The tunnel in hand still
        // answers, so a liveness check alone would keep listing the machine the
        // profile USED to point at - and the user would be looking at the wrong
        // server's Screen sessions while wondering why the new address "does not
        // work".
        val moved = openedEndpoint != null &&
            repository.getSshConnection(connectionId)?.endpoint()?.let { it != openedEndpoint } == true
        // Or the PHONE moved: the tunnel is bound to the network it was dialled over,
        // so a Wi-Fi/cellular handover or a VPN re-start leaves it answering - if at all
        // - on a route that no longer exists, while JSch still calls it connected.
        val pathMoved = openedConnectivity?.let {
            NetworkPath.moved(it, app.connectivity.snapshot())
        } == true
        if (session == null || !session.isConnected || moved || pathMoved) {
            // The old tunnel died (NAT timeout, server restart, keepalive drop, a
            // network handover) or the endpoint changed - reconnect and re-list instead
            // of silently showing a stale list. If a connect is already in flight this is
            // a no-op; it will publish its result.
            startConnect()
        } else {
            refreshSessions(session)
        }
    }

    /**
     * Release the SSH session when the user is about to open a terminal screen.
     * Prevents the overview keeping a second live tunnel open while the terminal
     * screen runs (the next Refresh reconnects automatically).
     */
    fun releaseSshSession() {
        connectJob?.cancel()
        connectJob = null
        runCatching { jschSession?.disconnect() }
        jschSession = null
    }

    fun createSession(name: String) = viewModelScope.launch {
        setBusy(true)
        val session = jschSession
        if (session == null) {
            setBusy(false)
            return@launch
        }
        val result = runCatching { withContext(Dispatchers.IO) { ssh.createScreenSession(session, name) } }
        setBusy(false)
        val res = result.getOrNull()
        _snackbar.trySend(
            when {
                res == null -> UiText.Resource(
                    R.string.snack_create_failed,
                    friendlySshError(result.exceptionOrNull()!!),
                )
                res.exitStatus == 0 -> UiText.Resource(R.string.snack_created, uiArg(name))
                else -> UiText.Resource(
                    R.string.snack_create_failed,
                    uiArg(res.stderr.ifBlank { res.stdout }),
                )
            }
        )
        refresh()
    }

    fun killSession(sessionInfo: ScreenSession) = viewModelScope.launch {
        setBusy(true)
        val session = jschSession
        if (session == null) {
            setBusy(false)
            return@launch
        }
        val result = runCatching { withContext(Dispatchers.IO) { ssh.killScreenSession(session, sessionInfo.socket) } }
        setBusy(false)
        val res = result.getOrNull()
        _snackbar.trySend(
            when {
                res == null -> UiText.Resource(
                    R.string.snack_delete_failed,
                    friendlySshError(result.exceptionOrNull()!!),
                )
                res.exitStatus == 0 -> UiText.Resource(R.string.snack_deleted, uiArg(sessionInfo.socket))
                else -> UiText.Resource(
                    R.string.snack_delete_failed,
                    uiArg(res.stderr.ifBlank { res.stdout }),
                )
            }
        )
        refresh()
    }

    fun detachSession(sessionInfo: ScreenSession) = viewModelScope.launch {
        setBusy(true)
        val session = jschSession
        if (session == null) {
            setBusy(false)
            return@launch
        }
        val result = runCatching { withContext(Dispatchers.IO) { ssh.detachScreenSession(session, sessionInfo.socket) } }
        setBusy(false)
        val res = result.getOrNull()
        _snackbar.trySend(
            when {
                res == null -> UiText.Resource(
                    R.string.snack_detach_failed,
                    friendlySshError(result.exceptionOrNull()!!),
                )
                res.exitStatus == 0 -> UiText.Resource(R.string.snack_detached, uiArg(sessionInfo.socket))
                else -> UiText.Resource(
                    R.string.snack_detach_failed,
                    uiArg(res.stderr.ifBlank { res.stdout }),
                )
            }
        )
        refresh()
    }

    private fun setBusy(busy: Boolean) {
        _state.value = (_state.value as? OverviewState.Connected)?.copy(isBusy = busy) ?: _state.value
    }

    override fun onCleared() {
        connectJob?.cancel()
        connectJob = null
        runCatching { jschSession?.disconnect() }
        jschSession = null
        super.onCleared()
    }
}
