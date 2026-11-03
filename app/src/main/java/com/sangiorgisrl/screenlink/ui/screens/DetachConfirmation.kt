package com.sangiorgisrl.screenlink.ui.screens

import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.sangiorgisrl.screenlink.R

/**
 * The confirmation every Detach control asks before it acts.
 *
 * Detach is reachable from two places: the key on the in-app keyboard and the pause
 * button on a session row in the connection overview. Both have to promise the same
 * thing in the same words - the session SURVIVES (it keeps running on the server,
 * which is the whole point of GNU Screen) and only the view in front of the user
 * changes - so there is one dialog here rather than two hand-written ones that would
 * drift apart and tell a user who already confirmed one something slightly different.
 *
 * [bodyRes] carries the entry-point-specific detail: what closes, and where the way
 * back is from.
 *
 * [bodyArgs] fills the body's placeholders. The Overview names the session it is about
 * to let go of, because several sessions can be attached at once and the list can
 * reorder underneath the dialog; the keyboard needs nothing, since the terminal in
 * front of the user IS the thing being detached.
 *
 * The confirm button is primary rather than error-coloured on purpose. Detach is
 * reversible; red is reserved for the actions that are not (deleting a session, a
 * key, a connection), which is what makes the red mean something.
 */
@Composable
fun DetachConfirmation(
    @StringRes bodyRes: Int,
    vararg bodyArgs: Any,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.AutoMirrored.Outlined.Logout, contentDescription = null) },
        title = { Text(stringResource(R.string.detach_confirm_title)) },
        text = { Text(stringResource(bodyRes, *bodyArgs)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.detach_confirm_action))
            }
        },
        // Cancel is the DISMISS button, so M3 puts it on the leading edge and Detach on
        // the trailing one: the action that ends the terminal is never the default, and
        // back or a tap outside means exactly the same as Cancel.
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}
