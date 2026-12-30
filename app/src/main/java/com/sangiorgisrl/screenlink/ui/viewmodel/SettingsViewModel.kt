package com.sangiorgisrl.screenlink.ui.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import com.sangiorgisrl.screenlink.ScreenLinkApp
import com.sangiorgisrl.screenlink.diagnostics.CrashLogger
import com.sangiorgisrl.screenlink.diagnostics.Diagnostics
import com.sangiorgisrl.screenlink.export.ConnectionExporter
import com.sangiorgisrl.screenlink.export.ConnectionImportFormat
import com.sangiorgisrl.screenlink.export.ConnectionImporter
import com.sangiorgisrl.screenlink.export.ExportCrypto
import com.sangiorgisrl.screenlink.export.ImportFileKind
import com.sangiorgisrl.screenlink.export.ImportSummary
import com.sangiorgisrl.screenlink.settings.ThemeMode
import com.sangiorgisrl.screenlink.settings.VpnSafeMode
import com.sangiorgisrl.screenlink.ui.terminal.DefaultTerminalViewClient
import java.io.File
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A finished export document held in memory, awaiting its delivery choice. */
class PreparedExport(val encrypted: Boolean, val bytes: ByteArray)

/** One reading of the user's app-wide preferences. */
data class SettingsUiState(
    val vpnSafeMode: VpnSafeMode,
    val postQuantumOnWifi: Boolean,
    val themeMode: ThemeMode,
    val terminalFontSizeSp: Float,
    val hasRecordedCrash: Boolean,
)

class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as ScreenLinkApp
    private val store = app.settings

    private val _state = MutableStateFlow(
        SettingsUiState(
            vpnSafeMode = store.vpnSafeMode,
            postQuantumOnWifi = store.postQuantumOnWifi,
            themeMode = store.themeMode,
            terminalFontSizeSp = DefaultTerminalViewClient.loadFontSizeSp(application),
            hasRecordedCrash = CrashLogger.read(application) != null,
        )
    )
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    fun setVpnSafeMode(mode: VpnSafeMode) {
        store.vpnSafeMode = mode
        _state.value = _state.value.copy(vpnSafeMode = mode)
    }

    fun setPostQuantumOnWifi(enabled: Boolean) {
        store.postQuantumOnWifi = enabled
        _state.value = _state.value.copy(postQuantumOnWifi = enabled)
    }

    fun setThemeMode(mode: ThemeMode) {
        store.themeMode = mode
        _state.value = _state.value.copy(themeMode = mode)
    }

    /**
     * Set the starting text size for new terminals. The same preference the
     * per-tab A-/A+ keys write, so the next tab opens at this size.
     */
    fun setTerminalFontSizeSp(sizeSp: Float) {
        DefaultTerminalViewClient.saveFontSizeSp(getApplication(), sizeSp)
        _state.value = _state.value.copy(
            terminalFontSizeSp = DefaultTerminalViewClient.loadFontSizeSp(getApplication()),
        )
    }

    fun diagnosticsReport(): String =
        Diagnostics.collect(getApplication(), store, app.connectivity.snapshot())

    fun clearCrashLog() {
        CrashLogger.clear(getApplication())
        _state.value = _state.value.copy(hasRecordedCrash = false)
    }

    // --- connection export -------------------------------------------------

    /** Number of saved connections; the export flow refuses to start with none. */
    suspend fun connectionCount(): Int = app.repository.count()

    /** Suggested file name for the system save dialog. */
    fun exportFileName(): String = "screenlink-connections-${LocalDate.now()}.json"

    /**
     * Build the export document off the main thread: plain exports carry server
     * metadata only, encrypted ones additionally carry the saved secrets, sealed
     * under [passphrase] (PBKDF2 key derivation is the slow part). The caller
     * receives the bytes as UTF-8; a failure is surfaced as [Result.failure]
     * with the original exception so the UI can tell "a stored secret could
     * not be decrypted" from "something else went wrong".
     */
    suspend fun buildExport(encrypted: Boolean, passphrase: CharArray?): Result<ByteArray> =
        withContext(Dispatchers.Default) {
            runCatching {
                val exporter = ConnectionExporter(app.repository)
                val document = if (encrypted) {
                    val chars = requireNotNull(passphrase) { "an encrypted export needs a passphrase" }
                    try {
                        exporter.buildEncryptedDocument(chars)
                    } finally {
                        // The passphrase outlived its only use; do not leave it
                        // lying around in a buffer the UI already forgot about.
                        chars.fill('\u0000')
                    }
                } else {
                    exporter.buildPlainDocument()
                }
                document.toByteArray(Charsets.UTF_8)
            }
        }

    /** Write a prepared export to the Uri the user picked in the save dialog. */
    suspend fun saveExportTo(uri: Uri, export: PreparedExport): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val stream = app.contentResolver.openOutputStream(uri)
                    ?: error("the chosen file could not be opened for writing")
                stream.use { it.write(export.bytes) }
            }
        }

    /**
     * Stage a prepared export in its own cache subdirectory so the share sheet
     * can read it through a FileProvider Uri. A unique directory per share means
     * two concurrent shares cannot clobber each other or delete each other's file.
     * Cleanup is scheduled separately, after the receiving app had time to read it.
     */
    suspend fun stageExportForSharing(export: PreparedExport): File =
        withContext(Dispatchers.IO) {
            val root = File(app.cacheDir, "exports")
            val shareDir = File(root, UUID.randomUUID().toString())
            try {
                if (!shareDir.mkdirs() && !shareDir.isDirectory) {
                    error("the export staging directory could not be created")
                }
                val file = File(shareDir, exportFileName())
                file.writeBytes(export.bytes)
                file
            } catch (e: Throwable) {
                runCatching { shareDir.deleteRecursively() }
                throw e
            }
        }

    /**
     * Delete a staged export after a grace period. Sharing hand-off returns as
     * soon as the chooser closes; a target may read the URI lazily (or the chooser
     * may be dismissed), so deleting on the next ON_RESUME can break a real share
     * while never deleting at all leaks a cache copy. Process start still wipes
     * the exports directory as a backstop.
     */
    fun scheduleStagedExportCleanup(file: File) {
        app.appScope.launch {
            delay(STAGED_EXPORT_TTL_MS)
            runCatching { file.parentFile?.deleteRecursively() }
        }
    }

    companion object {
        /** Long enough for a slow receiving app to consume the small JSON export. */
        const val STAGED_EXPORT_TTL_MS = 10 * 60 * 1000L
    }

    // --- connection import ---------------------------------------------------

    /** What one import attempt produced, before any failure. */
    sealed interface ImportOutcome {
        /** The file was imported (or found to be a no-op); see [ImportSummary]. */
        data class Success(val summary: ImportSummary) : ImportOutcome

        /** The file is an encrypted envelope; repeat with the user's passphrase. */
        data object NeedsPassphrase : ImportOutcome
    }

    /**
     * Read a picked export file and import it. A plain document is imported
     * straight away; an encrypted envelope comes back as
     * [ImportOutcome.NeedsPassphrase] until the user supplies the passphrase
     * and the call is repeated with it (the file is re-read; it is small and
     * keeping it in UI state would hold secrets longer than needed).
     *
     * Failures arrive as [Result.failure] with the original exception: a
     * [ConnectionImportException] says what is wrong with the file, an
     * [ExportDecryptException] means the passphrase did not open an envelope.
     */
    suspend fun importFromUri(uri: Uri, passphrase: CharArray?): Result<ImportOutcome> =
        withContext(Dispatchers.Default) {
            runCatching {
                val text = app.contentResolver.openInputStream(uri)
                    ?.use { ConnectionImporter.readBoundedUtf8(it) }
                    ?: error("the chosen file could not be opened for reading")
                val importer = ConnectionImporter(app.repository)
                when (ConnectionImportFormat.inspect(text)) {
                    ImportFileKind.Plain ->
                        ImportOutcome.Success(importer.importFile(text, null))
                    ImportFileKind.Sealed -> {
                        if (passphrase == null) {
                            ImportOutcome.NeedsPassphrase
                        } else {
                            try {
                                ImportOutcome.Success(importer.importFile(text, passphrase))
                            } finally {
                                // Same rule as the export side: the passphrase
                                // is wiped as soon as its only use is done.
                                passphrase.fill('\u0000')
                            }
                        }
                    }
                }
            }
        }
}
