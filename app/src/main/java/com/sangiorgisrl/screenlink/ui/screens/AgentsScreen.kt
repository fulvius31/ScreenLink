package com.sangiorgisrl.screenlink.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import com.sangiorgisrl.screenlink.agent.AgentSession
import com.sangiorgisrl.screenlink.agent.AgentSessionStatus
import com.sangiorgisrl.screenlink.agent.AgentSessionTitles
import com.sangiorgisrl.screenlink.i18n.resolve
import com.sangiorgisrl.screenlink.ui.adaptive.AdaptiveContent
import com.sangiorgisrl.screenlink.ui.theme.statusColors
import com.sangiorgisrl.screenlink.ui.viewmodel.AgentsViewModel
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * The AI agents tab: the sessions this device has run, on every server, newest
 * first - each one openable, reconnectable, renameable and deletable.
 *
 * The three harnesses are integrated through their machine protocols, so no screen
 * here ever opens a terminal. What used to be here was the *creation* flow with
 * the list at the bottom of it: server, availability check, setup fields, one card
 * per harness, and only then the sessions - which also meant the list was hidden
 * until a server had been picked. Creating a session happens once; coming back to
 * one happens constantly, so the list is the screen now and the **New session**
 * button opens a screen of its own.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentsScreen(
    viewModel: AgentsViewModel,
    onAddConnection: () -> Unit,
    onOpenSession: (String) -> Unit,
    onNewSession: () -> Unit,
) {
    val connections by viewModel.connections.collectAsStateWithLifecycle()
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
                            // The list is no longer scoped to one server, so the
                            // subtitle has to say so: a session from another machine
                            // appearing here is otherwise read as a mistake.
                            text = stringResource(R.string.agent_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                // No Up arrow: this is one of the four destinations the bottom bar keeps
                // on screen, and a top-level destination has no parent to go up to. The
                // arrow promised a hierarchy that does not exist, and duplicated the bar.
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = { NewAgentSessionFab(onClick = onNewSession) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        AdaptiveContent(modifier = Modifier.padding(padding)) { _, contentModifier ->
            LazyColumn(
                modifier = contentModifier,
                // Bottom room for the floating start button, which would otherwise
                // cover the newest session - the one row the user is looking for.
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (connections.isEmpty()) {
                    item(key = "no-connections") {
                        AddFirstConnectionCard(onAddConnection = onAddConnection)
                    }
                } else if (sessions.isEmpty()) {
                    item(key = "no-sessions") { NoSessionsCard() }
                } else {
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
}

/** The empty tab: the point is the button, so the card says where to look. */
@Composable
private fun NoSessionsCard() {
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

@Composable
/**
 * Both agent screens are empty until a server exists, so both show this one card -
 * named apart from the Files screen's own, which asks the same thing in different
 * words and with a different layout.
 */
internal fun AddFirstConnectionCard(onAddConnection: () -> Unit) {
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
                    Spacer(Modifier.height(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // The machine as a chip. The list spans every server now, so
                        // a row that does not say where the session ran reads as
                        // belonging to the machine the user is already looking at -
                        // and Reconnect reaches that other server.
                        MachineChip(name = session.connectionName)
                        Text(
                            text = "${stringResource(session.harness.labelRes)} · $date",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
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

/**
 * Which server a session belongs to. Deliberately a chip and not part of the
 * sentence above it: the answer is scanned, not read, and the same shape is used
 * for the status so a row's two facts line up.
 */
@Composable
private fun MachineChip(name: String) {
    Row(
        modifier = Modifier
            // The cap has to be on the chip itself. Its own text carries
            // weight(1f, fill = false), which only bounds text *inside* this Row: the
            // chip as a whole is unweighted in the parent row, so a long host name
            // would take the row and leave the harness/date text with nothing, which is
            // the opposite of what that inner weight looks like it does.
            .widthIn(max = 150.dp)
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Outlined.Dns,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(14.dp),
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = name,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // A long host name must not push the harness/date text off the row.
            modifier = Modifier.weight(1f, fill = false),
        )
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
