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
import com.sangiorgisrl.screenlink.agent.AgentModelMemory
import com.sangiorgisrl.screenlink.agent.AgentPermissionMode
import com.sangiorgisrl.screenlink.agent.AgentSession
import com.sangiorgisrl.screenlink.agent.AgentSessionStatus
import com.sangiorgisrl.screenlink.agent.AgentSessionTitles
import com.sangiorgisrl.screenlink.agent.AgentStreamDeath
import com.sangiorgisrl.screenlink.agent.AgentThinkingEffort
import com.sangiorgisrl.screenlink.agent.CodexProfiles
import com.sangiorgisrl.screenlink.agent.OpenCodeInstance
import com.sangiorgisrl.screenlink.agent.OpenCodeInstanceDiscovery
import com.sangiorgisrl.screenlink.data.ConnectionEntity
import com.sangiorgisrl.screenlink.data.SshEndpoint
import com.sangiorgisrl.screenlink.data.endpoint
import com.sangiorgisrl.screenlink.i18n.UiText
import com.sangiorgisrl.screenlink.i18n.uiArg
import com.sangiorgisrl.screenlink.session.AgentSessionService
import com.sangiorgisrl.screenlink.ssh.friendlySshError
import com.sangiorgisrl.screenlink.transfer.BrowseGeneration
import com.sangiorgisrl.screenlink.transfer.BrowseSession
import com.sangiorgisrl.screenlink.transfer.RemoteEntry
import com.sangiorgisrl.screenlink.transfer.RemotePaths
import com.sangiorgisrl.screenlink.transfer.TransferTransport
import com.sangiorgisrl.screenlink.transfer.friendlyBrowseError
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

    /** The localized tunnel-death sentence when the adapter's literal is what failed. */
    private fun errorDetail(e: Exception): String =
        if (e.message == AgentStreamDeath.BROKE_MESSAGE) {
            appContext.getString(R.string.agent_stream_dead)
        } else {
            e.message ?: appContext.getString(R.string.agent_error_unknown)
        }
    private val repository = app.repository
    private val detector = AgentDetector(app.sshClient)

    val connections: StateFlow<List<ConnectionEntity>> = repository.connections
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    data class UiState(
        val connectionId: Long = -1L,
        val detecting: Boolean = false,
        val availability: Map<AgentHarness, AgentAvailability> = emptyMap(),
        val workspace: String = "~/",
        val name: String = "",
        val nameEdited: Boolean = false,
        val folders: FolderPicker = FolderPicker.Hidden,
        val model: String = "",
        /**
         * True once the user has typed in the model field. It is what keeps the
         * remembered-model prefill from overwriting their own words, exactly like
         * [nameEdited] does for the session name.
         */
        val modelEdited: Boolean = false,
        /** Codex only: `$CODEX_HOME/<name>.config.toml`, applied as `-c` overrides. */
        val profile: String = "",
        val permissionMode: AgentPermissionMode = AgentPermissionMode.ASK,
        val thinkingEffort: AgentThinkingEffort = AgentThinkingEffort.DEFAULT,
        val error: UiText? = null,
        /** OpenCode servers found on the host by [discoverOpenCodeInstances]. */
        val instances: List<OpenCodeInstance> = emptyList(),
        val discoveringInstances: Boolean = false,
        /** True once the current connection's first discovery scan has settled. */
        val instancesLoaded: Boolean = false,
        val instancesError: UiText? = null,
    )

    /**
     * The workspace folder picker. It reuses the transfer layer's browse code
     * ([BrowseSession] over a pinned-host SFTP channel), so the folder list here
     * behaves exactly like the one in the Files screen.
     */
    sealed interface FolderPicker {
        data object Hidden : FolderPicker
        data object Loading : FolderPicker
        data class Ready(val path: String, val folders: List<RemoteEntry>) : FolderPicker
        data class Failed(val text: UiText) : FolderPicker
    }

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
    private var discoveryJob: Job? = null
    private var discoveryGeneration = 0
    private var startInFlight = false
    private val browse = BrowseSession(
        open = { ensureBrowseTransport() },
        // Same rule as the Files screen: a host edited while this picker is open
        // must redial, not keep listing the machine the profile used to point at.
        isCurrent = { browseMatchesSavedEndpoint() },
    )

    /** The endpoint [browse]'s channel was dialled for, or null when it is closed. */
    private var browseEndpoint: SshEndpoint? = null

    private suspend fun browseMatchesSavedEndpoint(): Boolean {
        val opened = browseEndpoint ?: return true
        val id = _state.value.connectionId
        if (id <= 0L) return false
        return repository.getSshConnection(id)?.endpoint() == opened
    }
    private val folderGeneration = BrowseGeneration()
    private var lastFolderPath: String? = null

    init {
        // The model field opens with the model that ran last on this connection:
        // typing an id like `openrouter/anthropic/claude-sonnet-4.5` on a phone is
        // the friction this form has left. The persisted session list arrives from
        // disk asynchronously, so follow the flow rather than reading it once, and
        // leave a field the user has typed in alone.
        viewModelScope.launch {
            app.agents.sessions.collect { applyModelMemory() }
        }
        if (initialConnectionId > 0L) detect()
    }

    /**
     * Fills an untouched model field with the model that ran last on the selected
     * connection (see [AgentModelMemory]). Blank when nothing has run there with a
     * known model, which is the same as leaving the choice to the harness default.
     */
    private fun applyModelMemory() {
        if (_state.value.modelEdited) return
        val remembered = AgentModelMemory.lastUsed(
            sessions = app.agents.sessions.value,
            connectionId = _state.value.connectionId,
        ).orEmpty()
        _state.update { if (it.model == remembered) it else it.copy(model = remembered) }
    }

    fun selectConnection(id: Long) {
        if (_state.value.connectionId == id) return
        // Invalidate and cancel the previous host's OpenCode scan too: a late
        // result must not display A's servers under B or wedge the spinner.
        discoveryJob?.cancel()
        discoveryGeneration++
        _state.update {
            it.copy(
                connectionId = id,
                availability = emptyMap(),
                error = null,
                folders = FolderPicker.Hidden,
                instances = emptyList(),
                discoveringInstances = false,
                instancesLoaded = false,
                instancesError = null,
                // A remembered model belongs to the connection being left, so it
                // goes with it; one the user typed themselves stays on screen.
                model = if (it.modelEdited) it.model else "",
            )
        }
        applyModelMemory()
        // Invalidate any listing still running for the host we are leaving, then
        // drop its SFTP channel: a late result must not reopen the dialog on the
        // new connection.
        folderGeneration.next()
        closeBrowseChannel()
        if (id > 0L) detect()
    }

    /**
     * Editing the workspace also renames the session - until the user types a name
     * of their own. Following the folder keeps the label meaningful for the common
     * case; the first keystroke in the name field ends the follow so a typed name
     * is never overwritten by the next folder tap.
     */
    fun setWorkspace(value: String) = _state.update {
        it.copy(
            workspace = value,
            name = if (it.nameEdited) it.name else AgentSessionTitles.fromWorkspace(value),
        )
    }

    fun setName(value: String) = _state.update { it.copy(name = value, nameEdited = true) }

    fun setModel(value: String) = _state.update { it.copy(model = value, modelEdited = true) }
    fun setProfile(value: String) = _state.update { it.copy(profile = value) }
    fun setPermissionMode(mode: AgentPermissionMode) = _state.update { it.copy(permissionMode = mode) }

    fun setThinkingEffort(effort: AgentThinkingEffort) =
        _state.update { it.copy(thinkingEffort = effort) }

    // --- workspace folder picker ---------------------------------------------

    fun openFolderPicker() {
        val current = _state.value.workspace.trim()
        val start = current.takeIf { AgentCommandBuilder.isSupportedWorkspace(it) && it != "~" && it != "~/" }
        _state.update { it.copy(folders = FolderPicker.Loading) }
        loadFolders(start)
    }

    fun closeFolderPicker() {
        // A listing that is still running must not reopen the dialog once it
        // finishes; bumping the generation makes its ticket stale.
        folderGeneration.next()
        _state.update { it.copy(folders = FolderPicker.Hidden) }
        closeBrowseChannel()
    }

    fun enterFolder(entry: RemoteEntry) {
        _state.update { it.copy(folders = FolderPicker.Loading) }
        loadFolders(entry.path)
    }

    fun goUpFolders() {
        val path = (_state.value.folders as? FolderPicker.Ready)?.path ?: return
        _state.update { it.copy(folders = FolderPicker.Loading) }
        loadFolders(RemotePaths.parent(path))
    }

    /** A breadcrumb tap. */
    fun goToFolder(path: String) {
        _state.update { it.copy(folders = FolderPicker.Loading) }
        loadFolders(path)
    }

    fun retryFolders() {
        _state.update { it.copy(folders = FolderPicker.Loading) }
        loadFolders(lastFolderPath)
    }

    /** The chosen folder becomes the workspace, and the name follows it. */
    fun chooseFolder(path: String) {
        setWorkspace(path)
        closeFolderPicker()
    }

    /** List [path] (or the account's home) and keep only the directories. */
    private fun loadFolders(path: String?) {
        if (_state.value.connectionId <= 0L) {
            _state.update { it.copy(folders = FolderPicker.Failed(UiText.Resource(R.string.err_connection_missing))) }
            return
        }
        val ticket = folderGeneration.next()
        lastFolderPath = path
        viewModelScope.launch {
            val result = runCatching {
                browse.use { opened ->
                    val target = path ?: opened.home()
                    target to RemotePaths.sort(opened.list(target).filter { it.isDirectory })
                }
            }
            // A newer tap owns the dialog: a listing for the folder the user left
            // must not land on screen behind the one they are waiting for.
            if (!folderGeneration.isCurrent(ticket)) return@launch
            result.onSuccess { (resolved, folders) ->
                _state.update { it.copy(folders = FolderPicker.Ready(resolved, folders)) }
            }.onFailure { error ->
                _state.update {
                    it.copy(
                        folders = FolderPicker.Failed(
                            if (error is BrowseConnectionGone) {
                                UiText.Resource(R.string.err_connection_missing)
                            } else {
                                friendlyBrowseError(error)
                            },
                        ),
                    )
                }
            }
        }
    }

    private suspend fun ensureBrowseTransport(): TransferTransport {
        val id = _state.value.connectionId
        if (id <= 0L) throw BrowseConnectionGone()
        val connection = repository.getSshConnection(id) ?: throw BrowseConnectionGone()
        val keys = repository.getSshKeysForConnection(id)
        val transport = app.transferTransports.open(connection, keys)
        browseEndpoint = connection.endpoint()
        return transport
    }

    /**
     * Hand the SFTP channel back. NOT [viewModelScope]: [onCleared] runs when that
     * scope is already cancelled, so the launch would never run and the server
     * would be left holding a dead channel.
     */
    private fun closeBrowseChannel() {
        browseEndpoint = null
        app.appScope.launch(Dispatchers.IO) { browse.close() }
    }

    override fun onCleared() {
        closeBrowseChannel()
        super.onCleared()
    }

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
        // Only Codex has config profiles, and the name becomes part of a remote
        // path, so it is checked here before a session is created. Another
        // harness simply ignores the field.
        val profile = state.profile.trim().takeIf { harness == AgentHarness.CODEX }.orEmpty()
        if (profile.isNotEmpty() && !CodexProfiles.isValidName(profile)) {
            _messages.trySend(UiText.Resource(R.string.agent_profile_invalid))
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
                    thinkingEffort = state.thinkingEffort,
                    profile = profile.takeIf { it.isNotEmpty() },
                    remoteSessionId = null,
                    title = AgentSessionTitles.resolve(
                        custom = state.name,
                        workspace = workspace,
                        fallback = appContext.getString(harness.labelRes),
                    ),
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
                    } catch (e: CancellationException) {
                        // The screen went away mid-start. The row exists but no
                        // runner will ever pick it up, so make it reconnectable
                        // instead of leaving it CONNECTING forever.
                        app.appScope.launch {
                            app.agents.markStatus(session.id, AgentSessionStatus.DISCONNECTED)
                        }
                        throw e
                    } catch (e: Exception) {
                        app.agents.markStatus(
                            session.id,
                            AgentSessionStatus.ERROR,
                            errorDetail(e),
                        )
                        _messages.trySend(
                            UiText.Resource(
                                R.string.agent_error_start,
                                uiArg(errorDetail(e)),
                            )
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _messages.trySend(
                        UiText.Resource(
                            R.string.agent_error_start,
                            uiArg(errorDetail(e)),
                        )
                    )
                }
            } finally {
                startInFlight = false
            }
        }
    }

    /**
     * Scan the host for every running OpenCode server and probe each one's
     * session list. Best-effort like [detect]: a host without `ps`/`ss` or a
     * server that refuses the probe still reports what was found.
     */
    fun discoverOpenCodeInstances() {
        val connectionId = _state.value.connectionId
        if (connectionId <= 0L) return
        discoveryJob?.cancel()
        discoveryGeneration++
        val generation = discoveryGeneration
        discoveryJob = viewModelScope.launch {
            _state.update {
                it.copy(
                    discoveringInstances = true,
                    instancesLoaded = false,
                    instances = emptyList(),
                    instancesError = null,
                )
            }
            var opened: com.jcraft.jsch.Session? = null
            try {
                val connection = repository.getSshConnection(connectionId)
                    ?: throw AgentMissingConnection()
                val keys = repository.getSshKeysForConnection(connectionId)
                val session = app.sshConnector.connect(connection, keys)
                opened = session
                val instances = withContext(Dispatchers.IO) {
                    OpenCodeInstanceDiscovery(app.sshClient).discover(session)
                }
                if (generation == discoveryGeneration && _state.value.connectionId == connectionId) {
                    _state.update {
                        it.copy(
                            discoveringInstances = false,
                            instancesLoaded = true,
                            instances = instances,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == discoveryGeneration &&
                    _state.value.connectionId == connectionId
                ) {
                    _state.update {
                        it.copy(
                            discoveringInstances = false,
                            instancesLoaded = true,
                            instances = emptyList(),
                            instancesError = if (e is AgentMissingConnection) {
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

    /**
     * Create a session attached to a discovered server: no private server is
     * started, the existing server is forwarded instead. [remoteSessionId]
     * opens an existing server session when given, else a new one is minted
     * on that server by the adapter.
     */
    fun attachToInstance(
        instance: OpenCodeInstance,
        remoteSessionId: String? = null,
        onStarted: (String) -> Unit,
    ) {
        val state = _state.value
        val connectionId = state.connectionId
        if (connectionId <= 0L || instance.port == null) {
            _messages.trySend(UiText.Resource(R.string.agent_error_connection_missing))
            return
        }
        if (startInFlight) return
        startInFlight = true
        viewModelScope.launch {
            try {
                val connection = repository.get(connectionId)
                    ?: throw AgentMissingConnection()
                val now = System.currentTimeMillis()
                val session = AgentSession(
                    id = UUID.randomUUID().toString(),
                    connectionId = connectionId,
                    connectionName = connection.displayName.ifBlank { connection.host },
                    harness = AgentHarness.OPENCODE,
                    workspace = instance.workspace?.takeIf { it.isNotBlank() }
                        ?: state.workspace.trim().ifBlank { "~/" },
                    model = state.model.trim().takeIf { it.isNotEmpty() },
                    permissionMode = state.permissionMode,
                    thinkingEffort = state.thinkingEffort,
                    remoteSessionId = remoteSessionId,
                    title = AgentSessionTitles.resolve(
                        custom = state.name,
                        workspace = instance.workspace.orEmpty(),
                        fallback = appContext.getString(AgentHarness.OPENCODE.labelRes),
                    ),
                    status = AgentSessionStatus.CONNECTING,
                    createdAt = now,
                    updatedAt = now,
                    externalServerPort = instance.port,
                    externalServerOwnerId = instance.ownerSessionId,
                )
                app.agents.create(session)
                try {
                    AgentSessionService.start(appContext, session.id)
                    onStarted(session.id)
                } catch (e: CancellationException) {
                    app.appScope.launch {
                        app.agents.markStatus(session.id, AgentSessionStatus.DISCONNECTED)
                    }
                    throw e
                } catch (e: Exception) {
                    app.agents.markStatus(session.id, AgentSessionStatus.ERROR, errorDetail(e))
                    _messages.trySend(
                        UiText.Resource(R.string.agent_error_start, uiArg(errorDetail(e)))
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.trySend(
                    UiText.Resource(R.string.agent_error_start, uiArg(errorDetail(e)))
                )
            } finally {
                startInFlight = false
            }
        }
    }

    fun deleteSession(sessionId: String) = viewModelScope.launch {
        try {
            runCatching {
                AgentSessionService.stop(appContext, sessionId, terminateRemote = true)
            }
            app.agents.delete(sessionId)
        } catch (e: Exception) {
            _messages.trySend(
                UiText.Resource(
                    R.string.agent_error_delete,
                    uiArg(errorDetail(e)),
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
                    uiArg(errorDetail(e)),
                )
            )
        }
    }

    /** Rename a session from the list. A blank name is refused by the store. */
    fun renameSession(sessionId: String, title: String) = viewModelScope.launch {
        try {
            app.agents.rename(sessionId, title)
        } catch (e: Exception) {
            _messages.trySend(
                UiText.Resource(
                    R.string.agent_error_rename,
                    uiArg(errorDetail(e)),
                )
            )
        }
    }

    private class AgentMissingConnection : Exception("connection missing")

    private class BrowseConnectionGone : Exception("connection missing")
}
