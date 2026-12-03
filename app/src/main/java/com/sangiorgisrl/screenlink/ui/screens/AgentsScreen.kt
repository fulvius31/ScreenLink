package com.sangiorgisrl.screenlink.ui.screens

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Edit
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
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalConfiguration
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
import com.sangiorgisrl.screenlink.agent.AgentSession
import com.sangiorgisrl.screenlink.agent.AgentSessionStatus
import com.sangiorgisrl.screenlink.agent.AgentSessionTitles
import com.sangiorgisrl.screenlink.agent.CodexProfiles
import com.sangiorgisrl.screenlink.data.ConnectionEntity
import com.sangiorgisrl.screenlink.i18n.rememberResolved
import com.sangiorgisrl.screenlink.i18n.resolve
import com.sangiorgisrl.screenlink.ui.adaptive.AdaptiveContent
import com.sangiorgisrl.screenlink.ui.theme.statusColors
import com.sangiorgisrl.screenlink.ui.viewmodel.AgentsViewModel
import com.sangiorgisrl.screenlink.transfer.RemoteEntry
import com.sangiorgisrl.screenlink.transfer.RemotePaths
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * Native AI-agent hub.
 *
 * The three harnesses are integrated through their machine protocols, so this
 * screen never opens a terminal. It checks what the remote host has, collects
 * the workspace/model/permission choices once, and hands the live transport to
 * [com.sangiorgisrl.screenlink.session.AgentSessionService].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentsScreen(
    viewModel: AgentsViewModel,
    onBack: () -> Unit,
    onAddConnection: () -> Unit,
    onOpenSession: (String) -> Unit,
) {
    val connections by viewModel.connections.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val sessions by viewModel.sessions.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val resources = LocalResources.current
    val locale: Locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    var sessionToDelete by remember { mutableStateOf<AgentSession?>(null) }
    var sessionToRename by remember { mutableStateOf<AgentSession?>(null) }

    LaunchedEffect(Unit) {
        for (message in viewModel.messages) {
            snackbarHostState.showSnackbar(message.resolve(resources))
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.agent_title),
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = stringResource(R.string.agent_subtitle),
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
                        EmptyConnectionsCard(onAddConnection = onAddConnection)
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
                        item(key = "choose-server") {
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
                    } else {
                        item(key = "server") {
                            ServerStatusCard(
                                connection = connections.firstOrNull { it.id == state.connectionId },
                                detecting = state.detecting,
                                onDetect = viewModel::detect,
                            )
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
                                enabled = !state.detecting,
                                onWorkspace = viewModel::setWorkspace,
                                onName = viewModel::setName,
                                onBrowse = viewModel::openFolderPicker,
                                onModel = viewModel::setModel,
                                onProfile = viewModel::setProfile,
                                onPermissionMode = viewModel::setPermissionMode,
                            )
                        }

                        items(AgentHarness.entries, key = { it.id }) { harness ->
                            HarnessCard(
                                harness = harness,
                                availability = state.availability[harness],
                                detecting = state.detecting,
                                workspace = state.workspace,
                                onStart = {
                                    viewModel.startSession(harness, onStarted = onOpenSession)
                                },
                            )
                        }

                        item(key = "sessions-header") {
                            Column {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = stringResource(R.string.agent_sessions),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }

                        if (sessions.isEmpty()) {
                            item(key = "no-sessions") {
                                Card(
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    ),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(24.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        Icon(
                                            Icons.Outlined.SmartToy,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(40.dp),
                                        )
                                        Spacer(Modifier.height(10.dp))
                                        Text(
                                            text = stringResource(R.string.agent_no_sessions),
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            text = stringResource(R.string.agent_no_sessions_help),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }

                        items(sessions, key = { it.id }) { session ->
                            SessionRow(
                                session = session,
                                locale = locale,
                                onOpen = { onOpenSession(session.id) },
                                onReconnect = { viewModel.reconnect(session.id) },
                                onRename = { sessionToRename = session },
                                onDelete = { sessionToDelete = session },
                            )
                        }
                    }
                }
            }
        }
    }

    sessionToDelete?.let { session ->
        AlertDialog(
            onDismissRequest = { sessionToDelete = null },
            icon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
            title = { Text(stringResource(R.string.agent_delete_title)) },
            text = { Text(stringResource(R.string.agent_delete_body, session.title)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteSession(session.id)
                        sessionToDelete = null
                    },
                ) {
                    Text(
                        text = stringResource(R.string.agent_delete_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { sessionToDelete = null }) {
                    Text(stringResource(R.string.agent_cancel))
                }
            },
        )
    }

    sessionToRename?.let { session ->
        RenameSessionDialog(
            session = session,
            onDismiss = { sessionToRename = null },
            onRename = { title ->
                viewModel.renameSession(session.id, title)
                sessionToRename = null
            },
        )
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
 * Rename dialog. The field starts with the current name, and the path it came
 * from is shown underneath so a short name like `api` can still be told apart.
 */
@Composable
private fun RenameSessionDialog(
    session: AgentSession,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
) {
    var value by remember(session.id) { mutableStateOf(session.title) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Edit, contentDescription = null) },
        title = { Text(stringResource(R.string.agent_rename_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.agent_session_name)) },
                    singleLine = true,
                    shape = MaterialTheme.shapes.large,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = session.workspace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onRename(value) },
                enabled = value.isNotBlank(),
            ) {
                Text(stringResource(R.string.agent_rename_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.agent_cancel))
            }
        },
    )
}

/**
 * Workspace folder picker over SFTP. Breadcrumbs jump, rows descend, and the
 * confirm button picks the folder that is currently open - the same gestures the
 * Files screen already teaches.
 */
@Composable
private fun FolderPickerDialog(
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

@Composable
private fun EmptyConnectionsCard(onAddConnection: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.Outlined.Dns,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(48.dp),
            )
            Spacer(Modifier.height(14.dp))
            Text(
                text = stringResource(R.string.agent_no_connections),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.agent_no_connections_help),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(20.dp))
            Button(onClick = onAddConnection) {
                Icon(Icons.Outlined.Add, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.agent_add_connection))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConnectionPicker(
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
    enabled: Boolean,
    onWorkspace: (String) -> Unit,
    onName: (String) -> Unit,
    onBrowse: () -> Unit,
    onModel: (String) -> Unit,
    onProfile: (String) -> Unit,
    onPermissionMode: (AgentPermissionMode) -> Unit,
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

@Composable
private fun SessionRow(
    session: AgentSession,
    locale: Locale,
    onOpen: () -> Unit,
    onReconnect: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val status = statusColors()
    val statusColor = when (session.status) {
        AgentSessionStatus.RUNNING, AgentSessionStatus.CONNECTED -> status.active
        AgentSessionStatus.CONNECTING, AgentSessionStatus.WAITING_APPROVAL -> status.connecting
        AgentSessionStatus.ERROR -> MaterialTheme.colorScheme.error
        else -> status.idle
    }
    val date = remember(session.updatedAt, locale) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale)
            .format(Date(session.updatedAt))
    }
    Card(
        onClick = onOpen,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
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
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        // The model that ran last, next to the folder name: with several
                        // sessions on one host, "screen-on-android · gpt-5" answers what
                        // the name alone cannot. Display only - the stored name is what
                        // a rename edits and what a reconnect restores.
                        text = AgentSessionTitles.withModel(session.title, session.model),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${stringResource(session.harness.labelRes)} · ${session.connectionName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = date,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                StatusBadge(text = stringResource(session.status.labelRes), color = statusColor)
            }
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (session.isLive) {
                    OutlinedButton(onClick = onOpen) {
                        Text(stringResource(R.string.agent_open))
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                } else {
                    OutlinedButton(onClick = onReconnect) {
                        Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.agent_reconnect))
                    }
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onRename) {
                    Icon(
                        Icons.Outlined.Edit,
                        contentDescription = stringResource(R.string.agent_rename),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Outlined.Delete,
                        contentDescription = stringResource(R.string.agent_delete),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(text: String, color: Color) {
    Row(
        modifier = Modifier
            .clip(MaterialTheme.shapes.small)
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(color),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = color,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
