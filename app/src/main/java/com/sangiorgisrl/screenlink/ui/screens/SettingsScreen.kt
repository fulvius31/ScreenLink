package com.sangiorgisrl.screenlink.ui.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.export.ConnectionImportException
import com.sangiorgisrl.screenlink.export.ExportDecryptException
import com.sangiorgisrl.screenlink.export.ImportFileProblem
import com.sangiorgisrl.screenlink.export.ImportSummary
import com.sangiorgisrl.screenlink.security.SecretDecryptionException
import com.sangiorgisrl.screenlink.settings.ThemeMode
import com.sangiorgisrl.screenlink.settings.VpnSafeMode
import com.sangiorgisrl.screenlink.ui.adaptive.AdaptiveContent
import com.sangiorgisrl.screenlink.ui.terminal.DefaultTerminalViewClient
import com.sangiorgisrl.screenlink.ui.viewmodel.PreparedExport
import com.sangiorgisrl.screenlink.ui.viewmodel.SettingsViewModel
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Where the export flow currently is. This is deliberately Compose-local state:
 * the flow is a short-lived interaction (pick a mode, maybe a passphrase, pick
 * a destination) and nothing in it is worth surviving a process death.
 */
private sealed interface ExportStage {
    data object Idle : ExportStage
    data object ChooseMode : ExportStage
    data object EnterPassphrase : ExportStage
    data class Deliver(val export: PreparedExport) : ExportStage
}

/** Minimum passphrase length for an export; the file is only as strong as this. */
private const val EXPORT_PASSPHRASE_MIN = 8

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onOpenAbout: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // --- export flow state -------------------------------------------------
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var exportStage by remember { mutableStateOf<ExportStage>(ExportStage.Idle) }
    var buildingExport by remember { mutableStateOf(false) }
    var preparedForSave by remember { mutableStateOf<PreparedExport?>(null) }

    fun startExportBuild(encrypted: Boolean, passphrase: CharArray?) {
        buildingExport = true
        scope.launch {
            val result = viewModel.buildExport(encrypted, passphrase)
            buildingExport = false
            result
                .onSuccess { bytes ->
                    exportStage = ExportStage.Deliver(PreparedExport(encrypted, bytes))
                }
                .onFailure { failure ->
                    snackbarHostState.showSnackbar(
                        context.getString(
                            if (failure is SecretDecryptionException) {
                                R.string.export_secrets_unreadable
                            } else {
                                R.string.export_build_failed
                            },
                        ),
                    )
                }
        }
    }

    fun shareStagedExport(export: PreparedExport) {
        scope.launch {
            val staged = runCatching { viewModel.stageExportForSharing(export) }.getOrNull()
            if (staged == null) {
                snackbarHostState.showSnackbar(context.getString(R.string.export_share_failed))
                return@launch
            }
            val uri = runCatching {
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    staged,
                )
            }.getOrNull()
            if (uri == null) {
                runCatching { staged.parentFile?.deleteRecursively() }
                snackbarHostState.showSnackbar(context.getString(R.string.export_share_failed))
                return@launch
            }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val launched = runCatching {
                context.startActivity(
                    Intent.createChooser(intent, context.getString(R.string.export_share_chooser)),
                )
            }.isSuccess
            if (!launched) {
                runCatching { staged.parentFile?.deleteRecursively() }
                snackbarHostState.showSnackbar(context.getString(R.string.export_share_failed))
                return@launch
            }
            // Do not delete on ON_RESUME: a share target may still read its URI,
            // and the chooser result says nothing about when the read finished.
            viewModel.scheduleStagedExportCleanup(staged)
        }
    }

    val createDocumentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val export = preparedForSave
        preparedForSave = null
        if (uri != null && export != null) {
            scope.launch {
                viewModel.saveExportTo(uri, export)
                    .onSuccess {
                        snackbarHostState.showSnackbar(context.getString(R.string.export_saved))
                    }
                    .onFailure {
                        snackbarHostState.showSnackbar(context.getString(R.string.export_write_failed))
                    }
            }
        }
    }

    // --- import flow state ---------------------------------------------------
    // Non-null while the passphrase dialog is open for an encrypted file.
    var pendingImportUri by remember { mutableStateOf<Uri?>(null) }
    var importing by remember { mutableStateOf(false) }

    fun importFailureMessage(failure: Throwable): Int = when {
        failure is ConnectionImportException -> when (failure.problem) {
            ImportFileProblem.NOT_A_SCREENLINK_FILE -> R.string.import_failed_not_screenlink
            ImportFileProblem.UNSUPPORTED_VERSION -> R.string.import_failed_version
            ImportFileProblem.MALFORMED -> R.string.import_failed_malformed
            ImportFileProblem.TOO_LARGE -> R.string.import_failed_too_large
        }
        failure is ExportDecryptException -> R.string.import_passphrase_wrong
        else -> R.string.import_failed_read
    }

    // Plain Context code, not a composable: plurals need getQuantityString
    // from Resources here, and stringResource() is unavailable outside @Composable.
    @SuppressLint("LocalContextResourcesRead")
    fun showImportSummary(summary: ImportSummary) {
        val totalImported = summary.connectionsImported + summary.keysImported
        val message = if (totalImported == 0) {
            context.getString(R.string.import_result_nothing_new)
        } else {
            val resources = context.resources
            val connections = resources.getQuantityString(
                R.plurals.import_connections, summary.connectionsImported, summary.connectionsImported,
            )
            val keys = resources.getQuantityString(
                R.plurals.import_keys, summary.keysImported, summary.keysImported,
            )
            val base = context.getString(R.string.import_result_summary, connections, keys)
            if (summary.connectionsSkipped > 0) {
                base + resources.getQuantityString(
                    R.plurals.import_result_skipped, summary.connectionsSkipped, summary.connectionsSkipped,
                )
            } else {
                base
            }
        }
        scope.launch { snackbarHostState.showSnackbar(message) }
    }

    val openDocumentLauncher = rememberLauncherForActivityResult(
        // Any file type: the export is JSON, but the picker should not hide a
        // file the user renamed or that arrived with a different mime type.
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                importing = true
                val result = viewModel.importFromUri(uri, null)
                importing = false
                result
                    .onSuccess { outcome ->
                        when (outcome) {
                            is SettingsViewModel.ImportOutcome.Success ->
                                showImportSummary(outcome.summary)
                            SettingsViewModel.ImportOutcome.NeedsPassphrase ->
                                pendingImportUri = uri
                        }
                    }
                    .onFailure { failure ->
                        snackbarHostState.showSnackbar(
                            context.getString(importFailureMessage(failure)),
                        )
                    }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(R.string.settings_title), fontWeight = FontWeight.SemiBold)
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
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        // Fitted column: on tablets / landscape the settings rows are centered at a
        // readable width instead of stretching across the whole window.
        AdaptiveContent(modifier = Modifier.padding(padding)) { _, contentModifier ->
            Column(
                modifier = contentModifier
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
            ) {
                SectionTitle(stringResource(R.string.settings_appearance_title))
                Text(
                    text = stringResource(R.string.settings_theme_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                ChoiceOption(
                    selected = state.themeMode == ThemeMode.SYSTEM,
                    title = stringResource(R.string.settings_theme_system),
                    detail = stringResource(R.string.settings_theme_system_detail),
                    onSelect = { viewModel.setThemeMode(ThemeMode.SYSTEM) },
                )
                ChoiceOption(
                    selected = state.themeMode == ThemeMode.LIGHT,
                    title = stringResource(R.string.settings_theme_light),
                    detail = stringResource(R.string.settings_theme_light_detail),
                    onSelect = { viewModel.setThemeMode(ThemeMode.LIGHT) },
                )
                ChoiceOption(
                    selected = state.themeMode == ThemeMode.DARK,
                    title = stringResource(R.string.settings_theme_dark),
                    detail = stringResource(R.string.settings_theme_dark_detail),
                    onSelect = { viewModel.setThemeMode(ThemeMode.DARK) },
                )

                SectionDivider()

                SectionTitle(stringResource(R.string.settings_terminal_title))
                Text(
                    text = stringResource(R.string.settings_terminal_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                TerminalSizeRow(
                    sizeSp = state.terminalFontSizeSp,
                    onChange = viewModel::setTerminalFontSizeSp,
                )

                SectionDivider()

                SectionTitle(stringResource(R.string.settings_vpn_safe_title))
                Text(
                    text = stringResource(R.string.settings_vpn_safe_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))

                ChoiceOption(
                    selected = state.vpnSafeMode == VpnSafeMode.AUTO,
                    title = stringResource(R.string.settings_vpn_safe_auto),
                    detail = stringResource(R.string.settings_vpn_safe_auto_detail),
                    onSelect = { viewModel.setVpnSafeMode(VpnSafeMode.AUTO) },
                )
                ChoiceOption(
                    selected = state.vpnSafeMode == VpnSafeMode.ALWAYS,
                    title = stringResource(R.string.settings_vpn_safe_always),
                    detail = stringResource(R.string.settings_vpn_safe_always_detail),
                    onSelect = { viewModel.setVpnSafeMode(VpnSafeMode.ALWAYS) },
                )
                ChoiceOption(
                    selected = state.vpnSafeMode == VpnSafeMode.NEVER,
                    title = stringResource(R.string.settings_vpn_safe_never),
                    detail = stringResource(R.string.settings_vpn_safe_never_detail),
                    onSelect = { viewModel.setVpnSafeMode(VpnSafeMode.NEVER) },
                )

                Spacer(Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_post_quantum_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.settings_post_quantum_summary),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(16.dp))
                    Switch(
                        checked = state.postQuantumOnWifi,
                        onCheckedChange = viewModel::setPostQuantumOnWifi,
                    )
                }

                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.settings_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                SectionDivider()

                SectionTitle(stringResource(R.string.settings_export_title))
                Text(
                    text = stringResource(R.string.settings_export_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            if (viewModel.connectionCount() == 0) {
                                snackbarHostState.showSnackbar(
                                    context.getString(R.string.export_none_saved),
                                )
                            } else {
                                exportStage = ExportStage.ChooseMode
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Outlined.Download, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_export_button))
                }

                SectionDivider()

                SectionTitle(stringResource(R.string.settings_import_title))
                Text(
                    text = stringResource(R.string.settings_import_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = { openDocumentLauncher.launch(arrayOf("*/*")) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Outlined.FileOpen, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_import_button))
                }

                SectionDivider()

                SectionTitle(stringResource(R.string.settings_diagnostics_title))
                Text(
                    text = stringResource(R.string.settings_diagnostics_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.hasRecordedCrash) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Outlined.BugReport,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.settings_diagnostics_crash),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = viewModel::clearCrashLog) {
                            Icon(Icons.Outlined.DeleteSweep, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.settings_diagnostics_clear))
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = {
                        val report = viewModel.diagnosticsReport()
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.diagnostics_subject))
                            putExtra(Intent.EXTRA_TEXT, report)
                        }
                        runCatching {
                            context.startActivity(
                                Intent.createChooser(
                                    intent,
                                    context.getString(R.string.diagnostics_chooser),
                                ),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Outlined.Upload, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_diagnostics_send))
                }

                SectionDivider()

                SectionTitle(stringResource(R.string.settings_about_title))
                Text(
                    text = stringResource(R.string.settings_about_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = onOpenAbout,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Outlined.Info, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_about_open))
                }
            }
        }
    }

    // --- export dialogs ------------------------------------------------------

    if (exportStage == ExportStage.ChooseMode) {
        AlertDialog(
            onDismissRequest = { exportStage = ExportStage.Idle },
            title = { Text(stringResource(R.string.export_mode_title)) },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.export_mode_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    ChoiceOption(
                        selected = false,
                        title = stringResource(R.string.export_mode_plain_title),
                        detail = stringResource(R.string.export_mode_plain_detail),
                        onSelect = {
                            exportStage = ExportStage.Idle
                            startExportBuild(encrypted = false, passphrase = null)
                        },
                    )
                    ChoiceOption(
                        selected = false,
                        title = stringResource(R.string.export_mode_encrypted_title),
                        detail = stringResource(R.string.export_mode_encrypted_detail),
                        onSelect = { exportStage = ExportStage.EnterPassphrase },
                    )
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { exportStage = ExportStage.Idle }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (exportStage == ExportStage.EnterPassphrase) {
        // remember() lives inside the branch: closing the dialog discards the
        // passphrase instead of keeping it alive for the next export.
        var passphrase by remember { mutableStateOf("") }
        var confirmation by remember { mutableStateOf("") }
        var errorRes by remember { mutableStateOf<Int?>(null) }
        AlertDialog(
            onDismissRequest = { exportStage = ExportStage.Idle },
            title = { Text(stringResource(R.string.export_passphrase_title)) },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.export_passphrase_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = {
                            passphrase = it
                            errorRes = null
                        },
                        label = { Text(stringResource(R.string.export_passphrase_field)) },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = confirmation,
                        onValueChange = {
                            confirmation = it
                            errorRes = null
                        },
                        label = { Text(stringResource(R.string.export_passphrase_confirm)) },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        isError = errorRes != null,
                        supportingText = errorRes?.let { res ->
                            { Text(stringResource(res)) }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        errorRes = when {
                            passphrase.length < EXPORT_PASSPHRASE_MIN ->
                                R.string.export_passphrase_too_short
                            passphrase != confirmation ->
                                R.string.export_passphrase_mismatch
                            else -> null
                        }
                        if (errorRes == null) {
                            val chars = passphrase.toCharArray()
                            exportStage = ExportStage.Idle
                            startExportBuild(encrypted = true, passphrase = chars)
                        }
                    },
                ) {
                    Text(stringResource(R.string.action_export))
                }
            },
            dismissButton = {
                TextButton(onClick = { exportStage = ExportStage.Idle }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (buildingExport) {
        // The build is a keystroke away from done (the encrypted kind adds one
        // PBKDF2 derivation); a modal progress beats a frozen-looking screen.
        AlertDialog(
            onDismissRequest = { /* the build is in flight; wait for it */ },
            text = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(vertical = 8.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(16.dp))
                    Text(stringResource(R.string.export_preparing))
                }
            },
            confirmButton = {},
        )
    }

    if (exportStage is ExportStage.Deliver) {
        val export = (exportStage as ExportStage.Deliver).export
        AlertDialog(
            onDismissRequest = { exportStage = ExportStage.Idle },
            title = { Text(stringResource(R.string.export_delivery_title)) },
            text = { Text(stringResource(R.string.export_delivery_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        preparedForSave = export
                        createDocumentLauncher.launch(viewModel.exportFileName())
                        exportStage = ExportStage.Idle
                    },
                ) {
                    Text(stringResource(R.string.export_delivery_save))
                }
            },
            dismissButton = {
                Row {
                    TextButton(
                        onClick = {
                            exportStage = ExportStage.Idle
                            shareStagedExport(export)
                        },
                    ) {
                        Text(stringResource(R.string.export_delivery_share))
                    }
                    TextButton(onClick = { exportStage = ExportStage.Idle }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            },
        )
    }

    // --- import dialogs ------------------------------------------------------

    if (importing) {
        // An encrypted file adds one PBKDF2 derivation before the database
        // writes; a modal progress beats a frozen-looking screen.
        AlertDialog(
            onDismissRequest = { /* the import is in flight; wait for it */ },
            text = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(vertical = 8.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(16.dp))
                    Text(stringResource(R.string.import_preparing))
                }
            },
            confirmButton = {},
        )
    }

    pendingImportUri?.let { uri ->
        // remember() lives inside the branch: closing the dialog discards the
        // passphrase instead of keeping it alive for the next file.
        var passphrase by remember { mutableStateOf("") }
        var errorRes by remember { mutableStateOf<Int?>(null) }
        AlertDialog(
            onDismissRequest = { pendingImportUri = null },
            title = { Text(stringResource(R.string.import_passphrase_title)) },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.import_passphrase_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = {
                            passphrase = it
                            errorRes = null
                        },
                        label = { Text(stringResource(R.string.import_passphrase_field)) },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        isError = errorRes != null,
                        supportingText = errorRes?.let { res ->
                            { Text(stringResource(res)) }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val chars = passphrase.toCharArray()
                        scope.launch {
                            importing = true
                            val result = viewModel.importFromUri(uri, chars)
                            importing = false
                            result
                                .onSuccess { outcome ->
                                    when (outcome) {
                                        is SettingsViewModel.ImportOutcome.Success -> {
                                            pendingImportUri = null
                                            showImportSummary(outcome.summary)
                                        }
                                        SettingsViewModel.ImportOutcome.NeedsPassphrase ->
                                            // Unreachable: a passphrase was supplied.
                                            errorRes = R.string.import_failed_malformed
                                    }
                                }
                                .onFailure { failure ->
                                    if (failure is ExportDecryptException) {
                                        // Keep the dialog open: the fix is a
                                        // better passphrase, not restarting.
                                        errorRes = R.string.import_passphrase_wrong
                                    } else {
                                        pendingImportUri = null
                                        snackbarHostState.showSnackbar(
                                            context.getString(importFailureMessage(failure)),
                                        )
                                    }
                                }
                        }
                    },
                ) {
                    Text(stringResource(R.string.action_import))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingImportUri = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold,
    )
    Spacer(Modifier.height(6.dp))
}

@Composable
private fun SectionDivider() {
    Spacer(Modifier.height(20.dp))
    HorizontalDivider()
    Spacer(Modifier.height(20.dp))
}

@Composable
private fun TerminalSizeRow(
    sizeSp: Float,
    onChange: (Float) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = {
                onChange((sizeSp - DefaultTerminalViewClient.FONT_STEP_SP).coerceAtLeast(
                    DefaultTerminalViewClient.MIN_FONT_SIZE_SP,
                ))
            },
            enabled = sizeSp > DefaultTerminalViewClient.MIN_FONT_SIZE_SP,
        ) {
            Icon(
                Icons.Outlined.Remove,
                contentDescription = stringResource(R.string.settings_terminal_smaller),
            )
        }
        Text(
            text = stringResource(
                R.string.settings_terminal_value,
                sizeSp.roundToInt().toString(),
            ),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f),
        )
        IconButton(
            onClick = {
                onChange((sizeSp + DefaultTerminalViewClient.FONT_STEP_SP).coerceAtMost(
                    DefaultTerminalViewClient.MAX_FONT_SIZE_SP,
                ))
            },
            enabled = sizeSp < DefaultTerminalViewClient.MAX_FONT_SIZE_SP,
        ) {
            Icon(
                Icons.Outlined.Add,
                contentDescription = stringResource(R.string.settings_terminal_larger),
            )
        }
    }
}

@Composable
private fun ChoiceOption(
    selected: Boolean,
    title: String,
    detail: String,
    onSelect: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .selectable(selected = selected, onClick = onSelect),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        ),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            RadioButton(
                selected = selected,
                onClick = onSelect,
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
