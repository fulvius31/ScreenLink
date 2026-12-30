package com.sangiorgisrl.screenlink.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.agent.AgentAvailability
import com.sangiorgisrl.screenlink.agent.AgentCommandBuilder
import com.sangiorgisrl.screenlink.agent.AgentHarness
import com.sangiorgisrl.screenlink.agent.AgentPermissionMode
import com.sangiorgisrl.screenlink.agent.AgentThinkingEffort
import com.sangiorgisrl.screenlink.agent.CodexProfiles
import com.sangiorgisrl.screenlink.agent.OpenCodeInstance
import com.sangiorgisrl.screenlink.data.ConnectionEntity
import com.sangiorgisrl.screenlink.i18n.rememberResolved
import com.sangiorgisrl.screenlink.i18n.resolve
import com.sangiorgisrl.screenlink.transfer.RemoteEntry
import com.sangiorgisrl.screenlink.transfer.RemotePaths
import com.sangiorgisrl.screenlink.ui.adaptive.AdaptiveContent
import com.sangiorgisrl.screenlink.ui.theme.statusColors
import com.sangiorgisrl.screenlink.ui.viewmodel.AgentsViewModel


/**
 * Starting one agent session, on a screen of its own.
 *
 * This used to be the top of the AI agents tab: server, then the check, then the
 * setup fields, then one card per harness - and the sessions the user actually
 * came back for sat below all of it, unreachable until a server had been picked.
 * The tab is that list now, so everything that only matters ONCE, when a session
 * is created, lives here behind the tab's **+** button.
 *
 * A screen rather than a sheet, for two measured reasons: the workspace is browsed
 * **on the server** through [FolderPickerDialog], which would stack a dialog on top
 * of a sheet, and the availability check needs room to say "this server has no
 * OpenCode" without taking the session list down with it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewAgentSessionScreen(
    viewModel: AgentsViewModel,
    onBack: () -> Unit,
    onAddConnection: () -> Unit,
    onStarted: (String) -> Unit,
) {
    val connections by viewModel.connections.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val resources = LocalResources.current

    LaunchedEffect(Unit) {
        for (message in viewModel.messages) {
            snackbarHostState.showSnackbar(message.resolve(resources))
        }
    }
    val openCodeInstalled = state.availability[AgentHarness.OPENCODE]?.installed == true
    LaunchedEffect(state.connectionId, openCodeInstalled) {
        if (openCodeInstalled && !state.instancesLoaded && !state.discoveringInstances) {
            viewModel.discoverOpenCodeInstances()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.agent_new_title),
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            // Which server this attempt is against: the tab no longer
                            // says it, and starting a session on the wrong machine is
                            // the one mistake this screen can make that is not obvious
                            // from what is typed in.
                            text = connections.firstOrNull { it.id == state.connectionId }
                                ?.displayName
                                ?: stringResource(R.string.agent_new_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
                actions = {
                    if (state.connectionId > 0L) {
                        IconButton(onClick = viewModel::detect, enabled = !state.detecting) {
                            if (state.detecting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(
                                    Icons.Outlined.Refresh,
                                    contentDescription = stringResource(R.string.agent_refresh),
                                )
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        AdaptiveContent(modifier = Modifier.padding(padding)) { _, contentModifier ->
            LazyColumn(
                modifier = contentModifier,
                contentPadding = PaddingValues(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (connections.isEmpty()) {
                    item(key = "no-connections") {
                        AddFirstConnectionCard(onAddConnection = onAddConnection)
                    }
                } else {
                    item(key = "connection") {
                        ConnectionPicker(
                            connections = connections,
                            selectedId = state.connectionId,
                            onSelect = viewModel::selectConnection,
                        )
                    }

                    if (state.connectionId <= 0L) {
                        item(key = "choose-server") { ChooseServerCard() }
                    } else {
                        item(key = "server") {
                            ServerStatusCard(
                                connection = connections.firstOrNull { it.id == state.connectionId },
                                detecting = state.detecting,
                                onDetect = viewModel::detect,
                            )
                        }

                        if (openCodeInstalled) {
                            item(key = "opencode-instances") {
                                OpenCodeInstancesCard(
                                    instances = state.instances,
                                    discovering = state.discoveringInstances,
                                    loaded = state.instancesLoaded,
                                    error = state.instancesError,
                                    onRefresh = viewModel::discoverOpenCodeInstances,
                                    onAttach = { instance, remoteSessionId ->
                                        viewModel.attachToInstance(
                                            instance,
                                            remoteSessionId = remoteSessionId,
                                            onStarted = onStarted,
                                        )
                                    },
                                )
                            }
                        }

                        state.error?.let { error ->
                            item(key = "error") {
                                ErrorCard(text = error.rememberResolved())
                            }
                        }

                        item(key = "setup") {
                            AgentSetupCard(
                                workspace = state.workspace,
                                name = state.name,
                                model = state.model,
                                profile = state.profile,
                                permissionMode = state.permissionMode,
                                thinkingEffort = state.thinkingEffort,
                                enabled = !state.detecting,
                                onWorkspace = viewModel::setWorkspace,
                                onName = viewModel::setName,
                                onBrowse = viewModel::openFolderPicker,
                                onModel = viewModel::setModel,
                                onProfile = viewModel::setProfile,
                                onPermissionMode = viewModel::setPermissionMode,
                                onThinkingEffort = viewModel::setThinkingEffort,
                            )
                        }

                        items(AgentHarness.entries, key = { it.id }) { harness ->
                            HarnessCard(
                                harness = harness,
                                availability = state.availability[harness],
                                detecting = state.detecting,
                                workspace = state.workspace,
                                onStart = {
                                    viewModel.startSession(harness, onStarted = onStarted)
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (state.folders !is AgentsViewModel.FolderPicker.Hidden) {
        FolderPickerDialog(
            picker = state.folders,
            onDismiss = viewModel::closeFolderPicker,
            onEnter = viewModel::enterFolder,
            onUp = viewModel::goUpFolders,
            onCrumb = viewModel::goToFolder,
            onRetry = viewModel::retryFolders,
            onChoose = viewModel::chooseFolder,
        )
    }
}

/**
 * Servers already running on the host, found over SSH. Attaching forwards
 * the existing server instead of starting a private one; a session listed
 * under an instance opens that exact conversation.
 */
@Composable
private fun OpenCodeInstancesCard(
    instances: List<OpenCodeInstance>,
    discovering: Boolean,
    loaded: Boolean,
    error: com.sangiorgisrl.screenlink.i18n.UiText?,
    onRefresh: () -> Unit,
    onAttach: (OpenCodeInstance, String?) -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.agent_instances_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.weight(1f))
                if (discovering) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    IconButton(onClick = onRefresh) {
                        Icon(
                            Icons.Outlined.Refresh,
                            contentDescription = stringResource(R.string.agent_refresh),
                        )
                    }
                }
            }
            Text(
                text = stringResource(R.string.agent_instances_help),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            error?.let {
                Text(
                    text = it.rememberResolved(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            when {
                (discovering || !loaded) && instances.isEmpty() ->
                    Text(
                        text = stringResource(R.string.agent_instances_discovering),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                instances.isEmpty() ->
                    Text(
                        text = stringResource(R.string.agent_instances_none),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                else -> instances.forEach { instance ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = instance.workspace?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.agent_instance_external),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = if (instance.ownerSessionId != null) {
                                    stringResource(R.string.agent_instance_owned)
                                } else {
                                    stringResource(R.string.agent_instance_external)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = if (instance.port != null) {
                                stringResource(
                                    R.string.agent_instance_pid_port,
                                    instance.pid,
                                    instance.port,
                                )
                            } else {
                                stringResource(R.string.agent_instance_pid, instance.pid)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (!instance.attachable) {
                            Text(
                                text = stringResource(R.string.agent_instance_not_attachable),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        } else {
                            TextButton(onClick = { onAttach(instance, null) }) {
                                Text(stringResource(R.string.agent_instance_attach_new))
                            }
                            if (instance.sessions.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.agent_instance_no_sessions),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                instance.sessions.forEach { serverSession ->
                                    TextButton(onClick = { onAttach(instance, serverSession.id) }) {
                                        Text(
                                            text = serverSession.title?.takeIf { it.isNotBlank() }
                                                ?: serverSession.id,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The nudge shown until a server is picked. */
@Composable
private fun ChooseServerCard() {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Outlined.Dns,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(14.dp))
            Text(
                text = stringResource(R.string.agent_choose_server_help),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * The tab's way in: a labelled button rather than a bare icon, because "what does
 * this start?" is the question a bare **+** under a session list always raises -
 * and starting a session is the one action here that costs the server a process.
 */
@Composable
fun NewAgentSessionFab(onClick: () -> Unit) {
    ExtendedFloatingActionButton(
        onClick = onClick,
        icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
        text = { Text(stringResource(R.string.agent_new_title)) },
    )
}

/**
 * Workspace folder picker over SFTP. Breadcrumbs jump, rows descend, and the
 * confirm button picks the folder that is currently open - the same gestures the
 * Files screen already teaches.
 */
@Composable
internal fun FolderPickerDialog(
    picker: AgentsViewModel.FolderPicker,
    onDismiss: () -> Unit,
    onEnter: (RemoteEntry) -> Unit,
    onUp: () -> Unit,
    onCrumb: (String) -> Unit,
    onRetry: () -> Unit,
    onChoose: (String) -> Unit,
) {
    val ready = picker as? AgentsViewModel.FolderPicker.Ready
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.FolderOpen, contentDescription = null) },
        title = { Text(stringResource(R.string.agent_folder_picker_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ready?.let { folder ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onUp, enabled = RemotePaths.parent(folder.path) != null) {
                            Icon(
                                Icons.Outlined.ArrowUpward,
                                contentDescription = stringResource(R.string.agent_folder_up),
                            )
                        }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            RemotePaths.breadcrumbs(folder.path).forEach { (label, path) ->
                                TextButton(onClick = { onCrumb(path) }) {
                                    Text(text = label, maxLines = 1)
                                }
                            }
                        }
                    }
                }
                when (picker) {
                    AgentsViewModel.FolderPicker.Loading -> Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    }

                    is AgentsViewModel.FolderPicker.Failed -> Column {
                        Text(
                            text = picker.text.rememberResolved(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        TextButton(onClick = onRetry) {
                            Text(stringResource(R.string.agent_folder_retry))
                        }
                    }

                    is AgentsViewModel.FolderPicker.Ready -> {
                        if (picker.folders.isEmpty()) {
                            Text(
                                text = stringResource(R.string.agent_folder_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            LazyColumn(modifier = Modifier.heightIn(max = 300.dp)) {
                                items(picker.folders, key = { it.path }) { entry ->
                                    TextButton(
                                        onClick = { onEnter(entry) },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Icon(
                                            Icons.Outlined.FolderOpen,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Text(
                                            text = entry.name,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    AgentsViewModel.FolderPicker.Hidden -> Unit
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { ready?.let { onChoose(it.path) } },
                enabled = ready != null,
            ) {
                Text(stringResource(R.string.agent_folder_choose))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.agent_cancel))
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConnectionPicker(
    connections: List<ConnectionEntity>,
    selectedId: Long,
    onSelect: (Long) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = connections.firstOrNull { it.id == selectedId }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = selected?.let {
                "${it.displayName} · ${it.username}@${it.host}"
            } ?: stringResource(R.string.agent_choose_connection),
            onValueChange = {},
            readOnly = true,
            label = { Text(stringResource(R.string.agent_connection)) },
            leadingIcon = { Icon(Icons.Outlined.Dns, contentDescription = null) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            singleLine = true,
            shape = MaterialTheme.shapes.large,
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            connections.forEach { connection ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(connection.displayName)
                            Text(
                                text = "${connection.username}@${connection.host}:${connection.port}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        onSelect(connection.id)
                    },
                )
            }
        }
    }
}

@Composable
private fun ServerStatusCard(
    connection: ConnectionEntity?,
    detecting: Boolean,
    onDetect: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.Dns,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = connection?.displayName ?: stringResource(R.string.agent_connection),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = if (detecting) {
                        stringResource(R.string.agent_detecting)
                    } else {
                        connection?.let { "${it.username}@${it.host}:${it.port}" }.orEmpty()
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            FilledTonalButton(onClick = onDetect, enabled = !detecting) {
                if (detecting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(Icons.Outlined.Refresh, contentDescription = null)
                }
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.agent_detect))
            }
        }
    }
}

@Composable
private fun ErrorCard(text: String) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(18.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
    }
}

@Composable
private fun AgentSetupCard(
    workspace: String,
    name: String,
    model: String,
    profile: String,
    permissionMode: AgentPermissionMode,
    thinkingEffort: AgentThinkingEffort,
    enabled: Boolean,
    onWorkspace: (String) -> Unit,
    onName: (String) -> Unit,
    onBrowse: () -> Unit,
    onModel: (String) -> Unit,
    onProfile: (String) -> Unit,
    onPermissionMode: (AgentPermissionMode) -> Unit,
    onThinkingEffort: (AgentThinkingEffort) -> Unit,
) {
    val workspaceOk = AgentCommandBuilder.isSupportedWorkspace(workspace)
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text(
                text = stringResource(R.string.agent_setup),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = workspace,
                onValueChange = onWorkspace,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.agent_workspace)) },
                placeholder = { Text(stringResource(R.string.agent_workspace_default)) },
                supportingText = {
                    Text(
                        text = if (workspaceOk) {
                            stringResource(R.string.agent_workspace_help)
                        } else {
                            stringResource(R.string.agent_workspace_invalid)
                        },
                        color = if (workspaceOk) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                },
                trailingIcon = {
                    IconButton(onClick = onBrowse, enabled = enabled) {
                        Icon(
                            Icons.Outlined.FolderOpen,
                            contentDescription = stringResource(R.string.agent_browse_folders),
                        )
                    }
                },
                isError = !workspaceOk,
                singleLine = true,
                enabled = enabled,
                shape = MaterialTheme.shapes.large,
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = name,
                onValueChange = onName,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.agent_session_name)) },
                supportingText = { Text(stringResource(R.string.agent_session_name_help)) },
                singleLine = true,
                enabled = enabled,
                shape = MaterialTheme.shapes.large,
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = model,
                onValueChange = onModel,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.agent_model)) },
                supportingText = { Text(stringResource(R.string.agent_model_help)) },
                singleLine = true,
                enabled = enabled,
                shape = MaterialTheme.shapes.large,
            )
            Spacer(Modifier.height(10.dp))
            // Codex only. `codex app-server` has no `--profile`, so the profile
            // file's settings are applied as `-c` overrides at launch.
            val profileOk = profile.isBlank() || CodexProfiles.isValidName(profile.trim())
            OutlinedTextField(
                value = profile,
                onValueChange = onProfile,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.agent_profile)) },
                supportingText = {
                    Text(
                        text = if (profileOk) {
                            stringResource(R.string.agent_profile_help)
                        } else {
                            stringResource(R.string.agent_profile_invalid)
                        },
                        color = if (profileOk) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                },
                singleLine = true,
                enabled = enabled,
                shape = MaterialTheme.shapes.large,
            )
            Spacer(Modifier.height(10.dp))
            PermissionModePicker(
                mode = permissionMode,
                enabled = enabled,
                onSelect = onPermissionMode,
            )
            Spacer(Modifier.height(10.dp))
            EffortPicker(
                effort = thinkingEffort,
                enabled = enabled,
                onSelect = onThinkingEffort,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PermissionModePicker(
    mode: AgentPermissionMode,
    enabled: Boolean,
    onSelect: (AgentPermissionMode) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { if (enabled) expanded = it },
    ) {
        OutlinedTextField(
            value = stringResource(mode.labelRes),
            onValueChange = {},
            readOnly = true,
            enabled = enabled,
            label = { Text(stringResource(R.string.agent_permission_mode)) },
            supportingText = { Text(stringResource(mode.helpRes)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            singleLine = true,
            shape = MaterialTheme.shapes.large,
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            AgentPermissionMode.entries.forEach { candidate ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(stringResource(candidate.labelRes))
                            Text(
                                text = stringResource(candidate.helpRes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        onSelect(candidate)
                    },
                )
            }
        }
    }
}

/**
 * The thinking-effort ladder, offered as a second question after the model.
 * [AgentThinkingEffort.DEFAULT] is the first row and sends nothing, so the
 * harness keeps its own setting; the levels after it ride the launch command
 * (Codex `-c model_reasoning_effort`, Claude `CLAUDE_CODE_EFFORT_LEVEL`,
 * OpenCode's per-model variant) and `/effort` mid-session. OpenCode's level
 * only applies when the server's catalogue offers it for the session's model,
 * which the transcript says out loud rather than letting the field imply.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EffortPicker(
    effort: AgentThinkingEffort,
    enabled: Boolean,
    onSelect: (AgentThinkingEffort) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { if (enabled) expanded = it },
    ) {
        OutlinedTextField(
            value = stringResource(effort.labelRes),
            onValueChange = {},
            readOnly = true,
            enabled = enabled,
            label = { Text(stringResource(R.string.agent_effort)) },
            supportingText = { Text(stringResource(R.string.agent_effort_help)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            singleLine = true,
            shape = MaterialTheme.shapes.large,
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            // entries keeps DEFAULT first: the "no choice" row before the ladder.
            AgentThinkingEffort.entries.forEach { candidate ->
                DropdownMenuItem(
                    text = { Text(stringResource(candidate.labelRes)) },
                    onClick = {
                        expanded = false
                        onSelect(candidate)
                    },
                )
            }
        }
    }
}

@Composable
private fun HarnessCard(
    harness: AgentHarness,
    availability: AgentAvailability?,
    detecting: Boolean,
    workspace: String,
    onStart: () -> Unit,
) {
    val installed = availability?.installed == true
    val authBlocked = availability?.authenticated == false
    val serverBlocked = harness == AgentHarness.OPENCODE &&
        availability?.installed == true && !availability.serverSupported
    val workspaceOk = AgentCommandBuilder.isSupportedWorkspace(workspace)
    val canStart = installed && !authBlocked && !serverBlocked && workspaceOk && !detecting
    val status = statusColors()

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.SmartToy,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(harness.labelRes),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(harness.descriptionRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            if (detecting) {
                StatusLine(
                    color = status.connecting,
                    text = stringResource(R.string.agent_detecting),
                )
            } else if (availability == null) {
                StatusLine(
                    color = status.idle,
                    text = stringResource(R.string.agent_not_checked),
                )
            } else if (!availability.installed) {
                StatusLine(
                    color = MaterialTheme.colorScheme.error,
                    text = stringResource(R.string.agent_not_installed),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.agent_not_installed_help, stringResource(harness.labelRes)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                StatusLine(
                    color = status.active,
                    text = availability.version?.let {
                        stringResource(R.string.agent_installed, it)
                    } ?: stringResource(R.string.agent_installed, harness.binary),
                )
                if (harness != AgentHarness.OPENCODE) {
                    when (availability.authenticated) {
                        true -> StatusLine(
                            color = status.active,
                            text = stringResource(R.string.agent_auth_ok),
                        )
                        false -> StatusLine(
                            color = MaterialTheme.colorScheme.error,
                            text = stringResource(R.string.agent_auth_required),
                        )
                        null -> StatusLine(
                            color = status.idle,
                            text = stringResource(R.string.agent_auth_unknown),
                        )
                    }
                }
                if (harness == AgentHarness.OPENCODE) {
                    StatusLine(
                        color = if (availability.serverSupported) status.active else MaterialTheme.colorScheme.error,
                        text = stringResource(
                            if (availability.serverSupported) {
                                R.string.agent_server_supported
                            } else {
                                R.string.agent_server_unsupported
                            }
                        ),
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Button(
                onClick = onStart,
                enabled = canStart,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.agent_start))
            }
            if (authBlocked) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.agent_error_auth, stringResource(harness.labelRes)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (serverBlocked) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.agent_server_unsupported),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun StatusLine(color: Color, text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

