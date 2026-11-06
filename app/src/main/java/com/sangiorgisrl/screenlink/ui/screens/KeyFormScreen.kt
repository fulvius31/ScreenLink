package com.sangiorgisrl.screenlink.ui.screens

import android.content.ClipData
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.i18n.rememberResolved
import com.sangiorgisrl.screenlink.ui.adaptive.AdaptiveContent
import com.sangiorgisrl.screenlink.ui.viewmodel.KeyFormViewModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KeyFormScreen(
    viewModel: KeyFormViewModel,
    onBack: () -> Unit,
    onSaved: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val copyFeedback = stringResource(R.string.keyform_copied)
    val copyScope = rememberCoroutineScope()

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(R.string.keyform_title), fontWeight = FontWeight.SemiBold)
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        // Fitted column for tablets / landscape (readable line length, centered).
        AdaptiveContent(
            modifier = Modifier.padding(padding),
            maxContentWidth = 640.dp,
        ) { _, contentModifier ->
            Column(
                modifier = contentModifier
                    .padding(horizontal = 20.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 24.dp),
            ) {
                OutlinedTextField(
                    value = state.name,
                    onValueChange = viewModel::updateName,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.keyform_field_name)) },
                    leadingIcon = { Icon(Icons.Outlined.Key, contentDescription = null) },
                    singleLine = true,
                    shape = MaterialTheme.shapes.large,
                )
                Spacer(Modifier.height(12.dp))

                // A key for users who do not have one on hand: generated on the device, so
                // no copy/paste from a laptop is needed. The name is filled in first because
                // it becomes the label on the public line that lands in `authorized_keys`.
                OutlinedButton(
                    onClick = viewModel::generate,
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    enabled = !state.generating && !state.isLoading,
                ) {
                    Icon(Icons.Outlined.AutoAwesome, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.keyform_generate), fontWeight = FontWeight.SemiBold)
                }
                Text(
                    text = stringResource(R.string.keyform_generate_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))

                state.generatedPublicKey?.let { publicKey ->
                    GeneratedPublicKeyCard(
                        publicKey = publicKey,
                        onCopied = {
                            copyScope.launch { snackbarHostState.showSnackbar(copyFeedback) }
                        },
                    )
                    Spacer(Modifier.height(12.dp))
                }

                OutlinedTextField(
                    value = state.privateKey,
                    onValueChange = viewModel::updatePrivateKey,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.keyform_field_private)) },
                    supportingText = {
                        Text(stringResource(R.string.keyform_private_help))
                    },
                    minLines = 8,
                    maxLines = 12,
                    shape = MaterialTheme.shapes.large,
                )
                Spacer(Modifier.height(12.dp))

                OutlinedTextField(
                    value = state.passphrase,
                    onValueChange = viewModel::updatePassphrase,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.keyform_field_passphrase)) },
                    // A pair generated on the device is written with no passphrase inside it,
                    // so a passphrase here would be stored, shown as "the key has one", and
                    // ignored by the library that loads the PEM. Saying so beats leaving a
                    // field that looks like it protects the key.
                    enabled = state.generatedPublicKey == null,
                    supportingText = {
                        if (state.generatedPublicKey != null) {
                            Text(stringResource(R.string.keyform_passphrase_generated))
                        }
                    },
                    leadingIcon = { Icon(Icons.Outlined.Lock, contentDescription = null) },
                    trailingIcon = {
                        IconButton(onClick = viewModel::togglePassphraseVisibility) {
                            Icon(
                                if (state.showPassphrase) Icons.Outlined.VisibilityOff
                                else Icons.Outlined.Visibility,
                                contentDescription = stringResource(R.string.keyform_toggle_passphrase),
                            )
                        }
                    },
                    visualTransformation = if (state.showPassphrase) VisualTransformation.None
                    else PasswordVisualTransformation(),
                    singleLine = true,
                    shape = MaterialTheme.shapes.large,
                )
                Spacer(Modifier.height(12.dp))

                OutlinedTextField(
                    value = state.publicKey,
                    onValueChange = viewModel::updatePublicKey,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.keyform_field_public)) },
                    supportingText = {
                        Text(stringResource(R.string.keyform_public_help))
                    },
                    minLines = 3,
                    maxLines = 6,
                    shape = MaterialTheme.shapes.large,
                )
                Spacer(Modifier.height(16.dp))

                state.error?.let { error ->
                    Text(
                        text = error.rememberResolved(),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(8.dp))
                }

                Button(
                    onClick = { viewModel.save { ok -> if (ok) onSaved() } },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    shape = MaterialTheme.shapes.medium,
                    // Saving while a generation is in flight would validate an empty key
                    // field and show a confusing error a few milliseconds before the key
                    // actually arrives.
                    enabled = !state.isLoading && !state.generating,
                ) {
                    if (state.isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.width(22.dp).height(22.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(Icons.Outlined.Save, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.keyform_save), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    if (state.confirmOverwrite) {
        // Generating overwrites both key fields, so it asks first: the PEM in the field may
        // be the only copy the user has of a key that still works.
        AlertDialog(
            onDismissRequest = viewModel::dismissGenerate,
            icon = { Icon(Icons.Outlined.AutoAwesome, contentDescription = null) },
            title = { Text(stringResource(R.string.keyform_overwrite_title)) },
            text = { Text(stringResource(R.string.keyform_overwrite_body)) },
            confirmButton = {
                TextButton(
                    onClick = viewModel::confirmGenerate,
                    // The dialog stays up while a generation is in flight (it is dismissed
                    // only when the answer is processed), so a second confirm would be a
                    // second generation replacing the first.
                    enabled = !state.generating,
                ) {
                    Text(
                        stringResource(R.string.keyform_generate),
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissGenerate) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

/**
 * The half of a generated pair that belongs on the server. Only the public key is ever
 * shown or copied here: the private PEM stays in the form field and then in the
 * Keystore-encrypted database, and nothing in this screen puts it on the clipboard.
 */
@Composable
private fun GeneratedPublicKeyCard(
    publicKey: String,
    onCopied: () -> Unit,
) {
    // The public half is the only thing this screen can put on the clipboard. The private
    // PEM stays in its field and then in the Keystore-encrypted database.
    val clipboard = LocalClipboard.current
    val copyLabel = stringResource(R.string.keyform_copy_public)
    val copyScope = rememberCoroutineScope()

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
        shape = MaterialTheme.shapes.large,
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.keyform_public_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.keyform_public_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Spacer(Modifier.height(10.dp))
            // Selectable as well as copyable: a long single line is easier to check by eye
            // when part of it can be highlighted.
            SelectionContainer {
                Text(
                    text = publicKey,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Spacer(Modifier.height(4.dp))
            TextButton(
                onClick = {
                    copyScope.launch {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(copyLabel, publicKey)))
                        onCopied()
                    }
                },
            ) {
                Icon(Icons.Outlined.ContentCopy, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.keyform_copy_public), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
