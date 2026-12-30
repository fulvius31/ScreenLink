package com.sangiorgisrl.screenlink.export

import com.sangiorgisrl.screenlink.data.ConnectionDao
import com.sangiorgisrl.screenlink.data.ConnectionEntity
import com.sangiorgisrl.screenlink.data.ConnectionKeyCrossRef
import com.sangiorgisrl.screenlink.data.ConnectionRepository
import com.sangiorgisrl.screenlink.data.SshKeyDao
import com.sangiorgisrl.screenlink.data.SshKeyEntity
import com.sangiorgisrl.screenlink.security.CryptoService
import com.sangiorgisrl.screenlink.security.SecretDecryptionException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The exporter on top of the repository, with the same in-memory DAO fakes the
 * repository tests use. What matters here is the contract between the two:
 * plain exports must never contain a secret (and must not even decrypt one),
 * encrypted exports must contain exactly the secrets the user saved, and a
 * key shared by several connections must be exported once.
 */
class ConnectionExporterTest {

    private companion object {
        /** Keeps the encrypted-export tests fast; see ExportCrypto.ITERATIONS. */
        const val TEST_ITERATIONS = 600_000
        const val PASSPHRASE = "export-passphrase"
        const val SEED_PEM =
            "-----BEGIN OPENSSH PRIVATE KEY-----\nAAAAAC3NzaC1lZDI1NTE5AAAA\n-----END OPENSSH PRIVATE KEY-----"
    }

    private class FakeConnectionDao : ConnectionDao {
        private val rows = LinkedHashMap<Long, ConnectionEntity>()
        private val stream = MutableStateFlow(emptyList<ConnectionEntity>())
        private var nextId = 1L

        override fun observeAll(): Flow<List<ConnectionEntity>> = stream

        override suspend fun getById(id: Long): ConnectionEntity? = rows[id]

        override suspend fun count(): Int = rows.size

        override suspend fun insert(connection: ConnectionEntity): Long {
            val id = if (connection.id == 0L) nextId++ else connection.id
            rows[id] = connection.copy(id = id)
            stream.value = rows.values.toList()
            return id
        }

        override suspend fun update(connection: ConnectionEntity): Int =
            if (rows.containsKey(connection.id)) {
                rows[connection.id] = connection
                stream.value = rows.values.toList()
                1
            } else {
                0
            }

        override suspend fun delete(connection: ConnectionEntity) {
            rows.remove(connection.id)
            stream.value = rows.values.toList()
        }
    }

    private class FakeSshKeyDao : SshKeyDao {
        val refs = mutableListOf<ConnectionKeyCrossRef>()
        private val rows = LinkedHashMap<Long, SshKeyEntity>()
        private val stream = MutableStateFlow(emptyList<SshKeyEntity>())
        private var nextId = 1L

        override fun observeAll(): Flow<List<SshKeyEntity>> = stream

        override suspend fun getById(id: Long): SshKeyEntity? = rows[id]

        override suspend fun insert(key: SshKeyEntity): Long {
            val id = if (key.id == 0L) nextId++ else key.id
            rows[id] = key.copy(id = id)
            stream.value = rows.values.toList()
            return id
        }

        override suspend fun update(key: SshKeyEntity): Int {
            if (!rows.containsKey(key.id)) return 0
            rows[key.id] = key
            stream.value = rows.values.toList()
            return 1
        }

        override suspend fun delete(key: SshKeyEntity) {
            rows.remove(key.id)
            stream.value = rows.values.toList()
        }

        override suspend fun getKeysForConnection(connectionId: Long): List<SshKeyEntity> =
            refs.filter { it.connectionId == connectionId }.mapNotNull { rows[it.keyId] }

        override suspend fun getKeyIdsForConnection(connectionId: Long): List<Long> =
            refs.filter { it.connectionId == connectionId }.map { it.keyId }

        override suspend fun clearConnectionKeys(connectionId: Long) {
            refs.removeAll { it.connectionId == connectionId }
        }

        override suspend fun deleteConnectionKeysByKeyId(keyId: Long) {
            refs.removeAll { it.keyId == keyId }
        }

        override suspend fun insertCrossRef(ref: ConnectionKeyCrossRef) {
            refs.add(ref)
        }
    }

    /** Reversible stand-in for the Keystore, as in the repository tests. */
    private object FakeCrypto : CryptoService {
        override fun encrypt(plain: String): String = if (plain.isEmpty()) "" else "enc:$plain"
        override fun decrypt(encoded: String): String = encoded.removePrefix("enc:")
    }

    /** A crypto whose decryption always fails, as after a lost Keystore key. */
    private object BrokenCrypto : CryptoService {
        override fun encrypt(plain: String): String = plain
        override fun decrypt(encoded: String): String = throw SecretDecryptionException()
    }

    private fun repo(crypto: CryptoService = FakeCrypto): ConnectionRepository =
        ConnectionRepository(FakeConnectionDao(), FakeSshKeyDao(), crypto)

    /** Saves one connection with a password and one attached key. */
    private suspend fun ConnectionRepository.seed(): Pair<Long, Long> {
        val keyId = saveKey("ed25519", SEED_PEM, "ssh-ed25519 AAAA... lab", "key-pass")
        val connectionId = save(
            id = 0L,
            displayName = "Lab",
            username = "ops",
            host = "lab.example",
            port = 2222,
            passwordPlain = "hunter2",
            screenSessionName = "work",
            keyIds = listOf(keyId),
        )
        return connectionId to keyId
    }

    // --- plain export ----------------------------------------------------------

    @Test
    fun `a plain export carries the server and the key metadata, and no secrets`() = runBlocking {
        val repository = repo()
        repository.seed()

        val json = JSONObject(ConnectionExporter(repository).buildPlainDocument())
        assertFalse(json.optBoolean("encrypted", true))

        val connection = json.getJSONArray("connections").getJSONObject(0)
        assertEquals("Lab", connection.getString("displayName"))
        assertEquals("ops", connection.getString("username"))
        assertEquals("lab.example", connection.getString("host"))
        assertEquals(2222, connection.getInt("port"))
        assertEquals("work", connection.getString("screenSessionName"))
        assertFalse(connection.has("password"), "a plain export must never carry the password")

        val key = json.getJSONArray("keys").getJSONObject(0)
        assertEquals("ed25519", key.getString("name"))
        assertEquals("openssh", key.getString("keyAlgo"))
        assertEquals("ssh-ed25519 AAAA... lab", key.getString("publicKey"))
        assertFalse(key.has("privateKey"), "a plain export must never carry the private key")
        assertFalse(key.has("passphrase"), "a plain export must never carry the passphrase")
    }

    @Test
    fun `a plain export works even when decryption is broken`() = runBlocking {
        // BrokenCrypto fails every decryption. A plain export must never ask
        // for a secret, so building one on top of this repository proves the
        // plain path is decryption-free.
        val repository = repo(crypto = BrokenCrypto)
        val keyId = repository.saveKey("ed25519", "PEM-PRIVATE", null, "")
        repository.save(
            id = 0L, displayName = "Lab", username = "ops", host = "lab", port = 22,
            passwordPlain = "hunter2", screenSessionName = null, keyIds = listOf(keyId),
        )

        val json = JSONObject(ConnectionExporter(repository).buildPlainDocument())
        assertEquals(1, json.getJSONArray("connections").length())
        assertEquals(1, json.getJSONArray("keys").length())
        assertFalse(json.getJSONArray("connections").getJSONObject(0).has("password"))
    }

    @Test
    fun `an empty database exports a valid empty document`() = runBlocking {
        val json = JSONObject(ConnectionExporter(repo()).buildPlainDocument())
        assertEquals(0, json.getJSONArray("connections").length())
        assertEquals(0, json.getJSONArray("keys").length())
    }

    @Test
    fun `a connection without a password exports no password field`() = runBlocking {
        val repository = repo()
        repository.save(
            id = 0L, displayName = "Lab", username = "ops", host = "lab", port = 22,
            passwordPlain = "", screenSessionName = null,
        )

        val json = JSONObject(
            ConnectionExporter(repository).buildEncryptedDocument(
                PASSPHRASE.toCharArray(),
                TEST_ITERATIONS,
            )
        )
        val document = JSONObject(ExportCrypto.open(json.toString(), PASSPHRASE.toCharArray()))
        val connection = document.getJSONArray("connections").getJSONObject(0)
        assertFalse(connection.has("password"))
    }

    // --- encrypted export ------------------------------------------------------

    @Test
    fun `an encrypted export carries the secrets and opens with the passphrase`() = runBlocking {
        val repository = repo()
        repository.seed()

        val envelope = ConnectionExporter(repository).buildEncryptedDocument(
            PASSPHRASE.toCharArray(),
            TEST_ITERATIONS,
        )
        val document = JSONObject(
            ExportCrypto.open(envelope, PASSPHRASE.toCharArray())
        )
        assertEquals("hunter2", document.getJSONArray("connections").getJSONObject(0).getString("password"))
        val key = document.getJSONArray("keys").getJSONObject(0)
        assertEquals(SEED_PEM, key.getString("privateKey"))
        assertEquals("key-pass", key.getString("passphrase"))
    }

    @Test
    fun `an encrypted export needs the right passphrase like any envelope`() = runBlocking {
        val repository = repo()
        repository.seed()

        val envelope = ConnectionExporter(repository).buildEncryptedDocument(
            PASSPHRASE.toCharArray(),
            TEST_ITERATIONS,
        )
        assertThrows(ExportDecryptException::class.java) {
            ExportCrypto.open(envelope, "wrong".toCharArray())
        }
    }

    @Test
    fun `a lost keystore key surfaces as a decryption failure, not a half-empty export`() {
        val repository = repo(crypto = BrokenCrypto)
        runBlocking {
            repository.save(
                id = 0L, displayName = "Lab", username = "ops", host = "lab", port = 22,
                passwordPlain = "hunter2", screenSessionName = null,
            )
        }

        assertThrows(SecretDecryptionException::class.java) {
            runBlocking {
                ConnectionExporter(repository).buildEncryptedDocument(
                    PASSPHRASE.toCharArray(),
                    TEST_ITERATIONS,
                )
            }
        }
    }

    // --- key sharing and scope --------------------------------------------------

    @Test
    fun `a key attached to two connections is exported once and referenced by both`() = runBlocking {
        val repository = repo()
        val keyId = repository.saveKey("shared", "PEM-SHARED", "ssh-rsa AAAA... shared", "")
        val first = repository.save(
            id = 0L, displayName = "A", username = "ops", host = "a", port = 22,
            passwordPlain = "", screenSessionName = null, keyIds = listOf(keyId),
        )
        repository.save(
            id = 0L, displayName = "B", username = "ops", host = "b", port = 22,
            passwordPlain = "", screenSessionName = null, keyIds = listOf(keyId),
        )

        val json = JSONObject(ConnectionExporter(repository).buildPlainDocument())
        assertEquals(1, json.getJSONArray("keys").length(), "a shared key must be exported once")
        val sharedLocalId = json.getJSONArray("keys").getJSONObject(0).getLong("id")

        val connections = json.getJSONArray("connections")
        assertEquals(2, connections.length())
        for (index in 0 until connections.length()) {
            val refs = connections.getJSONObject(index).getJSONArray("keys")
            assertEquals(1, refs.length())
            assertEquals(sharedLocalId, refs.getLong(0))
        }
        assertTrue(first > 0L)
    }

    @Test
    fun `a key attached to no connection is not exported`() = runBlocking {
        val repository = repo()
        repository.saveKey("orphan", "PEM-ORPHAN", null, "")
        repository.save(
            id = 0L, displayName = "Lab", username = "ops", host = "lab", port = 22,
            passwordPlain = "", screenSessionName = null,
        )

        val json = JSONObject(ConnectionExporter(repository).buildPlainDocument())
        assertEquals(0, json.getJSONArray("keys").length())
    }
}