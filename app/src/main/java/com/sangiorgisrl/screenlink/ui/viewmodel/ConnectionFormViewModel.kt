package com.sangiorgisrl.screenlink.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.ScreenLinkApp
import com.sangiorgisrl.screenlink.i18n.UiText
import com.sangiorgisrl.screenlink.data.ConnectionRepository
import com.sangiorgisrl.screenlink.data.ConnectionValidation
import com.sangiorgisrl.screenlink.net.ConnectionProbe
import com.sangiorgisrl.screenlink.net.ProbeResult
import com.sangiorgisrl.screenlink.data.SshKeyEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Holds the add/edit connection form state and performs validation + persistence. */
class ConnectionFormViewModel internal constructor(
    application: Application,
    private val connectionId: Long,
    private val repository: ConnectionRepository,
    private val io: CoroutineDispatcher,
) : AndroidViewModel(application) {

    constructor(application: Application, connectionId: Long) : this(
        application,
        connectionId,
        (application as ScreenLinkApp).repository,
        Dispatchers.IO,
    )

    data class FormState(
        val displayName: String = "",
        val username: String = "",
        val host: String = "",
        val port: String = "22",
        val password: String = "",
        val screenSessionName: String = "",
        val showPassword: Boolean = false,
        /**
         * True when this is an edit of a connection that already has a stored
         * password. Lets the form explain that leaving the field empty keeps it.
         */
        val hasSavedPassword: Boolean = false,
        /**
         * Explicit "wipe the saved password" flag. Without an explicit action a
         * blank field on an edit silently keeps the old secret; the user must ask.
         * (Typing a new password turns this off again.)
         */
        val clearPassword: Boolean = false,
        /** True when a host key is pinned for this connection (edit mode only). */
        val hasPinnedKey: Boolean = false,
        /** True once the user forgot the pin in this form; the next connect re-asks. */
        val hostKeyForgotten: Boolean = false,
        val isLoading: Boolean = true,
        val error: UiText? = null,
        /**
         * Field errors stay hidden until the user has tried to save (M3: don't
         * scold before the first submit), then they recompute live so a field
         * stops reporting an error as soon as it is fixed.
         */
        val showFieldErrors: Boolean = false,
        val sshKeys: List<SshKeyEntity> = emptyList(),
        val selectedKeyIds: Set<Long> = emptySet(),
        /** A reachability test is running (TCP + SSH banner, no login). */
        val isTesting: Boolean = false,
        /** The last test's message, or null when no test has run. */
        val testResult: UiText? = null,
        /** True for a reachable SSH server, false for a failure, null before a test. */
        val testOk: Boolean? = null,
    ) {
        /** Keep the typed password out of debugger dumps and crash reports. */
        override fun toString(): String =
            "FormState(displayName=$displayName, username=$username, host=$host, " +
                "port=$port, password=<redacted>, screenSessionName=$screenSessionName, " +
                "showPassword=$showPassword, hasSavedPassword=$hasSavedPassword, " +
                "clearPassword=$clearPassword, hasPinnedKey=$hasPinnedKey, " +
                "hostKeyForgotten=$hostKeyForgotten, isLoading=$isLoading, error=$error, " +
                "showFieldErrors=$showFieldErrors, sshKeyCount=${sshKeys.size}, " +
                "selectedKeyIds=$selectedKeyIds, isTesting=$isTesting, " +
                "testResult=$testResult, testOk=$testOk)"
    }

    private val _state = MutableStateFlow(FormState())
    val state: StateFlow<FormState> = _state.asStateFlow()

    /** Toggle whether a saved key is associated with this connection (multi-select). */
    fun toggleKey(keyId: Long) = _state.update {
        val selected = it.selectedKeyIds
        val next = if (keyId in selected) selected - keyId else selected + keyId
        it.copy(selectedKeyIds = next)
    }

    val isEditing: Boolean get() = connectionId != 0L

    init {
        viewModelScope.launch {
            val existing = if (connectionId != 0L) repository.get(connectionId) else null
            val keys = repository.sshKeys.first()
            val selected = if (connectionId != 0L) repository.getKeyIdsForConnection(connectionId).toSet() else emptySet()
            _state.value = FormState(
                displayName = existing?.displayName ?: "",
                username = existing?.username ?: "",
                host = existing?.host ?: "",
                port = existing?.port?.toString() ?: "22",
                password = "",
                hasSavedPassword = existing?.passwordEnc?.isNotEmpty() == true,
                hasPinnedKey = existing?.serverFingerprint?.isNotEmpty() == true,
                screenSessionName = existing?.screenSessionName ?: "",
                sshKeys = keys,
                selectedKeyIds = selected,
                isLoading = false,
            )
            // Keep the key list live (e.g. after adding a key elsewhere).
            repository.sshKeys.collect { updated ->
                _state.value = _state.value.copy(sshKeys = updated)
            }
        }
    }

    fun updateDisplayName(value: String) = _state.update { it.copy(displayName = value) }
    fun updateUsername(value: String) = _state.update { it.copy(username = value) }
    fun updateHost(value: String) = _state.update { it.copy(host = value) }
    fun updatePort(value: String) = _state.update {
        it.copy(port = ConnectionValidation.sanitizePort(value))
    }
    /** Typing a new password replaces the saved one, so any pending wipe is moot. */
    fun updatePassword(value: String) = _state.update {
        it.copy(password = value, clearPassword = if (value.isNotEmpty()) false else it.clearPassword)
    }
    fun updateScreenSessionName(value: String) = _state.update {
        it.copy(screenSessionName = ConnectionValidation.sanitizeSessionName(value))
    }
    fun togglePasswordVisibility() = _state.update { it.copy(showPassword = !it.showPassword) }

    /**
     * Check that the typed address is an SSH server before saving.
     *
     * Only TCP + the identification line: no credential is read, no host key is
     * trusted, and the result is phrased in the same terms as the app's other
     * network failures. The form stays editable either way.
     */
    fun testConnection() {
        val current = _state.value
        if (current.isTesting) return
        val port = current.port.toIntOrNull()
        if (current.host.isBlank() || port == null || port !in 1..65535) {
            _state.update {
                it.copy(
                    testResult = UiText.Resource(R.string.form_test_invalid),
                    testOk = false,
                )
            }
            return
        }
        _state.update { it.copy(isTesting = true, testResult = null, testOk = null) }
        viewModelScope.launch {
            val result = withContext(io) {
                ConnectionProbe.probe(current.host.trim(), port)
            }
            val (message, ok) = when (result) {
                is ProbeResult.Reachable -> UiText.Resource(
                    R.string.form_test_reachable,
                    UiText.Literal(result.banner),
                ) to true

                is ProbeResult.NotSsh -> UiText.Resource(
                    R.string.form_test_not_ssh,
                    UiText.Literal(result.banner),
                ) to false

                ProbeResult.NoBanner -> UiText.Resource(R.string.form_test_no_banner) to false
                ProbeResult.Refused -> UiText.Resource(R.string.form_test_refused) to false
                ProbeResult.TimedOut -> UiText.Resource(
                    R.string.form_test_timeout,
                    UiText.Literal((ConnectionProbe.DEFAULT_TIMEOUT_MS / 1000).toString()),
                ) to false

                is ProbeResult.UnknownHost -> UiText.Resource(
                    R.string.form_test_unknown_host,
                    UiText.Literal(result.host),
                ) to false

                is ProbeResult.Failed -> UiText.Resource(
                    R.string.form_test_failed,
                    UiText.Literal(result.message),
                ) to false
            }
            _state.update { it.copy(isTesting = false, testResult = message, testOk = ok) }
        }
    }

    /**
     * Forget the pinned host key for this connection. The next connection probes the
     * key and asks the user to confirm it again before any credential is sent, which
     * is what a host that really changed needs (a new machine at the same address, a
     * rebuilt sshd). It is an explicit action: a mismatch is never accepted silently.
     */
    fun forgetHostKey() {
        if (connectionId == 0L) return
        viewModelScope.launch {
            try {
                withContext(io) { repository.forgetFingerprint(connectionId) }
                _state.update {
                    it.copy(
                        hasPinnedKey = false,
                        hostKeyForgotten = true,
                        error = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        error = UiText.Resource(
                            R.string.form_hostkey_forget_failed,
                            UiText.Literal(e.message ?: e.javaClass.simpleName),
                        ),
                    )
                }
            }
        }
    }

    /** Flip the explicit "remove the saved password" flag (form show/clear only). */
    fun toggleClearPassword() = _state.update { it.copy(clearPassword = !it.clearPassword) }

    fun validate(): UiText? = ConnectionValidation.validate(
        displayName = _state.value.displayName,
        username = _state.value.username,
        host = _state.value.host,
        port = _state.value.port,
    )?.let { UiText.Resource(it) }

    /** Per-field messages, for the inline error state of each text field. */
    val fieldErrors: ConnectionValidation.FieldErrors
        get() = ConnectionValidation.validateFields(
            displayName = _state.value.displayName,
            username = _state.value.username,
            host = _state.value.host,
            port = _state.value.port,
        )

    /** Persist the form. Returns the saved connection id or null on failure. */
    fun save(onDone: (Long?) -> Unit) {
        val validation = validate()
        if (validation != null) {
            _state.update { it.copy(error = validation, showFieldErrors = true) }
            onDone(null)
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(error = null, showFieldErrors = false, isLoading = true) }
            val s = _state.value
            val id = try {
                withContext(io) {
                    repository.save(
                        id = connectionId,
                        displayName = s.displayName,
                        username = s.username,
                        host = s.host,
                        port = s.port.toInt(),
                        passwordPlain = s.password,
                        screenSessionName = s.screenSessionName.ifBlank { null },
                        keyIds = s.selectedKeyIds.toList(),
                        clearPassword = s.clearPassword,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isLoading = false,
                        error = UiText.Resource(
                            R.string.err_save_failed,
                            UiText.Literal(e.message ?: e.javaClass.simpleName),
                        ),
                    )
                }
                onDone(null)
                return@launch
            }
            _state.update { it.copy(isLoading = false) }
            onDone(id)
        }
    }

    fun delete(onDone: () -> Unit) {
        if (connectionId == 0L) {
            onDone()
            return
        }
        viewModelScope.launch {
            repository.get(connectionId)?.let { repository.delete(it) }
            onDone()
        }
    }

    private fun MutableStateFlow<FormState>.update(transform: (FormState) -> FormState) {
        this.value = transform(this.value)
    }
}
