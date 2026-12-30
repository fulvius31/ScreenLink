package com.sangiorgisrl.screenlink.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.data.ConnectionEntity
import com.sangiorgisrl.screenlink.i18n.UiText
import com.sangiorgisrl.screenlink.i18n.rememberResolved
import com.sangiorgisrl.screenlink.session.RecentSessions
import com.sangiorgisrl.screenlink.session.TerminalLaunchRules
import com.sangiorgisrl.screenlink.session.TerminalLaunchRules.Half
import com.sangiorgisrl.screenlink.ssh.ScreenSession
import com.sangiorgisrl.screenlink.ui.viewmodel.OverviewViewModel
import com.sangiorgisrl.screenlink.ui.viewmodel.TerminalViewModel

/**
 * What the probe found on the picked server, in the shape this panel renders.
 *
 * A mapping rather than the probe's own sealed type, so the panel does not depend on
 * which view model did the asking and the mapping itself is a JVM-testable function
 * ([probeOf]).
 */
internal sealed interface Probe {
    /** Nothing to show yet: no server picked, or the plain-shell half is open. */
    data object Idle : Probe

    data object Connecting : Probe
    data class Ready(val hasScreen: Boolean, val sessions: List<ScreenSession>, val busy: Boolean) : Probe
    data class Failed(val message: UiText) : Probe
}

/** The probe's state, as the panel needs it. Null (no probe running) is [Probe.Idle]. */
internal fun probeOf(state: OverviewViewModel.OverviewState?): Probe = when (state) {
    null -> Probe.Idle
    OverviewViewModel.OverviewState.Loading -> Probe.Connecting
    is OverviewViewModel.OverviewState.Error -> Probe.Failed(state.message)
    is OverviewViewModel.OverviewState.Connected -> Probe.Ready(
        hasScreen = state.hasScreen,
        sessions = state.sessions,
        busy = state.isBusy,
    )
}

/**
 * The launcher: start a session from here, instead of leaving the terminal screen to
 * find a server somewhere else.
 *
 * It exists because the terminal is a bottom-bar destination. A destination has to answer
 * a tap with something the user can act on, and this screen used to end itself when it
 * had no tabs to show - so pressing the tab bounced to Home. The two halves are the two
 * things a session here really is: a plain SSH shell, and a GNU Screen session that
 * survives being left. The recent rows sit on top because they are the common case - the
 * session the user opens every day, on the server they were last on.
 *
 * Nothing here opens a connection until the user asks for it: with no server picked the
 * Screen half says so rather than dialling whichever server happens to exist.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TerminalLaunchPanel(
    modifier: Modifier = Modifier,
    connections: List<ConnectionEntity>,
    launcher: TerminalViewModel.Launcher,
    recents: List<RecentSessions.RecentSession>,
    probe: Probe,
    picked: ConnectionEntity?,
    onPickConnection: (Long) -> Unit,
    onPickHalf: (Half) -> Unit,
    onOpenShell: () -> Unit,
    onAttach: (ScreenSession) -> Unit,
    onCreateSession: (String) -> Unit,
    onDetachSession: (ScreenSession) -> Unit,
    onKillSession: (ScreenSession) -> Unit,
    onRefreshProbe: () -> Unit,
    onRetryProbe: () -> Unit,
    onOpenRecent: (RecentSessions.RecentSession) -> Unit,
    onRemoveRecent: (RecentSessions.RecentSession) -> Unit,
    onAddConnection: () -> Unit,
    /** Non-null when tabs are already open: the panel is a detour, so it needs a way back. */
    onDone: (() -> Unit)?,
) {
    var newSessionName by remember { mutableStateOf("") }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(PaddingValues(horizontal = 20.dp, vertical = 16.dp)),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (onDone != null) {
            // The panel replaced the viewport, so it has to be exitable from inside:
            // there is no Up arrow on a bar destination, and the sessions behind are the
            // reason the panel is a detour rather than a new screen.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.terminal_new_session),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                TextButton(onClick = onDone) {
                    Text(stringResource(R.string.terminal_launch_done))
                }
            }
        }

        if (connections.isEmpty()) {
            NoServersCard(onAddConnection)
            RecentSessionsCard(recents, onOpenRecent, onRemoveRecent)
            return@Column
        }

        ServerPicker(connections = connections, picked = picked, onPick = onPickConnection)

        HalfChooser(half = launcher.half, onPick = onPickHalf)

        if (launcher.half == Half.Shell) {
            Text(
                text = stringResource(R.string.terminal_shell_help),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FilledTonalButton(
                onClick = onOpenShell,
                enabled = picked != null,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = MaterialTheme.shapes.medium,
            ) {
                Icon(Icons.Outlined.Terminal, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.overview_plain_shell))
            }
        } else {
            when (probe) {
                Probe.Idle -> Text(
                    text = stringResource(R.string.terminal_screen_pick_server_first),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Probe.Connecting -> ScreenProbeLoading(host = picked?.host)

                is Probe.Failed -> ScreenProbeError(
                    message = probe.message.rememberResolved(),
                    onRetry = onRetryProbe,
                )

                is Probe.Ready -> {
                    ScreenAvailability(
                        hasScreen = probe.hasScreen,
                        sessionCount = probe.sessions.size,
                        isBusy = probe.busy,
                        onRefresh = onRefreshProbe,
                    )
                    if (probe.hasScreen) {
                        NewScreenSessionRow(
                            name = newSessionName,
                            onNameChange = { newSessionName = it },
                            onCreate = { name ->
                                onCreateSession(name)
                                newSessionName = ""
                            },
                            enabled = !probe.busy,
                        )
                        if (probe.sessions.isEmpty()) {
                            NoScreenSessionsCard()
                        } else {
                            ScreenSessionRows(
                                sessions = probe.sessions,
                                enabled = !probe.busy,
                                onAttach = onAttach,
                                onDetach = onDetachSession,
                                onKill = onKillSession,
                            )
                        }
                    }
                }
            }
        }

        RecentSessionsCard(recents, onOpenRecent, onRemoveRecent)
    }
}

/**
 * A server, chosen here.
 *
 * Anchored on a read-only [OutlinedTextField] like the agent and Files
 * pickers: `menuAnchor` adds its own tap handler, which a Button/OutlinedButton
 * would fight (see MenuAnchorGuardTest), while a read-only field has none to
 * duplicate. The field also shows the picked server as its value, so a
 * selection is visible even after the menu closes.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ServerPicker(
    connections: List<ConnectionEntity>,
    picked: ConnectionEntity?,
    onPick: (Long) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = open,
        onExpandedChange = { open = it },
    ) {
        OutlinedTextField(
            value = picked?.let { "${it.displayName} · ${it.username}@${it.host}" }
                ?: stringResource(R.string.terminal_pick_server),
            onValueChange = {},
            readOnly = true,
            label = { Text(stringResource(R.string.terminal_pick_server)) },
            leadingIcon = {
                Icon(
                    Icons.Outlined.Dns,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = open) },
            singleLine = true,
            shape = MaterialTheme.shapes.large,
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
        ) {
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
                    leadingIcon = if (connection.id == picked?.id) {
                        { Icon(Icons.Outlined.Terminal, contentDescription = null) }
                    } else {
                        null
                    },
                    onClick = {
                        open = false
                        onPick(connection.id)
                    },
                )
            }
        }
    }
}

/** The two kinds of session, chosen before anything is dialled. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HalfChooser(half: Half, onPick: (Half) -> Unit) {
    val options = listOf(Half.Shell, Half.Screen)
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, option ->
            SegmentedButton(
                selected = half == option,
                onClick = { onPick(option) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                icon = {
                    Icon(
                        imageVector = if (option == Half.Shell) {
                            Icons.Outlined.Terminal
                        } else {
                            Icons.Outlined.History
                        },
                        contentDescription = null,
                    )
                },
            ) {
                Text(
                    text = stringResource(
                        if (option == Half.Shell) R.string.home_mode_shell else R.string.home_mode_screen,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * The sessions this device has opened before. One tap replays the row exactly: same
 * server, same mode, same session name - which is why the row carries its own connection
 * id instead of inheriting the one the panel is showing.
 */
@Composable
private fun RecentSessionsCard(
    recents: List<RecentSessions.RecentSession>,
    onOpen: (RecentSessions.RecentSession) -> Unit,
    onRemove: (RecentSessions.RecentSession) -> Unit,
) {
    if (recents.isEmpty()) return
    Text(
        text = stringResource(R.string.terminal_recent_sessions),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
    recents.forEach { row ->
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
            onClick = { onOpen(row) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Outlined.History,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = row.label,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    KindChip(TerminalLaunchRules.kindLabel(row.mode))
                }
                IconButton(onClick = { onRemove(row) }) {
                    Icon(
                        Icons.Outlined.Delete,
                        contentDescription = stringResource(R.string.terminal_remove_recent),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** What a session is: a plain shell, or a GNU Screen session. */
@Composable
private fun KindChip(@StringRes labelRes: Int) {
    Text(
        text = stringResource(labelRes),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(horizontal = 10.dp, vertical = 2.dp),
    )
}

/** Nothing to point at yet: the launcher cannot start anything without a server. */
@Composable
private fun NoServersCard(onAddConnection: () -> Unit) {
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
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.secondaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.Computer,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(36.dp),
                )
            }
            Spacer(Modifier.height(14.dp))
            Text(
                text = stringResource(R.string.home_empty_no_connections),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.terminal_needs_server),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = onAddConnection) {
                Text(stringResource(R.string.home_add_connection))
            }
        }
    }
}
