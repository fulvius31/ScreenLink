package com.sangiorgisrl.screenlink.export

import com.sangiorgisrl.screenlink.data.ConnectionRepository
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.flow.first

/** What one import run did to the database. */
data class ImportSummary(
    val connectionsImported: Int,
    val connectionsSkipped: Int,
    val keysImported: Int,
)

/**
 * Writes a parsed export document into the repository: keys first, then the
 * connections that reference them.
 *
 * Two rules keep re-imports safe:
 *  - a connection whose endpoint (host, port, username) is already saved is
 *    skipped, never duplicated, so importing the same file twice is a no-op
 *    the second time;
 *  - a key whose public half matches a saved key is reused, not recreated, so
 *    a second import attaches connections to the keys that already exist.
 * Keys without a public half cannot be matched safely (matching them would
 * mean decrypting every stored key), so they are created again - harmless,
 * since the duplicate is unused until its private half is re-entered.
 *
 * Writes go through the repository, which stays the only encryption site: an
 * encrypted export's secrets are re-encrypted under this device's Keystore key
 * here, exactly like a form save. A run is not one transaction - the repository
 * writes row by row - but because both rules above are idempotent, a run that
 * failed halfway recovers by simply importing the file again.
 */
class ConnectionImporter(private val repository: ConnectionRepository) {

    companion object {
        /** Refuse to buffer an arbitrarily large picked file just to parse JSON. */
        const val MAX_IMPORT_FILE_BYTES: Int = ConnectionImportFormat.MAX_DOCUMENT_CHARS

        /**
         * Read at most [maxBytes] from [input] and decode UTF-8. A larger stream
         * fails as TOO_LARGE instead of being buffered into the heap.
         */
        fun readBoundedUtf8(
            input: InputStream,
            maxBytes: Int = MAX_IMPORT_FILE_BYTES,
        ): String {
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(64 * 1024)
            var total = 0L
            val limit = maxBytes.toLong()
            while (true) {
                val read = input.read(chunk)
                if (read < 0) break
                total += read
                if (total > limit) {
                    throw ConnectionImportException(ImportFileProblem.TOO_LARGE)
                }
                buffer.write(chunk, 0, read)
            }
            return buffer.toString(Charsets.UTF_8.name())
        }
    }

    /**
     * [fileText] is exactly what the file held: either a plain document or an
     * encrypted envelope. An envelope needs [passphrase]; a plain document
     * ignores it. Throws [ExportDecryptException] when the passphrase does not
     * open the envelope and [ConnectionImportException] when the content is not
     * a readable ScreenLink export. The caller keeps ownership of [passphrase]
     * (it clears it after the call, like the export path).
     */
    suspend fun importFile(fileText: String, passphrase: CharArray?): ImportSummary {
        val documentJson = when (ConnectionImportFormat.inspect(fileText)) {
            ImportFileKind.Plain -> fileText
            ImportFileKind.Sealed -> {
                val chars = requireNotNull(passphrase) {
                    "an encrypted export needs a passphrase"
                }
                ExportCrypto.open(fileText, chars)
            }
        }
        return write(ConnectionImportFormat.parse(documentJson))
    }

    private suspend fun write(document: ImportDocument): ImportSummary {
        val keys = importKeys(document.keys)
        val (connectionsImported, connectionsSkipped) =
            importConnections(document.connections, keys.idByLocalId)
        return ImportSummary(
            connectionsImported = connectionsImported,
            connectionsSkipped = connectionsSkipped,
            keysImported = keys.imported,
        )
    }

    /** What the key pass decided: where every local id landed, and the counts. */
    private data class KeyImports(
        val idByLocalId: Map<Long, Long>,
        val imported: Int,
    )

    private suspend fun importKeys(keys: List<ImportKey>): KeyImports {
        val existing = repository.sshKeys.first()
        // Public half -> database id chosen in THIS run, so the same key listed
        // twice in one file is created once and both references point at it.
        val chosenByPublicKey = HashMap<String, Long>()
        val idByLocalId = LinkedHashMap<Long, Long>()
        var imported = 0

        keys.forEach { key ->
            val publicKey = key.publicKey
            val alreadyChosen = publicKey?.let { chosenByPublicKey[it] }
            if (alreadyChosen != null) {
                // A file may list the same public key twice, e.g. a public-only
                // placeholder first and a secret-bearing duplicate later. Fill in
                // the missing private half instead of dropping it.
                val incomingPrivate = key.privateKey
                val stored = repository.getKey(alreadyChosen)
                if (!incomingPrivate.isNullOrBlank() && stored != null &&
                    !repository.hasPrivateKey(stored)
                ) {
                    repository.updateKeySecret(
                        id = alreadyChosen,
                        privateKeyPlain = incomingPrivate,
                        passphrasePlain = key.passphrase ?: "",
                        keyAlgoOverride = key.keyAlgo
                            .takeIf { it.isNotBlank() && it != "unknown" },
                    )
                }
                idByLocalId[key.id] = alreadyChosen
                return@forEach
            }
            val match = publicKey?.let { pub ->
                existing.firstOrNull { saved -> saved.publicKey == pub }
            }
            val dbId = if (match != null && key.privateKey.isNullOrBlank()) {
                match.id
            } else if (match != null && !repository.hasPrivateKey(match)) {
                // The stored key is a public-only placeholder (plain export
                // imported first); this file carries the private half, so
                // attach it to the existing row instead of losing it.
                // Existing row reused (not created): keysImported counts new rows.
                repository.updateKeySecret(
                    id = match.id,
                    privateKeyPlain = key.privateKey ?: "",
                    passphrasePlain = key.passphrase ?: "",
                    keyAlgoOverride = key.keyAlgo
                        .takeIf { it.isNotBlank() && it != "unknown" },
                )
                match.id
            } else if (match != null) {
                match.id
            } else {
                imported++
                repository.saveKey(
                    name = key.name,
                    // A plain export carries no private half; the stored key
                    // then waits for the user to re-enter it, like a connection
                    // imported without its password.
                    privateKeyPlain = key.privateKey ?: "",
                    publicKeyPlain = publicKey,
                    passphrasePlain = key.passphrase ?: "",
                    // The exporting device captured the tag; keep it even for
                    // plain exports, whose keys have no private half to
                    // derive one from here.
                    keyAlgoOverride = key.keyAlgo.takeIf { it.isNotBlank() },
                )
            }
            if (publicKey != null) {
                chosenByPublicKey[publicKey] = dbId
            }
            idByLocalId[key.id] = dbId
        }
        return KeyImports(idByLocalId = idByLocalId, imported = imported)
    }

    /** The endpoint a connection is identified by for duplicate purposes. */
    private data class Endpoint(val host: String, val port: Int, val username: String)

    private suspend fun importConnections(
        connections: List<ImportConnection>,
        keyIdByLocalId: Map<Long, Long>,
    ): Pair<Int, Int> {
        val saved = repository.connections.first()
        val byEndpoint = saved.associateBy {
            Endpoint(host = it.host, port = it.port, username = it.username)
        }
        val endpoints = HashSet(byEndpoint.keys)
        var imported = 0
        var skipped = 0
        connections.forEach { connection ->
            val endpoint = Endpoint(
                host = connection.host,
                port = connection.port,
                username = connection.username,
            )
            val existingRow = byEndpoint[endpoint]
            if (!endpoints.add(endpoint)) {
                // Already saved (from before or earlier in this same run):
                // keep the existing row, but do not throw away a secret it
                // lacks — a password-less row gains the password this file
                // carries, and its key links are unioned, not replaced.
                val stored = existingRow
                if (stored != null && connection.password.isNullOrBlank() == false &&
                    stored.passwordEnc.isBlank()
                ) {
                    val resolved = connection.keyIds.mapNotNull { keyIdByLocalId[it] }
                    repository.save(
                        id = stored.id,
                        displayName = stored.displayName,
                        username = stored.username,
                        host = stored.host,
                        port = stored.port,
                        passwordPlain = connection.password,
                        screenSessionName = stored.screenSessionName,
                        keyIds = (repository.getKeyIdsForConnection(stored.id) + resolved).distinct(),
                    )
                    imported++
                } else {
                    skipped++
                }
                return@forEach
            }
            repository.save(
                id = 0L,
                displayName = connection.displayName,
                username = connection.username,
                host = connection.host,
                port = connection.port,
                passwordPlain = connection.password ?: "",
                screenSessionName = connection.screenSessionName,
                // Parsing guaranteed every reference resolves inside the
                // document, and every document key landed above.
                keyIds = connection.keyIds.mapNotNull { keyIdByLocalId[it] },
            )
            imported++
        }
        return imported to skipped
    }
}