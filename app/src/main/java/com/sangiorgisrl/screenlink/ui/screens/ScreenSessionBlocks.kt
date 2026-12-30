package com.sangiorgisrl.screenlink.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.ssh.ScreenCommands
import com.sangiorgisrl.screenlink.ssh.ScreenSession

/**
 * The GNU Screen session surface: what the server has, how to get into it, and how to
 * make another one.
 *
 * Extracted rather than copied because two screens need it: the connection overview
 * (one server, already chosen) and the Terminal tab's launcher (server picked in place,
 * then the same list). Two hand-written copies of this drift in the only ways that
 * matter - which row asks before it detaches, which characters a session name accepts,
 * what the empty and no-GNU-Screen states promise - and each drift is invisible until a
 * tap does something different on the other screen.
 *
 * The state is deliberately plain values rather than a view model's sealed type: the
 * probe belongs to whoever owns the connection, this only renders what it found.
 */

/**
 * What a session-name field accepts, as one rule for every field that feeds `screen`.
 *
 * `screen` rejects anything outside this set, so typing it in and pressing Create would
 * produce a server-side error the user cannot act on; filtering while they type removes
 * that class of mistake instead of reporting it afterwards. The length cap is the same
 * one the field has always used.
 */
internal fun screenNameFilter(input: String): String =
    input.filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }.take(64)

/** True when [name] is something `screen` will take and Create may fire on. */
internal fun screenNameAccepted(name: String): Boolean =
    name.isNotBlank() && ScreenCommands.NAME_REGEX.matches(name)

/**
 * The availability row: either the server has no GNU Screen (and the plain shell is the
 * only honest offer left), or the session count plus the refresh that re-reads it.
 */
@Composable
internal fun ScreenAvailability(
    hasScreen: Boolean,
    sessionCount: Int,
    isBusy: Boolean,
    onRefresh: () -> Unit,
) {
    if (!hasScreen) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    text = stringResource(R.string.overview_screen_missing),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.overview_screen_missing_help),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.overview_sessions_title, sessionCount),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        TextButton(onClick = onRefresh, enabled = !isBusy) {
            if (isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(8.dp))
            }
            Icon(Icons.Outlined.Refresh, contentDescription = null)
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.action_refresh))
        }
    }
}

/** The name field plus Create, for the session that does not exist yet. */
@Composable
internal fun NewScreenSessionRow(
    name: String,
    onNameChange: (String) -> Unit,
    onCreate: (String) -> Unit,
    enabled: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = { input -> onNameChange(screenNameFilter(input)) },
            modifier = Modifier.weight(1f),
            label = { Text(stringResource(R.string.overview_new_session_name)) },
            singleLine = true,
            shape = MaterialTheme.shapes.large,
            enabled = enabled,
        )
        FilledTonalButton(
            onClick = {
                if (screenNameAccepted(name)) {
                    onCreate(name)
                    onNameChange("")
                }
            },
            enabled = screenNameAccepted(name) && enabled,
            shape = MaterialTheme.shapes.medium,
        ) {
            Icon(Icons.Outlined.Add, contentDescription = null)
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.overview_create))
        }
    }
}

/** GNU Screen is there and nothing is running: the list's own empty state. */
@Composable
internal fun NoScreenSessionsCard() {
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
                Icons.Outlined.Terminal,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(40.dp),
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.overview_no_sessions),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.overview_no_sessions_help),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * The probe's own waiting state, shared so the overview and the launcher say the same
 * thing while the tunnel is being dialled.
 */
@Composable
internal fun ScreenProbeLoading(host: String?) {
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(vertical = 28.dp),
        ) {
            CircularProgressIndicator()
            Spacer(Modifier.height(16.dp))
            Text(
                text = host?.let { stringResource(R.string.overview_connecting, it) }
                    ?: stringResource(R.string.overview_connecting_unknown),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * The probe failing. Named as a connection problem, with the server's own reason under
 * it and a retry: a refused password, an unreachable port and a host-key change all look
 * like this from here, and the sentence is the only thing that tells them apart.
 */
@Composable
internal fun ScreenProbeError(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = Icons.Outlined.CloudOff,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(48.dp),
        )
        Spacer(Modifier.height(14.dp))
        Text(
            text = stringResource(R.string.overview_could_not_connect),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        Button(onClick = onRetry) {
            Icon(Icons.Outlined.Refresh, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.action_retry))
        }
    }
}

/**
 * The session rows, and the two questions they have to ask first.
 *
 * The confirmation state lives here rather than in the caller on purpose: Delete and
 * Detach are guarded at the CONTROL (the row hands the session to the dialog, it never
 * fires the action), and a caller that has to remember to raise the dialog is a caller
 * that will forget. The session is held whole, not just its socket: both bodies name it,
 * because several sessions can be attached at once and a refresh re-orders the list
 * underneath the open dialog.
 */
@Composable
internal fun ScreenSessionRows(
    sessions: List<ScreenSession>,
    enabled: Boolean,
    onAttach: (ScreenSession) -> Unit,
    onDetach: (ScreenSession) -> Unit,
    onKill: (ScreenSession) -> Unit,
) {
    var sessionToDelete by remember { mutableStateOf<ScreenSession?>(null) }
    var sessionToDetach by remember { mutableStateOf<ScreenSession?>(null) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        sessions.forEach { session ->
            // The row hands the session to the question; it never runs the action.
            ScreenSessionRow(
                session = session,
                enabled = enabled,
                onAttach = { onAttach(session) },
                onDetach = { sessionToDetach = session },
                onKill = { sessionToDelete = session },
            )
        }
    }

    sessionToDelete?.let { session ->
        AlertDialog(
            onDismissRequest = { sessionToDelete = null },
            icon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
            title = { Text(stringResource(R.string.overview_delete_session_title)) },
            text = {
                Text(stringResource(R.string.overview_delete_session_body, session.name, session.socket))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onKill(session)
                        sessionToDelete = null
                    },
                ) {
                    Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { sessionToDelete = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    // The same dialog the keyboard key shows (see [DetachConfirmation]). Only the body
    // differs: the user is on the row list rather than reading a terminal, the action
    // lets go of a display of that session (measured: one display, and with several
    // attached not a caller-chosen one - see ScreenCommands.detachSessionCommand), and
    // the way back is the play button of its own row. A terminal TAB of that session can
    // still be open behind this list, and it drops to "finished" like any other display.
    sessionToDetach?.let { session ->
        DetachConfirmation(
            bodyRes = R.string.detach_confirm_body_overview,
            // arrayOf(...) rather than a bare value: Kotlin forbids assigning a single
            // element to a vararg in named form, and the label is worth keeping because
            // the call also names the two callbacks.
            bodyArgs = arrayOf(session.name),
            onConfirm = {
                onDetach(session)
                sessionToDetach = null
            },
            onDismiss = { sessionToDetach = null },
        )
    }
}

@Composable
private fun ScreenSessionRow(
    session: ScreenSession,
    enabled: Boolean,
    onAttach: () -> Unit,
    onDetach: () -> Unit,
    onKill: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = session.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.width(10.dp))
                    ScreenStateBadge(state = session.state)
                }
                Text(
                    text = stringResource(R.string.overview_socket, session.socket),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            if (session.state == "Attached") {
                FilledTonalIconButton(onClick = onDetach, enabled = enabled) {
                    Icon(
                        Icons.Outlined.Pause,
                        contentDescription = stringResource(R.string.overview_detach),
                    )
                }
            }
            FilledTonalIconButton(onClick = onAttach, enabled = enabled) {
                Icon(
                    Icons.Outlined.PlayArrow,
                    contentDescription = stringResource(R.string.overview_attach),
                )
            }
            FilledTonalIconButton(onClick = onKill, enabled = enabled) {
                Icon(
                    Icons.Outlined.Delete,
                    contentDescription = stringResource(R.string.action_delete),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun ScreenStateBadge(state: String) {
    val (container, content) = when (state) {
        "Attached" -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        "Detached" -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
    }
    // The raw value comes from the server's `screen -ls` output, so it is compared
    // untranslated and only the label is localized (anything unexpected is shown as-is).
    val label = when (state) {
        "Attached" -> stringResource(R.string.state_attached)
        "Detached" -> stringResource(R.string.state_detached)
        else -> state
    }
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(container)
            .padding(horizontal = 10.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = content,
        )
    }
}
