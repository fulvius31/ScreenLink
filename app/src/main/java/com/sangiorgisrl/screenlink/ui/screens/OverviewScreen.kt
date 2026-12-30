package com.sangiorgisrl.screenlink.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.CallMade
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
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
import com.sangiorgisrl.screenlink.data.ConnectionEntity
import com.sangiorgisrl.screenlink.i18n.rememberResolved
import com.sangiorgisrl.screenlink.i18n.resolve
import com.sangiorgisrl.screenlink.ssh.ScreenCommands
import com.sangiorgisrl.screenlink.ssh.ScreenSession
import com.sangiorgisrl.screenlink.ui.adaptive.AdaptiveContent
import com.sangiorgisrl.screenlink.ui.viewmodel.OverviewViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OverviewScreen(
    viewModel: OverviewViewModel,
    onBack: () -> Unit,
    onOpenTerminal: (mode: String, session: String?) -> Unit,
    onEdit: () -> Unit,
    /** Open the file-transfer ("scp") screen pre-set to this connection. */
    onOpenFiles: () -> Unit,
    /** Open the native AI-agent hub pre-set to this connection. */
    onOpenAgents: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val connection by viewModel.connection.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val resources = LocalResources.current

    LaunchedEffect(Unit) {
        for (message in viewModel.snackbar) {
            // Resolved here, not in the view model: the message was produced on an IO
            // thread and may be shown after the user switched language.
            snackbarHostState.showSnackbar(message.resolve(resources))
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = connection?.displayName
                                ?: stringResource(R.string.overview_connection),
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        connection?.let {
                            Text(
                                text = "${it.username}@${it.host}:${it.port}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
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
                    IconButton(onClick = onEdit) {
                        Icon(
                            Icons.Outlined.Edit,
                            contentDescription = stringResource(R.string.overview_edit_connection),
                        )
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
        val openTerminal: (String, String?) -> Unit = { mode, session ->
            // Don't keep this overview tunnel alive while the terminal opens its own.
            viewModel.releaseSshSession()
            onOpenTerminal(mode, session)
        }
        // Fitted column: on tablets / landscape the session cards stay at a
        // comfortable reading width, centered, instead of stretching edge to edge.
        AdaptiveContent(modifier = Modifier.padding(padding)) { _, contentModifier ->
            OverviewContent(
                modifier = contentModifier,
                state = state,
                connection = connection,
                onRetry = viewModel::retry,
                onRefresh = viewModel::refresh,
                onCreateSession = viewModel::createSession,
                onKillSession = viewModel::killSession,
                onDetachSession = viewModel::detachSession,
                onOpenTerminal = openTerminal,
                onOpenFiles = onOpenFiles,
                onOpenAgents = onOpenAgents,
            )
        }
    }
}

@Composable
private fun OverviewContent(
    modifier: Modifier,
    state: OverviewViewModel.OverviewState,
    connection: ConnectionEntity?,
    onRetry: () -> Unit,
    onRefresh: () -> Unit,
    onCreateSession: (String) -> Unit,
    onKillSession: (ScreenSession) -> Unit,
    onDetachSession: (ScreenSession) -> Unit,
    onOpenTerminal: (mode: String, session: String?) -> Unit,
    onOpenFiles: () -> Unit,
    onOpenAgents: () -> Unit,
) {
    when (state) {
        OverviewViewModel.OverviewState.Loading -> {
            Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                ScreenProbeLoading(host = connection?.host)
            }
        }

        is OverviewViewModel.OverviewState.Error -> {
            Column(
                modifier = modifier.padding(20.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                ScreenProbeError(message = state.message.rememberResolved(), onRetry = onRetry)
            }
        }

        is OverviewViewModel.OverviewState.Connected -> {
            ConnectedContent(
                modifier = modifier,
                state = state,
                connection = connection,
                onRefresh = onRefresh,
                onCreateSession = onCreateSession,
                onKillSession = onKillSession,
                onDetachSession = onDetachSession,
                onOpenTerminal = onOpenTerminal,
                onOpenFiles = onOpenFiles,
                onOpenAgents = onOpenAgents,
            )
        }
    }
}

@Composable
private fun ConnectedContent(
    modifier: Modifier,
    state: OverviewViewModel.OverviewState.Connected,
    connection: ConnectionEntity?,
    onRefresh: () -> Unit,
    onCreateSession: (String) -> Unit,
    onKillSession: (ScreenSession) -> Unit,
    onDetachSession: (ScreenSession) -> Unit,
    onOpenTerminal: (mode: String, session: String?) -> Unit,
    onOpenFiles: () -> Unit,
    onOpenAgents: () -> Unit,
) {
    // The session-name field is this screen's own state: what the user typed is not a
    // fact about the server, and the shared row is stateless so the same field can sit
    // on the Terminal tab without carrying text over from here.
    var newSessionName by remember { mutableStateOf("") }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // --- Server card ------------------------------------------------------
        item(key = "server") {
            ServerCard(connection = connection, fingerprint = state.fingerprint, isBusy = state.isBusy)
        }

        // --- Default session / quick attach -----------------------------------
        connection?.screenSessionName?.let { defaultName ->
            item(key = "default") {
                Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                    onClick = { onOpenTerminal("create", defaultName) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Outlined.Terminal,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(16.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.overview_open_named, defaultName),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = stringResource(R.string.overview_open_default_help),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        FilledTonalIconButton(onClick = { onOpenTerminal("create", defaultName) }) {
                            Icon(
                                Icons.AutoMirrored.Outlined.CallMade,
                                contentDescription = stringResource(R.string.overview_open),
                            )
                        }
                    }
                }
            }
        }

        // --- screen availability ----------------------------------------------
        item(key = "screen-status") {
            ScreenAvailability(
                hasScreen = state.hasScreen,
                sessionCount = state.sessions.size,
                isBusy = state.isBusy,
                onRefresh = onRefresh,
            )
        }

        // --- New session ------------------------------------------------------
        if (state.hasScreen) {
            item(key = "new") {
                NewScreenSessionRow(
                    name = newSessionName,
                    onNameChange = { newSessionName = it },
                    onCreate = onCreateSession,
                    enabled = !state.isBusy,
                )
            }
        }

        // --- Session rows -----------------------------------------------------
        if (state.hasScreen && state.sessions.isEmpty()) {
            item(key = "no-sessions") { NoScreenSessionsCard() }
        }

        if (state.hasScreen) {
            item(key = "sessions") {
                // Attach is this screen's own hand-off: it releases the overview's
                // tunnel before the terminal opens its own. Detach and Delete stay
                // behind the shared block's confirmations.
                ScreenSessionRows(
                    sessions = state.sessions,
                    enabled = !state.isBusy,
                    onAttach = { session -> onOpenTerminal("attach", session.socket) },
                    onDetach = onDetachSession,
                    onKill = onKillSession,
                )
            }
        }

        // --- Plain shell ------------------------------------------------------
        item(key = "plain-shell") {
            OutlinedButton(
                onClick = { onOpenTerminal("shell", null) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = MaterialTheme.shapes.medium,
            ) {
                Icon(Icons.Outlined.Code, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.overview_plain_shell))
            }
        }

        // --- File transfer -----------------------------------------------------
        // Same connection, same pinned host key: copying files is offered right
        // where the server is already proven reachable.
        item(key = "files") {
            OutlinedButton(
                onClick = onOpenFiles,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = MaterialTheme.shapes.medium,
            ) {
                Icon(Icons.Outlined.FolderOpen, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.overview_files))
            }
        }

        // --- Native AI agents -------------------------------------------------
        item(key = "agents") {
            OutlinedButton(
                onClick = onOpenAgents,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = MaterialTheme.shapes.medium,
            ) {
                Icon(Icons.Outlined.SmartToy, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.overview_agents))
            }
        }
    }
}

@Composable
private fun ServerCard(
    connection: ConnectionEntity?,
    fingerprint: String?,
    isBusy: Boolean,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh), modifier = Modifier.fillMaxWidth()) {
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
                        Icons.Outlined.Dns,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = connection?.host ?: "",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.overview_ssh_port, connection?.port ?: 22),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (isBusy) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }
            fingerprint?.let { fp ->
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Outlined.Security,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = fp,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
