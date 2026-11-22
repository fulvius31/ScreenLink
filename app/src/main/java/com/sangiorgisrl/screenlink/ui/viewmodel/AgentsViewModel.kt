package com.sangiorgisrl.screenlink.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.ScreenLinkApp
import com.sangiorgisrl.screenlink.agent.AgentAvailability
import com.sangiorgisrl.screenlink.agent.AgentCommandBuilder
import com.sangiorgisrl.screenlink.agent.AgentDetector
import com.sangiorgisrl.screenlink.agent.AgentHarness
import com.sangiorgisrl.screenlink.agent.AgentPermissionMode
import com.sangiorgisrl.screenlink.agent.AgentSession
import com.sangiorgisrl.screenlink.agent.AgentSessionStatus
import com.sangiorgisrl.screenlink.data.ConnectionEntity
import com.sangiorgisrl.screenlink.i18n.UiText
import com.sangiorgisrl.screenlink.i18n.uiArg
import com.sangiorgisrl.screenlink.session.AgentSessionService
import com.sangiorgisrl.screenlink.ssh.friendlySshError
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Drives the agent hub: pick a saved SSH connection, probe the three harnesses,
 * start a session, and open/delete persisted sessions.
 *
 * The probe uses a short-lived SSH session and the same [SshConnector] host-key
 * policy as every other connection. Starting a session hands the work to the
 * foreground service, so the screen can navigate away immediately.
 */
class AgentsViewModel(
    application: Application,
    initialConnectionId: Long,
) : AndroidViewModel(application) {

    private val app = application as ScreenLinkApp
    private val appContext: Application = application
    private val repository = app.repository
    private val detector = AgentDetector(app.sshClient)

    val connections: StateFlow<List<ConnectionEntity>> = repository.connections
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    data class UiState(
        val connectionId: Long = -1L,
        val detecting: Boolean = false,
        val availability: Map<AgentHarness, AgentAvailability> = emptyMap(),
        val workspace: String = "~/",
        val model: String = "",
        val permissionMode: AgentPermissionMode = AgentPermissionMode.ASK,
        val error: UiText? = null,
    )

    private val _state = MutableStateFlow(
        UiState(connectionId = if (initialConnectionId > 0L) initialConnectionId else -1L)
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    val sessions: StateFlow<List<AgentSession>> = combine(
        app.agents.sessions,
        _state,
    ) { all, state ->
        val id = state.connectionId
        all.filter { id <= 0L || it.connectionId == id }
            .sortedByDescending { it.updatedAt }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _messages = Channel<UiText>(Channel.BUFFERED)
    val messages: Channel<UiText> = _messages

    private var detectJob: Job? = null
    private val detectMutex = Mutex()
    private var detectGeneration = 0
    private var startInFlight = false

    init {
        if (initialConnectionId > 0L) detect()
    }

    fun selectConnection(id: Long) {
        if (_state.value.connectionId == id) return
        _state.update { it.copy(connectionId = id, availability = emptyMap(), error = null) }
        if (id > 0L) detect()
    }

    fun setWorkspace(value: String) = _state.update { it.copy(workspace = value) }
    fun setModel(value: String) = _state.update { it.copy(model = value) }
    fun setPermissionMode(mode: AgentPermissionMode) = _state.update { it.copy(permissionMode = mode) }

    fun detect() {
        val connectionId = _state.value.connectionId
        if (connectionId <= 0L) return
        detectJob?.cancel()
        detectGeneration++
        val generation = detectGeneration
        detectJob = viewModelScope.launch {
            detectMutex.withLock {
                _state.update { it.copy(detecting = true, error = null) }
                var opened: com.jcraft.jsch.Session? = null
                try {
                    val connection = repository.getSshConnection(connectionId)
                        ?: throw AgentMissingConnection()
                    val keys = repository.getSshKeysForConnection(connectionId)
                    val session = app.sshConnector.connect(connection, keys)
                    opened = session
                    val availability = withContext(Dispatchers.IO) {
                        detector.detect(session)
                    }
                    if (generation == detectGeneration && _state.value.connectionId == connectionId) {
                        _state.update { it.copy(detecting = false, availability = availability) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (generation == detectGeneration) {
                        _state.update {
                            it.copy(
                                detecting = false,
                                error = if (e is AgentMissingConnection) {
                                    UiText.Resource(R.string.agent_error_connection_missing)
                                } else {
                                    UiText.Resource(
                                        R.string.agent_error_detect,
                                        friendlySshError(e),
                                    )
                                },
                            )
                        }
                    }
                } finally {
                    runCatching { opened?.disconnect() }
                }
            }
        }
    }

    /**
     * Create the persisted session and ask the foreground service to connect it.
     * [onStarted] is called with the new local session id.
     */
    fun startSession(
        harness: AgentHarness,
        onStarted: (String) -> Unit,
    ) {
        val state = _state.value
        val connectionId = state.connectionId
        if (connectionId <= 0L) {
            _messages.trySend(UiText.Resource(R.string.agent_error_connection_missing))
            return
        }
        val workspace = state.workspace.trim()
        if (workspace.isEmpty()) {
            _messages.trySend(UiText.Resource(R.string.agent_error_workspace))
            return
        }
        if (!AgentCommandBuilder.isSupportedWorkspace(workspace)) {
            _messages.trySend(UiText.Resource(R.string.agent_workspace_invalid))
            return
        }
        val availability = state.availability[harness]
        if (availability == null) {
            _messages.trySend(UiText.Resource(R.string.agent_error_check_server))
            return
        }
        if (!availability.installed) {
            _messages.trySend(
                UiText.Resource(
                    R.string.agent_error_not_installed,
                    UiText.Resource(harness.labelRes),
                )
            )
            return
        }
        if (availability.authenticated == false) {
            _messages.trySend(
                UiText.Resource(
                    R.string.agent_error_auth,
                    UiText.Resource(harness.labelRes),
                )
            )
            return
        }
        if (harness == AgentHarness.OPENCODE && !availability.serverSupported) {
            _messages.trySend(UiText.Resource(R.string.agent_server_unsupported))
            return
        }
        // The create + service-start path crosses the database and the service;
        // a second tap before navigation must not mint a second session.
        if (startInFlight) return
        startInFlight = true
        viewModelScope.launch {
            try {
                val connection = repository.get(connectionId)
                if (connection == null) {
                    _messages.trySend(UiText.Resource(R.string.agent_error_connection_missing))
                    return@launch
                }
                val now = System.currentTimeMillis()
                val session = AgentSession(
                    id = UUID.randomUUID().toString(),
                    connectionId = connectionId,
                    connectionName = connection.displayName.ifBlank { connection.host },
                    harness = harness,
                    workspace = workspace,
                    model = state.model.trim().takeIf { it.isNotEmpty() },
                    permissionMode = state.permissionMode,
                    remoteSessionId = null,
                    title = appContext.getString(harness.labelRes),
                    status = AgentSessionStatus.CONNECTING,
                    createdAt = now,
                    updatedAt = now,
                    version = availability.version,
                )
                try {
                    app.agents.create(session)
                    try {
                        AgentSessionService.start(appContext, session.id)
                        onStarted(session.id)
                    } catch (e: Exception) {
                        app.agents.markStatus(
                            session.id,
                            AgentSessionStatus.ERROR,
                            e.message ?: appContext.getString(R.string.agent_error_unknown),
                        )
                        _messages.trySend(
                            UiText.Resource(
                                R.string.agent_error_start,
                                uiArg(e.message ?: appContext.getString(R.string.agent_error_unknown)),
                            )
                        )
                    }
                } catch (e: Exception) {
                    _messages.trySend(
                        UiText.Resource(
                            R.string.agent_error_start,
                            uiArg(e.message ?: appContext.getString(R.string.agent_error_unknown)),
                        )
                    )
                }
            } finally {
                startInFlight = false
            }
        }
    }

    fun deleteSession(sessionId: String) = viewModelScope.launch {
        try {
            runCatching { AgentSessionService.stop(appContext, sessionId) }
            app.agents.delete(sessionId)
        } catch (e: Exception) {
            _messages.trySend(
                UiText.Resource(
                    R.string.agent_error_delete,
                    uiArg(e.message ?: appContext.getString(R.string.agent_error_unknown)),
                )
            )
        }
    }

    fun reconnect(sessionId: String) {
        val session = app.agents.session(sessionId) ?: return
        try {
            AgentSessionService.start(appContext, session.id)
        } catch (e: Exception) {
            _messages.trySend(
                UiText.Resource(
                    R.string.agent_error_reconnect,
                    uiArg(e.message ?: appContext.getString(R.string.agent_error_unknown)),
                )
            )
        }
    }

    private class AgentMissingConnection : Exception("connection missing")
}
