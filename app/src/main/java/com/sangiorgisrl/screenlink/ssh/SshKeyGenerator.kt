package com.sangiorgisrl.screenlink.ssh

import java.security.SecureRandom
import java.util.Base64
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters

/**
 * A key pair generated on the device, in the two text forms the app needs:
 * [privateKeyPem] goes to the Keystore-encrypted `ssh_keys` table (through
 * [com.sangiorgisrl.screenlink.data.ConnectionRepository.saveKey], never anywhere else),
 * [publicKeyOpenSsh] is the single line the user pastes into `~/.ssh/authorized_keys`.
 */
data class GeneratedSshKey(
    val privateKeyPem: String,
    val publicKeyOpenSsh: String,
)

/**
 * Generates an SSH key pair on the phone, so a user with no key on hand can still get
 * password-less login instead of typing a password on every connection.
 *
 * Ed25519 only, on purpose: it is the smallest, fastest and most widely accepted modern
 * key type (OpenSSH 6.5+, and every server this app targets runs GNU Screen anyway), and
 * one type means one code path to get right. RSA/EC would each need their own ASN.1
 * writer for no security gain here.
 *
 * The private half is written in OpenSSH's own `openssh-key-v1` container with the cipher
 * and KDF both set to `none` - i.e. no passphrase INSIDE the file. That is deliberate:
 * the secret is protected by the Android Keystore at the layer that actually stores it
 * (see [com.sangiorgisrl.screenlink.security.CryptoService]), and a PEM passphrase here
 * would only add a second secret the user has to remember while JSch cannot even tell a
 * wrong one apart at import time (see [KeyValidation]).
 *
 * No file is ever written: the key exists as text in memory, then encrypted in Room.
 */
object SshKeyGenerator {

    /** Wire name of the key type, and the tag the `.pub` line starts with. */
    const val KEY_TYPE: String = "ssh-ed25519"

    /** Container magic, NUL-terminated exactly as OpenSSH writes it. */
    private val AUTH_MAGIC: ByteArray = "openssh-key-v1\u0000".toByteArray(Charsets.US_ASCII)

    private const val PEM_BEGIN = "-----BEGIN OPENSSH PRIVATE KEY-----"
    private const val PEM_END = "-----END OPENSSH PRIVATE KEY-----"

    /** OpenSSH wraps the base64 body at 70 columns. */
    private const val BASE64_COLUMNS = 70

    /** "none" still has an 8-byte block size, and the private section is padded to it. */
    private const val PAD_BLOCK = 8

    /** Keeps the `.pub` line readable; the comment is a label, not part of the key. */
    internal const val MAX_COMMENT_CHARS = 72

    /**
     * The alphabet a `.pub` blob is written in: standard base64, no line breaks. The `=`
     * padding another tool may leave at the end is handled by [looksLikeBase64].
     */
    private const val BASE64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    /**
     * Generate a fresh Ed25519 pair. [comment] becomes the trailing label of the public
     * key line (and the comment inside the private container); it is sanitized to one
     * printable line, because a newline in it would split the `authorized_keys` entry.
     */
    fun generateEd25519(comment: String): GeneratedSshKey {
        val keyPair = Ed25519KeyPairGenerator().apply {
            init(Ed25519KeyGenerationParameters(SecureRandom()))
        }.generateKeyPair()
        val seed = (keyPair.`private` as Ed25519PrivateKeyParameters).encoded
        val point = (keyPair.public as Ed25519PublicKeyParameters).encoded
        val label = sanitizeComment(comment)

        // The public blob is what the SSH wire carries: string type + string public point.
        val publicBlob = sshString(KEY_TYPE) + sshString(point)
        return GeneratedSshKey(
            privateKeyPem = privatePem(publicBlob, seed, point, label),
            publicKeyOpenSsh = "$KEY_TYPE ${Base64.getEncoder().encodeToString(publicBlob)}" +
                if (label.isEmpty()) "" else " $label",
        )
    }

    /**
     * Control characters and runs of whitespace collapse to a single space, so the public
     * key stays ONE line: `ssh-ed25519 <base64> <comment>` is what `authorized_keys` reads,
     * and a stray newline would silently truncate the entry when the user pastes it.
     *
     * [Char.isWhitespace] rather than a `\s` regex on purpose: `\s` only knows ASCII
     * whitespace, while U+2028/U+2029 (LINE/PARAGRAPH SEPARATOR) are whitespace to Java and
     * are treated as line breaks by line-based readers (Python's `splitlines`, Java's `\R`,
     * JavaScript) - exactly the tools a user might paste this line through.
     */
    fun sanitizeComment(raw: String): String =
        // Control characters become spaces rather than disappearing: a name pasted from
        // somewhere else keeps its word boundaries instead of gluing into one word.
        raw.map { if (it.isISOControl() || it.isWhitespace()) ' ' else it }
            .joinToString("")
            .replace(Regex(" +"), " ")
            .trim()
            .take(MAX_COMMENT_CHARS)
            .trimEnd()
            // Cutting at exactly MAX_COMMENT_CHARS can land between the halves of a
            // surrogate pair (an emoji in the name is realistic), and a lone surrogate
            // encodes as '?' in the UTF-8 the container stores.
            //
            // Dropping the half pair can uncover the space that came before it - a name
            // like 70 letters, a space, then an emoji lands the cut right after that space.
            // So the tail is trimmed again: a `.pub` line must not end in a gap the user
            // cannot see, because the comment runs to the end of the line in
            // `authorized_keys` and a trailing space is invisible in a pasted key.
            .let {
                if (it.isNotEmpty() && it.last().isHighSurrogate()) it.dropLast(1).trimEnd() else it
            }

    /**
     * Rewrite the trailing label of a `.pub` line THIS app generated, so renaming the key
     * in the form cannot leave the "put this on the server" card offering a line that is
     * still labelled with the old name.
     *
     * Only the comment moves: the base64 blob - the only part that authenticates - is
     * copied through verbatim, so no key material is re-derived here. A line that is not a
     * well-formed `ssh-ed25519 <base64> [comment]` (a pasted RSA key, half a blob) comes
     * back unchanged: the app must not invent a public key line it cannot prove.
     */
    fun relabelComment(publicKeyOpenSsh: String, comment: String): String {
        val parts = publicKeyOpenSsh.trim().split(' ', limit = 3)
        val blob = parts.getOrNull(1).orEmpty()
        if (parts.size < 2 || parts[0] != KEY_TYPE || !looksLikeBase64(blob)) return publicKeyOpenSsh
        val label = sanitizeComment(comment)
        return buildString {
            append(parts[0]).append(' ').append(blob)
            if (label.isNotEmpty()) append(' ').append(label)
        }
    }

    /**
     * A base64 body with optional `=` padding at the end. Deliberately a character check
     * rather than a decode: relabeling never needs the bytes, and a decode would throw on
     * exactly the half-pasted line this check exists to refuse.
     */
    private fun looksLikeBase64(blob: String): Boolean {
        val body = blob.trimEnd('=')
        return body.isNotEmpty() && body.all { it in BASE64_CHARS }
    }

    private fun privatePem(publicBlob: ByteArray, seed: ByteArray, point: ByteArray, label: String): String {
        // Two identical check integers: a reader proves it decrypted correctly by comparing them.
        val check = ByteArray(4).also { SecureRandom().nextBytes(it) }
        // OpenSSH stores the ed25519 private field as seed||public (64 bytes), not the seed alone.
        val privateSection = check + check +
            sshString(KEY_TYPE) + sshString(point) + sshString(seed + point) + sshString(label)
        val body = AUTH_MAGIC +
            sshString("none") + sshString("none") + sshString("") +
            uint32(1) + sshString(publicBlob) + sshString(privateSection + padding(privateSection.size))

        val base64 = Base64.getEncoder().encodeToString(body)
        return buildString {
            append(PEM_BEGIN).append('\n')
            var index = 0
            while (index < base64.length) {
                append(base64, index, minOf(index + BASE64_COLUMNS, base64.length)).append('\n')
                index += BASE64_COLUMNS
            }
            append(PEM_END).append('\n')
        }
    }

    /** OpenSSH pads the private section with 1, 2, 3, ... up to the cipher block size. */
    private fun padding(sectionSize: Int): ByteArray {
        val padLength = PAD_BLOCK - (sectionSize % PAD_BLOCK)
        return ByteArray(padLength) { index -> ((index + 1) and 0xFF).toByte() }
    }

    /** A length-prefixed SSH wire string. */
    private fun sshString(value: String): ByteArray = sshString(value.toByteArray(Charsets.UTF_8))

    private fun sshString(value: ByteArray): ByteArray = uint32(value.size) + value

    private fun uint32(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte(),
    )
}
