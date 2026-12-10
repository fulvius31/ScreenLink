package com.sangiorgisrl.screenlink.export

import com.sangiorgisrl.screenlink.data.ConnectionRepository
import kotlinx.coroutines.flow.first
import java.time.Instant

/**
 * Builds the export document from the saved connections and their attached SSH
 * keys.
 *
 * The repository stays the only decryption site: this class never touches
 * ciphertext, it asks the repository for plain credentials - and only when the
 * user chose the encrypted kind. A plain export is assembled from entity
 * metadata alone, so no secret is ever decrypted (let alone written) on that
 * path.
 *
 * Scope: every saved connection, plus the keys attached to those connections.
 * A key attached to several connections is exported once and referenced by
 * every connection that uses it; a key attached to nothing is not exported -
 * the export describes servers you can reach, not the whole key store.
 */
class ConnectionExporter(private val repository: ConnectionRepository) {

    /** Plain JSON export: server metadata and public key material only. */
    suspend fun buildPlainDocument(): String {
        val (connections, keys) = collect(includeSecrets = false)
        return ConnectionExportFormat.buildDocument(
            connections = connections,
            keys = keys,
            exportedAt = Instant.now().toString(),
        )
    }

    /**
     * Encrypted export: the same document with passwords, private keys and
     * passphrases included, sealed under [passphrase] by [ExportCrypto.seal].
     * Throws [com.sangiorgisrl.screenlink.security.SecretDecryptionException]
     * when a stored credential can no longer be decrypted (the caller should
     * tell the user to re-enter it rather than export a half-empty file).
     */
    suspend fun buildEncryptedDocument(
        passphrase: CharArray,
        iterations: Int = ExportCrypto.ITERATIONS,
    ): String {
        val (connections, keys) = collect(includeSecrets = true)
        val document = ConnectionExportFormat.buildDocument(
            connections = connections,
            keys = keys,
            exportedAt = Instant.now().toString(),
        )
        return ExportCrypto.seal(documentJson = document, passphrase = passphrase, iterations = iterations)
    }

    private suspend fun collect(includeSecrets: Boolean): Pair<List<ExportConnection>, List<ExportKey>> {
        val entities = repository.connections.first()

        // Key references per connection, in connection order; the distinct set
        // keeps a shared key from being exported twice.
        val keyIdsByConnection = LinkedHashMap<Long, List<Long>>()
        entities.forEach { connection ->
            keyIdsByConnection[connection.id] = repository.getKeyIdsForConnection(connection.id)
        }
        val keyEntities = keyIdsByConnection.values
            .flatten()
            .distinct()
            .mapNotNull { keyId -> repository.getKey(keyId) }

        // Local ids: 1-based position in the keys list. Database ids never
        // leave the device - they mean nothing on the receiving side.
        val localIdByDbId = keyEntities.withIndex().associate { (index, key) ->
            key.id to (index + 1).toLong()
        }

        val keys = keyEntities.map { entity ->
            val credential = if (includeSecrets) repository.getSshKey(entity.id) else null
            ExportKey(
                id = localIdByDbId.getValue(entity.id),
                name = entity.name,
                keyAlgo = entity.keyAlgo,
                publicKey = entity.publicKey,
                privateKey = credential?.privateKey?.takeIf { it.isNotEmpty() },
                passphrase = credential?.passphrase?.takeIf { it.isNotEmpty() },
            )
        }

        val connections = entities.map { entity ->
            val plain = if (includeSecrets) repository.getSshConnection(entity.id) else null
            ExportConnection(
                displayName = entity.displayName,
                username = entity.username,
                host = entity.host,
                port = entity.port,
                screenSessionName = entity.screenSessionName,
                password = plain?.password?.takeIf { it.isNotEmpty() },
                keyIds = keyIdsByConnection.getValue(entity.id).mapNotNull { localIdByDbId[it] },
            )
        }

        return connections to keys
    }
}