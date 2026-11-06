package com.sangiorgisrl.screenlink.ssh

import com.jcraft.jsch.JSch
import java.nio.ByteBuffer
import java.util.Base64
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A key the app generates has to be accepted by everything downstream on the same terms as
 * a key the user pastes in: JSch has to load it, OpenSSH has to read it, and the
 * `authorized_keys` line has to survive being pasted.
 *
 * So the checks below read the container back byte by byte instead of reusing the writer's
 * own helpers: a wrong field order, a missing NUL in the magic or a bad padding length
 * compiles, still loads in JSch (which is lenient), and then fails against a real server -
 * the worst possible place to find out.
 */
class SshKeyGeneratorTest {

    private data class Container(
        val magic: String,
        val cipher: String,
        val kdf: String,
        val kdfOptions: String,
        val keyCount: Int,
        val publicBlob: ByteArray,
        val check1: Int,
        val check2: Int,
        val keyType: String,
        val point: ByteArray,
        val privateField: ByteArray,
        val comment: String,
        val padding: ByteArray,
    )

    private fun pemBody(pem: String): ByteArray {
        val lines = pem.lines()
        assertEquals("-----BEGIN OPENSSH PRIVATE KEY-----", lines.first())
        assertEquals("-----END OPENSSH PRIVATE KEY-----", lines.last { it.isNotBlank() })
        val body = lines.drop(1).filter { it.isNotBlank() && !it.startsWith("-----") }
        assertTrue(
            body.all { it.length <= 70 },
            "OpenSSH wraps the base64 body at 70 columns, got ${body.map { it.length }}",
        )
        return Base64.getDecoder().decode(body.joinToString(""))
    }

    /** An independent reader of the `openssh-key-v1` container. */
    private fun parse(pem: String): Container {
        val buffer = ByteBuffer.wrap(pemBody(pem))
        val magic = String(ByteArray(15).also { buffer.get(it) }, Charsets.US_ASCII)
        val cipher = readString(buffer)
        val kdf = readString(buffer)
        val kdfOptions = readString(buffer)
        val keyCount = buffer.int
        val publicBlob = readBytes(buffer)

        val section = ByteBuffer.wrap(readBytes(buffer))
        val check1 = section.int
        val check2 = section.int
        val keyType = readString(section)
        val point = readBytes(section)
        val privateField = readBytes(section)
        val comment = readString(section)
        val padding = ByteArray(section.remaining()).also { section.get(it) }

        return Container(
            magic = magic,
            cipher = cipher,
            kdf = kdf,
            kdfOptions = kdfOptions,
            keyCount = keyCount,
            publicBlob = publicBlob,
            check1 = check1,
            check2 = check2,
            keyType = keyType,
            point = point,
            privateField = privateField,
            comment = comment,
            padding = padding,
        )
    }

    private fun readString(buffer: ByteBuffer) = String(readBytes(buffer), Charsets.UTF_8)

    private fun readBytes(buffer: ByteBuffer): ByteArray {
        val length = buffer.int
        assertTrue(length in 0..buffer.remaining(), "string length $length overruns the container")
        return ByteArray(length).also { buffer.get(it) }
    }

    private fun commentOf(publicKeyOpenSsh: String): String =
        publicKeyOpenSsh.removePrefix("${SshKeyGenerator.KEY_TYPE} ").substringAfter(' ')

    private fun generated(comment: String = "my phone") = SshKeyGenerator.generateEd25519(comment)

    @Test
    fun `the container is the unencrypted OpenSSH form holding one key`() {
        val container = parse(generated().privateKeyPem)
        assertEquals("openssh-key-v1\u0000", container.magic, "the magic is NUL-terminated")
        // No cipher and no KDF inside the file: what protects this secret is the Android
        // Keystore around the stored copy, not a second passphrase the user must remember.
        assertEquals("none", container.cipher)
        assertEquals("none", container.kdf)
        assertEquals("", container.kdfOptions)
        assertEquals(1, container.keyCount)
        assertEquals("ssh-ed25519", container.keyType)
        // The two check integers are how a reader proves it decoded the right thing.
        assertEquals(container.check1, container.check2)
    }

    @Test
    fun `the private section is padded the way OpenSSH pads it`() {
        val padding = parse(generated().privateKeyPem).padding
        assertTrue(padding.size in 1..8, "pad length must be 1..8, was ${padding.size}")
        assertEquals(
            List(padding.size) { index -> (index + 1).toByte() },
            padding.toList(),
            "OpenSSH pads with 1, 2, 3, ... up to the 8-byte block size",
        )
    }

    @Test
    fun `the seed and the point really are one ed25519 key pair`() {
        val container = parse(generated("pairing").privateKeyPem)
        assertEquals(32, container.point.size)
        // OpenSSH stores the ed25519 private field as seed||public, not the seed alone.
        assertEquals(64, container.privateField.size)
        assertTrue(
            container.privateField.copyOfRange(32, 64).contentEquals(container.point),
            "the point inside the private field must be the point the container advertises",
        )
        val seed = container.privateField.copyOfRange(0, 32)

        val message = "screenlink".toByteArray()
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(seed, 0))
        signer.update(message, 0, message.size)
        val signature = signer.generateSignature()
        val verifier = Ed25519Signer()
        verifier.init(false, Ed25519PublicKeyParameters(container.point, 0))
        verifier.update(message, 0, message.size)
        assertTrue(
            verifier.verifySignature(signature),
            "the generated seed does not sign for the generated point",
        )
    }

    @Test
    fun `the public line carries the same key as the container`() {
        val key = generated("my phone")
        val container = parse(key.privateKeyPem)
        assertEquals(
            "ssh-ed25519 ${Base64.getEncoder().encodeToString(container.publicBlob)} my phone",
            key.publicKeyOpenSsh,
        )
        // The blob on the wire is string(type) + string(point).
        val blob = ByteBuffer.wrap(container.publicBlob)
        assertEquals("ssh-ed25519", readString(blob))
        assertTrue(readBytes(blob).contentEquals(container.point))
    }

    @Test
    fun `a comment can never split the authorized_keys line`() {
        val key = generated("my\nphone\r\tkey")
        assertEquals(1, key.publicKeyOpenSsh.lines().size, "a newline would truncate the pasted entry")
        assertEquals("ssh-ed25519", key.publicKeyOpenSsh.substringBefore(' '))
        assertEquals("my phone key", commentOf(key.publicKeyOpenSsh))
        // The comment inside the container is the same single line, so `ssh-keygen -l -f`
        // reports the label the user typed.
        assertEquals("my phone key", parse(key.privateKeyPem).comment)

        // A long name is cut, not wrapped: wrapping would put a newline back into the line.
        val longComment = commentOf(generated("k".repeat(300)).publicKeyOpenSsh)
        assertEquals(SshKeyGenerator.MAX_COMMENT_CHARS, longComment.length)
        assertEquals(1, generated("k".repeat(300)).publicKeyOpenSsh.lines().size)
    }

    @Test
    fun `unicode line separators cannot smuggle themselves into the comment`() {
        // U+2028 / U+2029 are whitespace to Java but not to a `\s` regex, and line-based
        // readers (Python's splitlines, Java's \R, JavaScript) break a line on them. A key
        // named with one of these would otherwise hand the user an `authorized_keys` entry
        // that some tool silently truncates at the separator.
        val key = generated("line\u2028sep\u2029phone")
        assertEquals("line sep phone", commentOf(key.publicKeyOpenSsh))
        assertEquals("line sep phone", parse(key.privateKeyPem).comment)
        assertTrue(
            key.publicKeyOpenSsh.none { it.isISOControl() || (it.isWhitespace() && it != ' ') },
            "the public line must contain no separator other than the spaces between its three fields",
        )
    }

    @Test
    fun `truncating the comment cannot cut an emoji in half`() {
        // The cap is a character count, so it can land between the two halves of a
        // surrogate pair. A lone surrogate is not valid UTF-8: the container would store
        // '?' and the .pub line would carry a character no reader can decode.
        val key = generated("k".repeat(71) + "\uD83D\uDE00")
        val comment = commentOf(key.publicKeyOpenSsh)
        assertEquals(SshKeyGenerator.MAX_COMMENT_CHARS - 1, comment.length)
        assertTrue(comment.none { it.isSurrogate() }, "the comment holds a lone surrogate: $comment")
        assertEquals(comment, parse(key.privateKeyPem).comment, "container and .pub line must agree")

        // Dropping the half pair can uncover the space in front of it, and the comment runs
        // to the end of the authorized_keys line: a name that ends in an invisible gap is
        // pasted, compared and edited by hand, and nothing shows the difference.
        val spaceFirst = generated("k".repeat(70) + " \uD83D\uDE00 tail")
        val trimmed = commentOf(spaceFirst.publicKeyOpenSsh)
        assertEquals("k".repeat(70), trimmed, "the comment must not end in a space")
        assertEquals(trimmed, parse(spaceFirst.privateKeyPem).comment, "container and .pub line must agree")
        assertEquals(1, spaceFirst.publicKeyOpenSsh.lines().size)
    }

    @Test
    fun `every generation is a different key`() {
        val first = generated()
        val second = generated()
        assertNotEquals(first.publicKeyOpenSsh, second.publicKeyOpenSsh)
        assertNotEquals(first.privateKeyPem, second.privateKeyPem)
        assertNotEquals(parse(first.privateKeyPem).check1, parse(second.privateKeyPem).check1)
    }

    @Test
    fun `relabeling a generated public line moves only the label`() {
        // Renaming the key in the form has to rename the line the user pastes on the server,
        // or the card keeps offering a key labelled with the old name.
        val key = generated("phone")
        val relabeled = SshKeyGenerator.relabelComment(key.publicKeyOpenSsh, "phone by ana")
        assertEquals("ssh-ed25519 ${blobOf(key.publicKeyOpenSsh)} phone by ana", relabeled)
        // The blob IS the key: nothing but the trailing label may move.
        assertEquals(blobOf(key.publicKeyOpenSsh), blobOf(relabeled))
        assertEquals(
            SshKeyGenerator.relabelComment(relabeled, "phone by ana"),
            relabeled,
            "relabeling twice must not accumulate labels",
        )
    }

    @Test
    fun `relabeling follows the same one-line rules as generating`() {
        val key = generated("phone")
        // No name left: a line with no comment, exactly as a key generated without a label.
        val unnamed = SshKeyGenerator.relabelComment(key.publicKeyOpenSsh, "   ")
        assertEquals(2, unnamed.split(' ').size, "a blank name must drop the comment, not leave a gap: $unnamed")
        // A name with separators in it still cannot split the authorized_keys entry.
        val relabeled = SshKeyGenerator.relabelComment(key.publicKeyOpenSsh, "work\nserver\u2028desk")
        assertEquals(1, relabeled.lines().size)
        assertEquals("work server desk", commentOf(relabeled))
        assertEquals(blobOf(key.publicKeyOpenSsh), blobOf(relabeled))
    }

    @Test
    fun `a public line this app cannot prove is left exactly as it was`() {
        // Relabeling is only ever allowed on a line this app can read as a key: rewriting
        // anything else would mean inventing a public key line it cannot verify.
        for (foreign in listOf(
            "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABgQ user@server",
            "ssh-ed25519",
            "ssh-ed25519 !!notbase64",
            "---- BEGIN SSH2 PUBLIC KEY ----",
            "",
        )) {
            assertEquals(foreign, SshKeyGenerator.relabelComment(foreign, "renamed"), "rewrote: $foreign")
        }
        // A padded blob (another tool's output) is still a key line, and is relabeled.
        val blob = blobOf(generated("phone").publicKeyOpenSsh)
        assertEquals(
            "ssh-ed25519 $blob== renamed",
            SshKeyGenerator.relabelComment("ssh-ed25519 $blob== old", "renamed"),
        )
    }

    private fun blobOf(publicKeyOpenSsh: String): String =
        publicKeyOpenSsh.removePrefix("${SshKeyGenerator.KEY_TYPE} ").substringBefore(' ')

    @Test
    fun `the app can import what it generates`() {
        val pem = generated("import me").privateKeyPem
        assertTrue(
            KeyValidation.validate("import me", pem, "") is KeyValidationResult.Valid,
            "JSch has to accept the generated key with no passphrase",
        )
        assertEquals("openssh", KeyValidation.keyAlgoTag(pem))
    }

    @Test
    fun `the connect path can load what the form generates`() {
        // Saving validates with KeyPair.load; AUTHENTICATING goes through
        // JSch.addIdentity(name, prvkey, null, passphrase), which builds an IdentityFile
        // from the private half alone - a different code path, and the one that decides
        // whether the user logs in with a key or silently falls back to a password.
        val pem = generated("connect me").privateKeyPem
        val jsch = JSch()
        jsch.addIdentity("connect me", pem.toByteArray(Charsets.UTF_8), null, null)
        assertEquals(listOf("connect me"), jsch.getIdentityNames())
        jsch.removeAllIdentity()
    }
}
