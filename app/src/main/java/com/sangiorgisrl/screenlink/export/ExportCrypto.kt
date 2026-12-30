package com.sangiorgisrl.screenlink.export

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

/**
 * Passphrase protection for encrypted exports: PBKDF2-HMAC-SHA256 key
 * derivation + AES-256/GCM, the same primitives the at-rest layer uses, with
 * the key derived fresh from the user's passphrase instead of the Keystore
 * (there is no Keystore entry to bind an offline file to).
 *
 * The encrypted file is a small JSON envelope around the encrypted document:
 *
 *     {
 *       "format": "screenlink.connections",
 *       "version": 1,
 *       "encrypted": true,
 *       "kdf": "PBKDF2-HMAC-SHA256",
 *       "iterations": 600000,
 *       "salt": "<base64, 16 bytes>",
 *       "cipher": "AES-256-GCM",
 *       "iv": "<base64, 12 bytes>",
 *       "data": "<base64 ciphertext+GCM tag>"
 *     }
 *
 * The KDF parameters travel with the file, so a future version can raise the
 * iteration count without breaking older exports. GCM's tag means a wrong
 * passphrase fails authentication instead of yielding garbage - the envelope
 * either opens to the exact document or throws [ExportDecryptException].
 */

/** The passphrase did not open this envelope (wrong passphrase, or tampering). */
class ExportDecryptException(cause: Throwable? = null) :
    Exception("The export could not be decrypted with this passphrase.", cause)

object ExportCrypto {

    const val KDF = "PBKDF2-HMAC-SHA256"
    const val CIPHER = "AES-256-GCM"

    /**
     * OWASP's current recommendation for PBKDF2-HMAC-SHA256. The derivation
     * runs once per export on a background thread; on-device it costs well
     * under a second, and it is the difference between a stolen export file
     * being a speed bump and being a weekend for an attacker.
     */
    const val ITERATIONS = 600_000

    /**
     * The fixed historical floor for envelopes read from disk. It is deliberately
     * a literal, not an alias to [ITERATIONS]: raising the production KDF cost in
     * the future must not make already-exported 600k files unreadable.
     */
    const val MIN_IMPORT_ITERATIONS = 600_000
    const val MAX_IMPORT_ITERATIONS = 2_000_000

    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private val random = SecureRandom()

    /**
     * Wrap [documentJson] in an envelope encrypted under [passphrase].
     * [iterations] exists so tests can keep the suite fast; production always
     * uses [ITERATIONS].
     */
    fun seal(documentJson: String, passphrase: CharArray, iterations: Int = ITERATIONS): String {
        require(passphrase.isNotEmpty()) { "an export passphrase cannot be empty" }
        require(iterations in MIN_IMPORT_ITERATIONS..MAX_IMPORT_ITERATIONS) {
            "iterations must be in $MIN_IMPORT_ITERATIONS..$MAX_IMPORT_ITERATIONS"
        }

        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val key = deriveKey(passphrase, salt, iterations)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val ciphertext = cipher.doFinal(documentJson.toByteArray(Charsets.UTF_8))

        val encoder = Base64.getEncoder()
        return JSONObject().apply {
            put("format", ConnectionExportFormat.FORMAT_ID)
            put("version", ConnectionExportFormat.VERSION)
            put("encrypted", true)
            put("kdf", KDF)
            put("iterations", iterations)
            put("salt", encoder.encodeToString(salt))
            put("cipher", CIPHER)
            put("iv", encoder.encodeToString(iv))
            put("data", encoder.encodeToString(ciphertext))
        }.toString(2)
    }

    /**
     * Open an envelope produced by [seal]. Throws [ExportDecryptException]
     * when the passphrase does not match, the envelope is malformed, or the
     * file was tampered with - GCM cannot tell those apart, and neither can
     * the user, so they are deliberately one error.
     */
    fun open(envelopeJson: String, passphrase: CharArray): String {
        if (ExportJsonGuard.exceedsDepth(envelopeJson)) throw ExportDecryptException()
        val envelope = try {
            JSONObject(envelopeJson)
        } catch (e: StackOverflowError) {
            throw ExportDecryptException(e)
        } catch (e: Exception) {
            throw ExportDecryptException(e)
        }
        requireFormat(envelope)
        if (!envelope.optBoolean("encrypted", false)) {
            // Not an envelope at all: hand a plain document back untouched so
            // callers can treat "open" as "read", whichever kind they got.
            return envelopeJson
        }

        val decoder = Base64.getDecoder()
        val salt = decodeField(envelope, "salt", decoder)
        val iv = decodeField(envelope, "iv", decoder)
        val data = decodeField(envelope, "data", decoder)
        val iterations = envelope.optInt("iterations", 0)
        // A damaged or foreign envelope is one user-facing failure (wrong
        // passphrase or damaged file), so every structural problem here is an
        // ExportDecryptException, never a raw require().
        // Cap iterations and require the exact salt/IV sizes seal() emits: an
        // untrusted file with iterations = Int.MAX_VALUE would otherwise burn
        // CPU for hours in deriveKey before failing.
        if (iterations !in MIN_IMPORT_ITERATIONS..MAX_IMPORT_ITERATIONS) throw ExportDecryptException()
        if (salt.size != SALT_BYTES || iv.size != IV_BYTES) throw ExportDecryptException()
        if (envelope.optString("kdf") != KDF) throw ExportDecryptException()
        if (envelope.optString("cipher") != CIPHER) throw ExportDecryptException()

        val key = deriveKey(passphrase, salt, iterations)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            return String(cipher.doFinal(data), Charsets.UTF_8)
        } catch (e: Exception) {
            throw ExportDecryptException(e)
        }
    }

    private fun requireFormat(envelope: JSONObject) {
        if (envelope.optString("format") != ConnectionExportFormat.FORMAT_ID) {
            throw ExportDecryptException()
        }
        val version = envelope.optInt("version", -1)
        if (version != ConnectionExportFormat.VERSION) {
            throw ExportDecryptException()
        }
    }

    private fun decodeField(envelope: JSONObject, name: String, decoder: Base64.Decoder): ByteArray =
        try {
            decoder.decode(envelope.getString(name))
        } catch (e: Exception) {
            throw ExportDecryptException(e)
        }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, iterations, KEY_BITS)
        val encoded: ByteArray
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            encoded = factory.generateSecret(spec).encoded
        } finally {
            // PBEKeySpec keeps the passphrase; do not let it outlive derivation.
            spec.clearPassword()
        }
        try {
            // SecretKeySpec makes its own defensive copy, so the derivation
            // scratch can be wiped here (the app zeroes secret copies everywhere
            // else; the export key is no exception).
            return SecretKeySpec(encoded, "AES")
        } finally {
            encoded.fill(0)
        }
    }
}