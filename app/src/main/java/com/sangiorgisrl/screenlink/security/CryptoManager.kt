package com.sangiorgisrl.screenlink.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts credentials at rest using an AES-256/GCM key held in the Android
 * Keystore, so the key never leaves secure hardware and passwords are never
 * stored in plain text in Room.
 */
/** Abstraction over secret-at-rest crypto so tests can substitute a fake. */
interface CryptoService {
    fun encrypt(plain: String): String
    fun decrypt(encoded: String): String
}

/**
 * The stored ciphertext or the Keystore key cannot be used any more.
 *
 * This is deliberately a typed failure: callers can tell the user to re-enter
 * the credential instead of surfacing a raw AEAD/Keystore exception or crashing.
 */
class SecretDecryptionException(cause: Throwable? = null) :
    Exception("Saved credentials could not be decrypted. Re-enter them.", cause)

object CryptoManager : CryptoService {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "screenlink_master_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LENGTH = 12
    private const val GCM_TAG_LENGTH_BYTES = 16

    /** Serializes the read-then-create sequence so two callers cannot mint two keys. */
    private val keyLock = Any()

    private fun getOrCreateKey(): SecretKey = synchronized(keyLock) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@synchronized it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        generator.generateKey()
    }

    /** Encrypt [plain] into a Base64 string containing [iv][ciphertext]. */
    override fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val cipherText = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val raw = cipher.iv + cipherText
        return Base64.encodeToString(raw, Base64.NO_WRAP)
    }

    /** Decrypt a Base64 string created by [encrypt]. */
    override fun decrypt(encoded: String): String {
        if (encoded.isEmpty()) return ""
        return try {
            val raw = Base64.decode(encoded, Base64.NO_WRAP)
            if (raw.size < IV_LENGTH + GCM_TAG_LENGTH_BYTES) {
                throw SecretDecryptionException()
            }
            val iv = raw.copyOfRange(0, IV_LENGTH)
            val cipherText = raw.copyOfRange(IV_LENGTH, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(cipherText), Charsets.UTF_8)
        } catch (e: SecretDecryptionException) {
            throw e
        } catch (e: Exception) {
            throw SecretDecryptionException(e)
        }
    }
}
