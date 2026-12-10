package com.sangiorgisrl.screenlink.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sangiorgisrl.screenlink.ScreenLinkApp
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.data.ConnectionRepository
import com.sangiorgisrl.screenlink.i18n.UiText
import com.sangiorgisrl.screenlink.ssh.GeneratedSshKey
import com.sangiorgisrl.screenlink.ssh.KeyValidation
import com.sangiorgisrl.screenlink.ssh.KeyValidationResult
import com.sangiorgisrl.screenlink.ssh.SshKeyGenerator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Add a new SSH private key: either paste the PEM (with optional passphrase / public
 * key), or generate an Ed25519 pair on the device. Both paths end in the same place -
 * [KeyValidation] and then [com.sangiorgisrl.screenlink.data.ConnectionRepository.saveKey],
 * which is the only thing that writes a key, and which encrypts it with the Keystore
 * before it reaches Room.
 */
class KeyFormViewModel internal constructor(
    application: Application,
    private val repository: ConnectionRepository,
    private val io: CoroutineDispatcher,
    private val generateKey: (String) -> GeneratedSshKey = { SshKeyGenerator.generateEd25519(it) },
) : AndroidViewModel(application) {

    constructor(application: Application) : this(
        application,
        (application as ScreenLinkApp).repository,
        Dispatchers.IO,
    )

    data class KeyFormState(
        val name: String = "",
        val privateKey: String = "",
        val passphrase: String = "",
        val publicKey: String = "",
        val showKey: Boolean = false,
        val showPassphrase: Boolean = false,
        val isLoading: Boolean = false,
        val error: UiText? = null,
        /** A generation is in flight (Ed25519 is instant, but never on the main thread). */
        val generating: Boolean = false,
        /**
         * Set only by [generate], and cleared the moment the private key field is edited:
         * it is what makes the "put this on the server" card appear, so it must never
         * outlive the private key it was generated together with.
         */
        val generatedPublicKey: String? = null,
        /** Generation would overwrite a PEM the user already typed or pasted. */
        val confirmOverwrite: Boolean = false,
    ) {
        /** The PEM and its passphrase must never be printed by a debugger or log. */
        override fun toString(): String =
            "KeyFormState(name=$name, privateKey=<redacted>, passphrase=<redacted>, " +
                "publicKey=$publicKey, showKey=$showKey, showPassphrase=$showPassphrase, " +
                "isLoading=$isLoading, error=$error, generating=$generating, " +
                "generatedPublicKey=${generatedPublicKey != null}, " +
                "confirmOverwrite=$confirmOverwrite)"
    }

    private val _state = MutableStateFlow(KeyFormState())
    val state: StateFlow<KeyFormState> = _state.asStateFlow()

    fun updateName(value: String) = _state.update { state ->
        val generated = state.generatedPublicKey
        if (generated == null) {
            state.copy(name = value)
        } else {
            // The label at the end of the `.pub` line IS the key name, so renaming the key
            // has to rename the line the user is about to paste on the server. Left alone,
            // the card keeps offering "ssh-ed25519 AAAA... old name" under a key the form
            // now calls something else.
            //
            // The CARD follows the name whenever it is showing a generated line, even after
            // the public FIELD has been edited: the card is the line that belongs to the
            // private half sitting in the form, so it has to stay labelled with the name of
            // that key whatever the field now says. The FIELD follows only while it still
            // holds that same generated line - a `.pub` the user typed or pasted themselves
            // is theirs to keep, label and all.
            val relabeled = SshKeyGenerator.relabelComment(generated, value)
            state.copy(
                name = value,
                generatedPublicKey = relabeled,
                publicKey = if (state.publicKey == generated) relabeled else state.publicKey,
            )
        }
    }

    fun updatePrivateKey(value: String) = _state.update { state ->
        // Hand-editing the private half invalidates the public key shown next to it: the
        // card must not keep offering to install a `.pub` that no longer matches.
        //
        // The public FIELD came from that same generation, so it has to go with it. Hiding
        // the card alone leaves the stale `.pub` sitting in the field, and save() persists
        // whatever the field holds - which would store a public key that does not belong to
        // the private PEM next to it. A public key the user typed or pasted themselves is
        // theirs to keep.
        val generated = state.generatedPublicKey
        val publicIsGenerated = generated != null && state.publicKey == generated
        state.copy(
            privateKey = value,
            generatedPublicKey = null,
            publicKey = if (publicIsGenerated) "" else state.publicKey,
        )
    }
    fun updatePassphrase(value: String) = _state.update { it.copy(passphrase = value) }
    fun updatePublicKey(value: String) = _state.update { it.copy(publicKey = value) }
    fun toggleKeyVisibility() = _state.update { it.copy(showKey = !it.showKey) }
    fun togglePassphraseVisibility() = _state.update { it.copy(showPassphrase = !it.showPassphrase) }

    /**
     * Generate an Ed25519 pair into the form. The name is required first because it is
     * the label baked into the public key line the user will paste on the server, and
     * "ssh-ed25519 AAAA... " with no label is how three phones end up with three
     * indistinguishable entries in one `authorized_keys`.
     *
     * If the form already holds key material - a PEM, a public key, or both - nothing is
     * overwritten until the caller confirms (the dialog is driven by
     * [KeyFormState.confirmOverwrite]).
     */
    fun generate() {
        val state = _state.value
        when {
            state.generating -> return
            state.name.isBlank() ->
                _state.update { it.copy(error = UiText.Resource(R.string.err_key_name)) }
            // Either field: generating replaces BOTH, so a form holding only a pasted
            // `.pub` (pasted in to compare with something) must be warned too, or the
            // dialog body would promise a protection it does not give.
            state.privateKey.isNotBlank() || state.publicKey.isNotBlank() ->
                _state.update { it.copy(confirmOverwrite = true, error = null) }
            else -> generateNow()
        }
    }

    fun confirmGenerate() {
        _state.update { it.copy(confirmOverwrite = false) }
        generateNow()
    }

    fun dismissGenerate() = _state.update { it.copy(confirmOverwrite = false) }

    private fun generateNow() {
        // The guards are re-checked HERE, not only in [generate]: the overwrite dialog's
        // confirm button calls this directly, so a second activation of that button (or a
        // name cleared between the question and the answer) would otherwise start a second
        // generation, or mint a key with no label at all.
        val current = _state.value
        when {
            current.generating -> return
            current.name.isBlank() -> {
                _state.update { it.copy(error = UiText.Resource(R.string.err_key_name)) }
                return
            }
        }
        // Set BEFORE launching: [generate] tests this same flag, and a coroutine body does
        // not run until the current frame yields, so a double tap would otherwise start two
        // generations (the second silently replacing the first).
        // The label is captured here too, so the name that was validated is the name baked
        // into the public line even if the field is edited while the key is being made.
        _state.update { it.copy(error = null, generating = true) }
        val label = _state.value.name
        viewModelScope.launch {
            // runCatching INSIDE withContext, around the blocking call only: wrapping the
            // suspension point would also catch CancellationException and report a cancelled
            // ViewModel as if key generation had failed.
            val generated = withContext(io) {
                runCatching { generateKey(label) }
            }
            generated.fold(
                onSuccess = { key ->
                    // No passphrase: the file layer is unencrypted because the Keystore
                    // encrypts what gets stored (see SshKeyGenerator).
                    _state.update {
                        it.copy(
                            generating = false,
                            privateKey = key.privateKeyPem,
                            publicKey = key.publicKeyOpenSsh,
                            passphrase = "",
                            generatedPublicKey = key.publicKeyOpenSsh,
                        )
                    }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(
                            generating = false,
                            error = UiText.Resource(
                                R.string.err_key_generate,
                                UiText.Literal(e.message ?: e.javaClass.simpleName),
                            ),
                        )
                    }
                },
            )
        }
    }

    private fun validate(): UiText? {
        val s = _state.value
        return when {
            s.name.isBlank() -> UiText.Resource(R.string.err_key_name)
            !s.privateKey.contains("PRIVATE KEY") || !s.privateKey.trimStart().startsWith("-----BEGIN") ->
                UiText.Resource(R.string.err_key_pem)
            else -> null
        }
    }

    /**
     * Validate the key by asking JSch to load it (also checks the passphrase),
     * then persist it encrypted. Calls [onDone] with true on success.
     */
    fun save(onDone: (Boolean) -> Unit) {
        val validation = validate()
        if (validation != null) {
            _state.update { it.copy(error = validation) }
            onDone(false)
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(error = null, isLoading = true) }
            val s = _state.value
            val outcome = try {
                withContext(io) {
                    when (val validation = KeyValidation.validate(s.name, s.privateKey, s.passphrase)) {
                        is KeyValidationResult.Invalid -> SaveOutcome.Invalid(validation.text)
                        is KeyValidationResult.Valid -> {
                            // Keystore encryption and the Room insert are both blocking:
                            // keep them on the IO dispatcher, not on the main thread after
                            // withContext has already returned.
                            repository.saveKey(
                                name = s.name,
                                privateKeyPlain = s.privateKey,
                                publicKeyPlain = s.publicKey.ifBlank { null },
                                // A generated PEM carries no passphrase INSIDE it (the Keystore
                                // encrypts what gets stored), so a passphrase typed before the
                                // generation belongs to no key: storing it would promise a
                                // protection that does not exist. [generatedPublicKey] is only
                                // non-null while the private field still holds exactly what was
                                // generated, which is the same condition the screen uses to
                                // disable the field.
                                passphrasePlain = if (s.generatedPublicKey != null) "" else s.passphrase,
                            )
                            SaveOutcome.Saved
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SaveOutcome.Failed(e)
            }
            when (outcome) {
                SaveOutcome.Saved -> {
                    _state.update { it.copy(isLoading = false) }
                    onDone(true)
                }
                is SaveOutcome.Invalid -> {
                    _state.update { it.copy(isLoading = false, error = outcome.text) }
                    onDone(false)
                }
                is SaveOutcome.Failed -> {
                    _state.update {
                        it.copy(
                            isLoading = false,
                            error = UiText.Resource(
                                R.string.err_save_failed,
                                UiText.Literal(
                                    outcome.error.message ?: outcome.error.javaClass.simpleName
                                ),
                            ),
                        )
                    }
                    onDone(false)
                }
            }
        }
    }

    private sealed interface SaveOutcome {
        data object Saved : SaveOutcome
        data class Invalid(val text: UiText) : SaveOutcome
        data class Failed(val error: Exception) : SaveOutcome
    }

    private fun MutableStateFlow<KeyFormState>.update(transform: (KeyFormState) -> KeyFormState) {
        this.value = transform(this.value)
    }
}
