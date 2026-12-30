package com.sangiorgisrl.screenlink.export

import com.sangiorgisrl.screenlink.data.ConnectionDao
import com.sangiorgisrl.screenlink.data.ConnectionEntity
import com.sangiorgisrl.screenlink.data.ConnectionKeyCrossRef
import com.sangiorgisrl.screenlink.data.ConnectionRepository
import com.sangiorgisrl.screenlink.data.SshKeyDao
import com.sangiorgisrl.screenlink.data.SshKeyEntity
import com.sangiorgisrl.screenlink.security.CryptoService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The importer on top of the repository, with the same in-memory DAO fakes the
 * exporter tests use. What matters here is the round trip (a document this app
 * exported must come back with every field, including the secrets of an
 * encrypted file, and with key references remapped to THIS device's row ids),
 * the rejection rules for files that are not importable, and the no-op rule
 * that makes importing the same file twice harmless.
 */
class ConnectionImporterTest {

    private companion object {
        /** Production PBKDF2 count; the import floor requires at least this. */
        const val TEST_ITERATIONS = ExportCrypto.ITERATIONS
        const val PASSPHRASE = "import-passphrase"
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

    /** Reversible stand-in for the Keystore, as in the exporter tests. */
    private object FakeCrypto : CryptoService {
        override fun encrypt(plain: String): String = if (plain.isEmpty()) "" else "enc:$plain"
        override fun decrypt(encoded: String): String = encoded.removePrefix("enc:")
    }

    private fun repo(): ConnectionRepository =
        ConnectionRepository(FakeConnectionDao(), FakeSshKeyDao(), FakeCrypto)

    /** Builds a document with the given raw connections/keys arrays. */
    private fun document(connectionsJson: String, keysJson: String = "[]"): String =
        """
        {
          "format": "screenlink.connections",
          "version": 1,
          "encrypted": false,
          "exportedAt": "2026-12-10T00:00:00Z",
          "connections": $connectionsJson,
          "keys": $keysJson
        }
        """.trimIndent()

    private fun connectionJson(
        displayName: String = "Lab",
        username: String = "ops",
        host: String = "lab.example",
        port: Int = 2222,
        extra: String = "",
    ): String = """
        {
          "displayName": "$displayName",
          "username": "$username",
          "host": "$host",
          "port": $port,
          "keys": []
          $extra
        }
        """.trimIndent()

    /** Seeds a source repository with one connection and one attached key. */
    private suspend fun ConnectionRepository.seed(): Long {
        val keyId = saveKey("ed25519", SEED_PEM, "ssh-ed25519 AAAA... lab", "key-pass")
        return save(
            id = 0L,
            displayName = "Lab",
            username = "ops",
            host = "lab.example",
            port = 2222,
            passwordPlain = "hunter2",
            screenSessionName = "work",
            keyIds = listOf(keyId),
        )
    }

    // --- round trips ---------------------------------------------------------

    @Test
    fun `a plain export round trips into a fresh database`() = runBlocking {
        val source = repo()
        source.seed()
        val file = ConnectionExporter(source).buildPlainDocument()

        val target = repo()
        val summary = ConnectionImporter(target).importFile(file, null)

        assertEquals(1, summary.connectionsImported)
        assertEquals(0, summary.connectionsSkipped)
        assertEquals(1, summary.keysImported)

        val connection = target.connections.first().single()
        assertEquals("Lab", connection.displayName)
        assertEquals("ops", connection.username)
        assertEquals("lab.example", connection.host)
        assertEquals(2222, connection.port)
        assertEquals("work", connection.screenSessionName)
        // A plain export carries no password, so the imported row has none
        // (the SSH layer reads "no password" as the empty string).
        assertEquals("", target.getSshConnection(connection.id)?.password)
        // No fingerprint travels in an export: the import is first contact.
        assertNull(connection.serverFingerprint)

        val key = target.sshKeys.first().single()
        assertEquals("ed25519", key.name)
        assertEquals("openssh", key.keyAlgo)
        assertEquals("ssh-ed25519 AAAA... lab", key.publicKey)
        // The connection points at the NEW row id, not the document's local id.
        assertEquals(listOf(key.id), target.getKeyIdsForConnection(connection.id))
    }

    @Test
    fun `an encrypted export round trips with every secret`() = runBlocking {
        val source = repo()
        source.seed()
        val envelope = ConnectionExporter(source).buildEncryptedDocument(
            PASSPHRASE.toCharArray(),
            TEST_ITERATIONS,
        )

        val target = repo()
        ConnectionImporter(target).importFile(envelope, PASSPHRASE.toCharArray())

        val connection = target.connections.first().single()
        assertEquals("hunter2", target.getSshConnection(connection.id)?.password)

        val key = target.sshKeys.first().single()
        val credential = target.getSshKey(key.id)
        assertEquals(SEED_PEM, credential?.privateKey)
        assertEquals("key-pass", credential?.passphrase)
        assertEquals(listOf(key.id), target.getKeyIdsForConnection(connection.id))
    }

    @Test
    fun `an encrypted file with the wrong passphrase is refused`() = runBlocking {
        val source = repo()
        source.seed()
        val envelope = ConnectionExporter(source).buildEncryptedDocument(
            PASSPHRASE.toCharArray(),
            TEST_ITERATIONS,
        )

        assertThrows(ExportDecryptException::class.java) {
            runBlocking {
                ConnectionImporter(repo()).importFile(envelope, "wrong".toCharArray())
            }
        }
    }

    @Test
    fun `an encrypted file without a passphrase is refused`() = runBlocking {
        val source = repo()
        source.seed()
        val envelope = ConnectionExporter(source).buildEncryptedDocument(
            PASSPHRASE.toCharArray(),
            TEST_ITERATIONS,
        )

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                ConnectionImporter(repo()).importFile(envelope, null)
            }
        }
    }

    @Test
    fun `imported key references are remapped to the receiving database ids`() = runBlocking {
        // The document's local key id is 1; the target database already holds a
        // key (row id 1), so the imported one MUST land on row id 2. A naive
        // importer that trusted the document's ids would overwrite the seed.
        val source = repo()
        source.seed()
        val file = ConnectionExporter(source).buildPlainDocument()

        val target = repo()
        target.saveKey("already-here", "PEM-LOCAL", "ssh-ed25519 AAAA... local", "")
        ConnectionImporter(target).importFile(file, null)

        val importedKey = target.sshKeys.first().single { it.name == "ed25519" }
        assertEquals(2L, importedKey.id, "the local id must never leak into row ids")
        val connection = target.connections.first().single()
        assertEquals(listOf(importedKey.id), target.getKeyIdsForConnection(connection.id))
    }

    // --- idempotence ---------------------------------------------------------

    @Test
    fun `importing the same file twice is a no-op the second time`() = runBlocking {
        val source = repo()
        source.seed()
        val file = ConnectionExporter(source).buildPlainDocument()

        val target = repo()
        val importer = ConnectionImporter(target)
        val first = importer.importFile(file, null)
        val second = importer.importFile(file, null)

        assertEquals(1, first.connectionsImported)
        assertEquals(0, first.connectionsSkipped)
        assertEquals(0, second.connectionsImported)
        assertEquals(1, second.connectionsSkipped, "the saved endpoint must be skipped")
        assertEquals(0, second.keysImported)

        assertEquals(1, target.connections.first().size)
        assertEquals(1, target.sshKeys.first().size)
    }

    @Test
    fun `a duplicate endpoint inside one file is imported once`() = runBlocking {
        val duplicate = connectionJson(host = "lab.example")
        val file = document("[$duplicate, $duplicate]")

        val summary = ConnectionImporter(repo()).importFile(file, null)

        assertEquals(1, summary.connectionsImported)
        assertEquals(1, summary.connectionsSkipped)
    }

    @Test
    fun `the same public key listed twice in one document is created once`() = runBlocking {
        val keys = """
            [
              { "id": 1, "name": "first", "keyAlgo": "openssh", "publicKey": "ssh-ed25519 AAAA... same" },
              { "id": 2, "name": "second", "keyAlgo": "openssh", "publicKey": "ssh-ed25519 AAAA... same" }
            ]
        """.trimIndent()
        val connections = """
            [
              { "displayName": "A", "username": "ops", "host": "a.example", "port": 22, "keys": [1, 2] }
            ]
        """.trimIndent()

        val target = repo()
        val summary = ConnectionImporter(target).importFile(document(connections, keys), null)

        assertEquals(1, summary.keysImported)
        assertEquals(1, target.sshKeys.first().size)
        val connection = target.connections.first().single()
        assertEquals(
            listOf(target.sshKeys.first().single().id),
            target.getKeyIdsForConnection(connection.id),
        )
    }

    @Test
    fun `a key without a public half is imported and can never be matched later`() = runBlocking {
        val keys = """
            [ { "id": 1, "name": "nopub", "keyAlgo": "rsa" } ]
        """.trimIndent()
        val connections = """
            [ { "displayName": "A", "username": "ops", "host": "a.example", "port": 22, "keys": [1] } ]
        """.trimIndent()

        val target = repo()
        val summary = ConnectionImporter(target).importFile(document(connections, keys), null)
        assertEquals(1, summary.keysImported)

        val key = target.sshKeys.first().single()
        assertEquals("nopub", key.name)
        // No public half means nothing to match on, so a re-import creates a
        // second row instead of reusing - the documented, harmless trade-off.
        val second = ConnectionImporter(target).importFile(document(connections, keys), null)
        assertEquals(1, second.keysImported)
    }

    // --- rejection rules ------------------------------------------------------

    @Test
    fun `inspect tells a plain document from a sealed envelope`() {
        val plain = document("[]")
        assertEquals(ImportFileKind.Plain, ConnectionImportFormat.inspect(plain))

        val envelope = ExportCrypto.seal(
            ConnectionExportFormat.buildDocument(emptyList(), emptyList(), "now"),
            PASSPHRASE.toCharArray(),
            TEST_ITERATIONS,
        )
        assertEquals(ImportFileKind.Sealed, ConnectionImportFormat.inspect(envelope))
    }

    @Test
    fun `garbage is not a ScreenLink file`() {
        assertThrows(ConnectionImportException::class.java) {
            ConnectionImportFormat.inspect("this is not JSON")
        }
        val wrongFamily = document("[]").replace("screenlink.connections", "other.file")
        val failure = assertThrows(ConnectionImportException::class.java) {
            ConnectionImportFormat.inspect(wrongFamily)
        }
        assertEquals(ImportFileProblem.NOT_A_SCREENLINK_FILE, failure.problem)
    }

    @Test
    fun `a future version is refused`() {
        val doc = JSONObject(document("[]"))
        doc.put("version", ConnectionExportFormat.VERSION + 1)
        val failure = assertThrows(ConnectionImportException::class.java) {
            ConnectionImportFormat.parse(doc.toString())
        }
        assertEquals(ImportFileProblem.UNSUPPORTED_VERSION, failure.problem)
    }

    @Test
    fun `a connection with a blank host is malformed`() {
        val file = document("""[ { "displayName": "Lab", "username": "ops", "host": "  ", "port": 22, "keys": [] } ]""")
        val failure = assertThrows(ConnectionImportException::class.java) {
            ConnectionImportFormat.parse(file)
        }
        assertEquals(ImportFileProblem.MALFORMED, failure.problem)
    }

    @Test
    fun `a connection with an out-of-range port is malformed`() {
        val file = document(connectionJson(port = 70000))
        val failure = assertThrows(ConnectionImportException::class.java) {
            ConnectionImportFormat.parse(file)
        }
        assertEquals(ImportFileProblem.MALFORMED, failure.problem)
    }

    @Test
    fun `a connection pointing at a key the document does not carry is malformed`() {
        val file = document("""[ { "displayName": "Lab", "username": "ops", "host": "lab", "port": 22, "keys": [7] } ]""")
        val failure = assertThrows(ConnectionImportException::class.java) {
            ConnectionImportFormat.parse(file)
        }
        assertEquals(ImportFileProblem.MALFORMED, failure.problem)
    }

    @Test
    fun `duplicate local key ids are malformed`() {
        val keys = """
            [
              { "id": 1, "name": "a", "keyAlgo": "openssh" },
              { "id": 1, "name": "b", "keyAlgo": "openssh" }
            ]
        """.trimIndent()
        val failure = assertThrows(ConnectionImportException::class.java) {
            ConnectionImportFormat.parse(document("[]", keys))
        }
        assertEquals(ImportFileProblem.MALFORMED, failure.problem)
    }

    @Test
    fun `an empty document imports nothing`() = runBlocking {
        val summary = ConnectionImporter(repo()).importFile(document("[]"), null)
        assertEquals(0, summary.connectionsImported)
        assertEquals(0, summary.connectionsSkipped)
        assertEquals(0, summary.keysImported)
    }

    @Test
    fun `a screen session name with control characters is sanitized on parse`() {
        val file = document(
            """[ { "displayName": "Lab", "username": "ops", "host": "lab", "port": 22, "screenSessionName": "work\r\n", "keys": [] } ]""",
        )
        val parsed = ConnectionImportFormat.parse(file)
        assertEquals("work", parsed.connections.single().screenSessionName)
        assertTrue(parsed.connections.single().keyIds.isEmpty())
    }

    @Test
    fun `a duplicate public key later in the file fills in a missing private half`() = runBlocking {
        val keys = """
            [
              { "id": 1, "name": "placeholder", "keyAlgo": "openssh", "publicKey": "ssh-ed25519 AAAA test" },
              { "id": 2, "name": "with-secret", "keyAlgo": "openssh", "publicKey": "ssh-ed25519 AAAA test",
                "privateKey": "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----",
                "passphrase": "key-pass" }
            ]
        """.trimIndent()
        val connections = """
            [ { "displayName": "A", "username": "ops", "host": "a.example", "port": 22, "keys": [1, 2] } ]
        """.trimIndent()
        val target = repo()
        val summary = ConnectionImporter(target).importFile(document(connections, keys), null)
        assertEquals(1, target.sshKeys.first().size)
        val stored = target.sshKeys.first().single()
        assertTrue(target.hasPrivateKey(stored))
        assertEquals(
            "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----",
            target.getSshKey(stored.id)?.privateKey,
        )
        assertEquals("key-pass", target.getSshKey(stored.id)?.passphrase)
        assertEquals("openssh", stored.keyAlgo)
        assertEquals(1, summary.keysImported)
        val connection = target.connections.first().single()
        assertEquals(listOf(stored.id), target.getKeyIdsForConnection(connection.id))
    }

    @Test
    fun `bounded reader refuses an oversized file`() {
        val failure = assertThrows(ConnectionImportException::class.java) {
            ConnectionImporter.readBoundedUtf8(
                "0123456789".byteInputStream(),
                maxBytes = 5,
            )
        }
        assertEquals(ImportFileProblem.TOO_LARGE, failure.problem)
    }

    @Test
    fun `oversized documents are refused`() {
        val oversized = "x".repeat(ConnectionImportFormat.MAX_DOCUMENT_CHARS + 1)
        val failure = assertThrows(ConnectionImportException::class.java) {
            ConnectionImportFormat.parse(oversized)
        }
        assertEquals(ImportFileProblem.TOO_LARGE, failure.problem)
    }


    @Test
    fun `inspect rejects an oversized file as TOO_LARGE`() {
        val oversized = "x".repeat(ConnectionImportFormat.MAX_DOCUMENT_CHARS + 1)
        val failure = assertThrows(ConnectionImportException::class.java) {
            ConnectionImportFormat.inspect(oversized)
        }
        assertEquals(ImportFileProblem.TOO_LARGE, failure.problem)
    }

    @Test
    fun `too many connections or oversized fields report TOO_LARGE`() {
        val manyConnections = (0..ConnectionImportFormat.MAX_CONNECTIONS).joinToString(",") {
            """{ "displayName": "c$it", "username": "ops", "host": "h$it", "port": 22, "keys": [] }"""
        }
        assertEquals(
            ImportFileProblem.TOO_LARGE,
            assertThrows(ConnectionImportException::class.java) {
                ConnectionImportFormat.parse(document("[$manyConnections]"))
            }.problem,
        )
        val longHost = connectionJson(host = "h".repeat(ConnectionImportFormat.MAX_TEXT_FIELD_CHARS + 1))
        assertEquals(
            ImportFileProblem.TOO_LARGE,
            assertThrows(ConnectionImportException::class.java) {
                ConnectionImportFormat.parse(document("[$longHost]"))
            }.problem,
        )
    }

    @Test
    fun `deeply nested JSON is rejected without StackOverflowError`() {
        val nested = "[".repeat(200) + "1" + "]".repeat(200)
        assertEquals(
            ImportFileProblem.MALFORMED,
            assertThrows(ConnectionImportException::class.java) {
                ConnectionImportFormat.inspect(nested)
            }.problem,
        )
    }

    @Test
    fun `bounded reader accepts exactly the limit`() {
        val text = "0123456789"
        assertEquals(text, ConnectionImporter.readBoundedUtf8(text.byteInputStream(), maxBytes = 10))
    }

}