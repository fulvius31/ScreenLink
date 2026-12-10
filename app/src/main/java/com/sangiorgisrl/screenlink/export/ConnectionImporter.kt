package com.sangiorgisrl.screenlink.export

import com.sangiorgisrl.screenlink.data.ConnectionRepository
import kotlinx.coroutines.flow.first

/** What one import run did to the database. */
data class ImportSummary(
    val connectionsImported: Int,
    val connectionsSkipped: Int,
    val keysImported: Int,
    val keysReused: Int,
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
            keysReused = keys.reused,
        )
    }

    /** What the key pass decided: where every local id landed, and the counts. */
    private data class KeyImports(
        val idByLocalId: Map<Long, Long>,
        val imported: Int,
        val reused: Int,
    )

    private suspend fun importKeys(keys: List<ImportKey>): KeyImports {
        val existing = repository.sshKeys.first()
        // Public half -> database id chosen in THIS run, so the same key listed
        // twice in one file is created once and both references point at it.
        val chosenByPublicKey = HashMap<String, Long>()
        val idByLocalId = LinkedHashMap<Long, Long>()
        var imported = 0
        var reused = 0

        keys.forEach { key ->
            val publicKey = key.publicKey
            val alreadyChosen = publicKey?.let { chosenByPublicKey[it] }
            if (alreadyChosen != null) {
                idByLocalId[key.id] = alreadyChosen
                reused++
                return@forEach
            }
            val match = publicKey?.let { pub ->
                existing.firstOrNull { saved -> saved.publicKey == pub }
            }
            val dbId = if (match != null) {
                reused++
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
        return KeyImports(idByLocalId = idByLocalId, imported = imported, reused = reused)
    }

    /** The endpoint a connection is identified by for duplicate purposes. */
    private data class Endpoint(val host: String, val port: Int, val username: String)

    private suspend fun importConnections(
        connections: List<ImportConnection>,
        keyIdByLocalId: Map<Long, Long>,
    ): Pair<Int, Int> {
        val saved = repository.connections.first()
        val endpoints = saved.mapTo(HashSet()) {
            Endpoint(host = it.host, port = it.port, username = it.username)
        }
        var imported = 0
        var skipped = 0
        connections.forEach { connection ->
            val endpoint = Endpoint(
                host = connection.host,
                port = connection.port,
                username = connection.username,
            )
            if (!endpoints.add(endpoint)) {
                // Already saved (from before or earlier in this same run):
                // keep the existing row, count it, move on.
                skipped++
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