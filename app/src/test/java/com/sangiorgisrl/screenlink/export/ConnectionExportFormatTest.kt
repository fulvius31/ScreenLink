package com.sangiorgisrl.screenlink.export

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The export document's shape and its passphrase protection, checked on the
 * JVM. The crypto tests use a low iteration count (the real one is pinned
 * separately) so the suite stays fast; the round-trip property they verify is
 * the same one a user's phone would run at full strength.
 */
class ConnectionExportFormatTest {

    private companion object {
        /** Test-only KDF cost; [ExportCrypto.ITERATIONS] is pinned below. */
        const val TEST_ITERATIONS = 600_000
        const val EXPORTED_AT = "2026-12-09T14:03:11Z"
    }

    private val sampleConnection = ExportConnection(
        displayName = "Lab",
        username = "ops",
        host = "lab.example",
        port = 2222,
        screenSessionName = "work",
        password = null,
        keyIds = listOf(1L),
    )

    private val sampleKey = ExportKey(
        id = 1L,
        name = "ed25519",
        keyAlgo = "openssh",
        publicKey = "ssh-ed25519 AAAA... lab",
        privateKey = null,
        passphrase = null,
    )

    // --- document shape -------------------------------------------------------

    @Test
    fun `the plain document carries the versioned header`() {
        val json = JSONObject(
            ConnectionExportFormat.buildDocument(
                connections = listOf(sampleConnection),
                keys = listOf(sampleKey),
                exportedAt = EXPORTED_AT,
            )
        )
        assertEquals(ConnectionExportFormat.FORMAT_ID, json.getString("format"))
        assertEquals(ConnectionExportFormat.VERSION, json.getInt("version"))
        assertFalse(json.optBoolean("encrypted", true))
        assertEquals(EXPORTED_AT, json.getString("exportedAt"))
        assertEquals(1, json.getJSONArray("connections").length())
        assertEquals(1, json.getJSONArray("keys").length())
    }

    @Test
    fun `a connection round-trips its fields and its key reference`() {
        val json = JSONObject(
            ConnectionExportFormat.buildDocument(
                connections = listOf(sampleConnection),
                keys = listOf(sampleKey),
                exportedAt = EXPORTED_AT,
            )
        )
        val connection = json.getJSONArray("connections").getJSONObject(0)
        assertEquals("Lab", connection.getString("displayName"))
        assertEquals("ops", connection.getString("username"))
        assertEquals("lab.example", connection.getString("host"))
        assertEquals(2222, connection.getInt("port"))
        assertEquals("work", connection.getString("screenSessionName"))
        val keyRefs = connection.getJSONArray("keys")
        assertEquals(1, keyRefs.length())
        assertEquals(1L, keyRefs.getLong(0))

        val key = json.getJSONArray("keys").getJSONObject(0)
        assertEquals(1L, key.getLong("id"))
        assertEquals("ed25519", key.getString("name"))
        assertEquals("openssh", key.getString("keyAlgo"))
        assertEquals("ssh-ed25519 AAAA... lab", key.getString("publicKey"))
    }

    @Test
    fun `absent optionals are omitted, not written as null`() {
        val json = JSONObject(
            ConnectionExportFormat.buildDocument(
                connections = listOf(
                    sampleConnection.copy(screenSessionName = null, password = null),
                ),
                keys = listOf(sampleKey.copy(publicKey = null, privateKey = null, passphrase = null)),
                exportedAt = EXPORTED_AT,
            )
        )
        val connection = json.getJSONArray("connections").getJSONObject(0)
        assertFalse(connection.has("screenSessionName"))
        assertFalse(connection.has("password"))
        val key = json.getJSONArray("keys").getJSONObject(0)
        assertFalse(key.has("publicKey"))
        assertFalse(key.has("privateKey"))
        assertFalse(key.has("passphrase"))
    }

    @Test
    fun `an empty export is a valid document with empty lists`() {
        val json = JSONObject(
            ConnectionExportFormat.buildDocument(
                connections = emptyList(),
                keys = emptyList(),
                exportedAt = EXPORTED_AT,
            )
        )
        assertEquals(0, json.getJSONArray("connections").length())
        assertEquals(0, json.getJSONArray("keys").length())
    }

    @Test
    fun `secret fields appear only when the row carries them`() {
        val json = JSONObject(
            ConnectionExportFormat.buildDocument(
                connections = listOf(sampleConnection.copy(password = "hunter2")),
                keys = listOf(
                    sampleKey.copy(privateKey = "PEM-PRIVATE", passphrase = "key-pass"),
                ),
                exportedAt = EXPORTED_AT,
            )
        )
        assertEquals(
            "hunter2",
            json.getJSONArray("connections").getJSONObject(0).getString("password"),
        )
        val key = json.getJSONArray("keys").getJSONObject(0)
        assertEquals("PEM-PRIVATE", key.getString("privateKey"))
        assertEquals("key-pass", key.getString("passphrase"))
    }

    // --- passphrase protection --------------------------------------------------

    @Test
    fun `the production iteration count meets the OWASP recommendation`() {
        assertTrue(
            ExportCrypto.ITERATIONS >= 600_000,
            "PBKDF2-HMAC-SHA256 below 600k iterations is not acceptable for an offline secret file",
        )
    }

    @Test
    fun `seal then open returns the exact document`() {
        val document = ConnectionExportFormat.buildDocument(
            connections = listOf(sampleConnection),
            keys = listOf(sampleKey),
            exportedAt = EXPORTED_AT,
        )
        val envelope = ExportCrypto.seal(document, "correct horse".toCharArray(), TEST_ITERATIONS)
        val envelopeJson = JSONObject(envelope)
        assertTrue(envelopeJson.getBoolean("encrypted"))
        assertEquals(ExportCrypto.KDF, envelopeJson.getString("kdf"))
        assertEquals(ExportCrypto.CIPHER, envelopeJson.getString("cipher"))
        assertEquals(TEST_ITERATIONS, envelopeJson.getInt("iterations"))
        assertTrue(envelopeJson.getString("salt").isNotEmpty())
        assertTrue(envelopeJson.getString("iv").isNotEmpty())

        assertEquals(document, ExportCrypto.open(envelope, "correct horse".toCharArray()))
    }

    @Test
    fun `an envelope claiming absurd iterations is rejected before deriving`() {
        val envelope = JSONObject(
            ExportCrypto.seal(
                ConnectionExportFormat.buildDocument(emptyList(), emptyList(), EXPORTED_AT),
                "pass".toCharArray(),
                TEST_ITERATIONS,
            )
        )
        envelope.put("iterations", Int.MAX_VALUE)
        assertThrows(ExportDecryptException::class.java) {
            ExportCrypto.open(envelope.toString(), "pass".toCharArray())
        }
    }

    @Test
    fun `a wrong passphrase fails authentication instead of yielding garbage`() {
        val envelope = ExportCrypto.seal(
            ConnectionExportFormat.buildDocument(emptyList(), emptyList(), EXPORTED_AT),
            "right".toCharArray(),
            TEST_ITERATIONS,
        )
        assertThrows(ExportDecryptException::class.java) {
            ExportCrypto.open(envelope, "wrong".toCharArray())
        }
    }

    @Test
    fun `tampered ciphertext is rejected`() {
        val envelope = JSONObject(
            ExportCrypto.seal(
                ConnectionExportFormat.buildDocument(emptyList(), emptyList(), EXPORTED_AT),
                "pass".toCharArray(),
                TEST_ITERATIONS,
            )
        )
        val data = java.util.Base64.getDecoder().decode(envelope.getString("data"))
        data[0] = (data[0].toInt() xor 0xFF).toByte()
        envelope.put("data", java.util.Base64.getEncoder().encodeToString(data))

        assertThrows(ExportDecryptException::class.java) {
            ExportCrypto.open(envelope.toString(), "pass".toCharArray())
        }
    }

    @Test
    fun `two exports of the same document do not share salt, iv or ciphertext`() {
        val document = ConnectionExportFormat.buildDocument(
            connections = listOf(sampleConnection),
            keys = emptyList(),
            exportedAt = EXPORTED_AT,
        )
        val first = JSONObject(ExportCrypto.seal(document, "same".toCharArray(), TEST_ITERATIONS))
        val second = JSONObject(ExportCrypto.seal(document, "same".toCharArray(), TEST_ITERATIONS))
        assertNotEquals(first.getString("salt"), second.getString("salt"))
        assertNotEquals(first.getString("iv"), second.getString("iv"))
        assertNotEquals(first.getString("data"), second.getString("data"))
    }

    @Test
    fun `a non-ascii passphrase round-trips`() {
        val document = ConnectionExportFormat.buildDocument(
            connections = listOf(sampleConnection),
            keys = emptyList(),
            exportedAt = EXPORTED_AT,
        )
        val passphrase = "äöüß-日本語-🔐".toCharArray()
        val envelope = ExportCrypto.seal(document, passphrase, TEST_ITERATIONS)
        assertEquals(document, ExportCrypto.open(envelope, passphrase))
    }

    @Test
    fun `opening a plain document hands it back untouched`() {
        val document = ConnectionExportFormat.buildDocument(
            connections = listOf(sampleConnection),
            keys = emptyList(),
            exportedAt = EXPORTED_AT,
        )
        assertEquals(document, ExportCrypto.open(document, "ignored".toCharArray()))
    }

    @Test
    fun `an envelope for a foreign format is refused`() {
        val envelope = JSONObject(
            ExportCrypto.seal(
                ConnectionExportFormat.buildDocument(emptyList(), emptyList(), EXPORTED_AT),
                "pass".toCharArray(),
                TEST_ITERATIONS,
            )
        )
        envelope.put("format", "someone.elses.format")
        assertThrows(ExportDecryptException::class.java) {
            ExportCrypto.open(envelope.toString(), "pass".toCharArray())
        }
    }

    @Test
    fun `sealing with an empty passphrase is refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            ExportCrypto.seal("{}", CharArray(0), TEST_ITERATIONS)
        }
    }

    @Test
    fun `envelopes below the production iteration floor are rejected`() {
        val envelope = JSONObject(
            ExportCrypto.seal(
                ConnectionExportFormat.buildDocument(emptyList(), emptyList(), EXPORTED_AT),
                "pass".toCharArray(),
                TEST_ITERATIONS,
            )
        )
        envelope.put("iterations", 10_000)
        assertThrows(ExportDecryptException::class.java) {
            ExportCrypto.open(envelope.toString(), "pass".toCharArray())
        }
    }


    @Test
    fun `deeply nested JSON is rejected without a StackOverflowError`() {
        val nested = "[".repeat(200) + "1" + "]".repeat(200)
        val failure = assertThrows(ExportDecryptException::class.java) {
            ExportCrypto.open(nested, "pass".toCharArray())
        }
        assertTrue(failure is ExportDecryptException)
    }

    @Test
    fun `iterations above the ceiling and bad salt or IV sizes are rejected`() {
        val base = JSONObject(
            ExportCrypto.seal(
                ConnectionExportFormat.buildDocument(emptyList(), emptyList(), EXPORTED_AT),
                "pass".toCharArray(),
                TEST_ITERATIONS,
            )
        )
        val tooMany = JSONObject(base.toString()).put("iterations", ExportCrypto.MAX_IMPORT_ITERATIONS + 1)
        assertThrows(ExportDecryptException::class.java) {
            ExportCrypto.open(tooMany.toString(), "pass".toCharArray())
        }
        val badSalt = JSONObject(base.toString()).put(
            "salt",
            java.util.Base64.getEncoder().encodeToString(ByteArray(15)),
        )
        assertThrows(ExportDecryptException::class.java) {
            ExportCrypto.open(badSalt.toString(), "pass".toCharArray())
        }
        val badIv = JSONObject(base.toString()).put(
            "iv",
            java.util.Base64.getEncoder().encodeToString(ByteArray(11)),
        )
        assertThrows(ExportDecryptException::class.java) {
            ExportCrypto.open(badIv.toString(), "pass".toCharArray())
        }
    }

}