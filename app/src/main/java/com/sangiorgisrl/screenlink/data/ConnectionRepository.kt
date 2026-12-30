package com.sangiorgisrl.screenlink.data

import com.sangiorgisrl.screenlink.security.CryptoManager
import com.sangiorgisrl.screenlink.security.CryptoService
import com.sangiorgisrl.screenlink.ssh.KeyValidation
import kotlinx.coroutines.flow.Flow

/**
 * Single source of truth for saved connections and SSH keys.
 *
 * This is the ONLY place secrets are (en)crypted, through the injected
 * [CryptoService] - the entities are pure persistence models and never decrypt
 * themselves. Callers that need credentials for the SSH layer ask for plain
 * [SshConnection] / [SshKeyCredential] objects here.
 */
class ConnectionRepository(
    private val dao: ConnectionDao,
    private val keyDao: SshKeyDao,
    private val crypto: CryptoService = CryptoManager,
    private val transactionRunner: TransactionRunner = DirectTransactionRunner,
) {
    val connections: Flow<List<ConnectionEntity>> = dao.observeAll()
    val sshKeys: Flow<List<SshKeyEntity>> = keyDao.observeAll()

    suspend fun get(id: Long): ConnectionEntity? = dao.getById(id)

    suspend fun count(): Int = dao.count()

    /** Insert or update a connection. Encrypts the password and replaces the key list. */
    suspend fun save(
        id: Long,
        displayName: String,
        username: String,
        host: String,
        port: Int,
        passwordPlain: String,
        screenSessionName: String?,
        keyIds: List<Long> = emptyList(),
        /**
         * Explicitly wipe a previously-saved password. Without this, an empty
         * [passwordPlain] on an edit keeps the stored secret (so a user who does
         * not touch the field never loses it); a user who WANTS the password gone
         * has to say so. `true` wins over any typed text.
         */
        clearPassword: Boolean = false,
    ): Long {
        val now = System.currentTimeMillis()
        val normalizedHost = host.trim()
        val normalizedUsername = username.trim()
        val normalizedDisplayName = displayName.trim()
        val normalizedSessionName = screenSessionName?.trim()?.takeIf { it.isNotEmpty() }
        val existing = if (id != 0L) dao.getById(id) else null
        val passwordEnc = when {
            clearPassword -> ""
            passwordPlain.isNotEmpty() -> crypto.encrypt(passwordPlain)
            else -> existing?.passwordEnc ?: ""
        }
        return transactionRunner.inTransaction {
            val connectionId = if (id != 0L) {
                val updated = dao.update(
                    ConnectionEntity(
                        id = id,
                        displayName = normalizedDisplayName,
                        username = normalizedUsername,
                        host = normalizedHost,
                        port = port,
                        passwordEnc = passwordEnc,
                        screenSessionName = normalizedSessionName,
                        serverFingerprint = pinSurvives(
                            pinned = existing?.serverFingerprint,
                            pinnedForHost = existing?.host,
                            pinnedForPort = existing?.port,
                            host = normalizedHost,
                            port = port,
                        ),
                        createdAt = existing?.createdAt ?: now,
                        updatedAt = now,
                    )
                )
                // The form was editing a row that vanished (another screen deleted
                // it, or the process raced a restore). Returning the id would claim
                // a save that never happened; surface it so the form can say so.
                check(updated == 1) { "connection $id no longer exists" }
                id
            } else {
                dao.insert(
                    ConnectionEntity(
                        id = 0L,
                        displayName = normalizedDisplayName,
                        username = normalizedUsername,
                        host = normalizedHost,
                        port = port,
                        passwordEnc = passwordEnc,
                        screenSessionName = normalizedSessionName,
                        serverFingerprint = null,
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }
            // Replace the associated key set in the same transaction as the row
            // update, so a failure cannot leave a connection with no key links.
            replaceConnectionKeys(connectionId, keyIds)
            connectionId
        }
    }

    suspend fun delete(connection: ConnectionEntity) {
        transactionRunner.inTransaction {
            keyDao.clearConnectionKeys(connection.id)
            dao.delete(connection)
        }
    }

    /** Replace a connection's key set, inside the caller's transaction. */
    private suspend fun replaceConnectionKeys(connectionId: Long, keyIds: List<Long>) {
        keyDao.clearConnectionKeys(connectionId)
        keyIds.distinct().forEach { keyId ->
            keyDao.insertCrossRef(ConnectionKeyCrossRef(connectionId, keyId))
        }
    }

    /**
     * Put a deleted connection back, keeping its ORIGINAL id and key links.
     *
     * This is what makes the Home list's swipe-to-dismiss / overflow delete
     * reversible (Material 3: a destructive action is either confirmed up front
     * or undoable afterwards). The id must survive because recent-session entries
     * and live terminal tabs reference the connection by id.
     */
    suspend fun restore(connection: ConnectionEntity, keyIds: List<Long>) {
        transactionRunner.inTransaction {
            // Update first: it preserves the primary key. Only if the row really is
            // gone do we re-insert it (Room keeps an explicit non-zero id on insert).
            if (dao.update(connection) == 0) dao.insert(connection)
            replaceConnectionKeys(connection.id, keyIds)
        }
    }

    /**
     * Overwrite the pinned host-key fingerprint. Used ONLY when the caller has
     * positively identified the key (first contact, or a match against the legacy
     * fingerprint format of the same key) - never on a genuine mismatch.
     */
    suspend fun rebindFingerprint(
        id: Long,
        host: String,
        port: Int,
        expectedPriorFingerprint: String?,
        fingerprint: String,
    ) {
        // Run the read-check-write in the same transaction as save()/restore():
        // otherwise a concurrent profile edit can be overwritten by this stale
        // copy of the row. Also require the endpoint AND the prior pin to still
        // match (a second connect or forgetFingerprint() wins instead of being
        // resurrected by a late first-contact answer).
        transactionRunner.inTransaction {
            val existing = dao.getById(id) ?: return@inTransaction
            if (existing.host.trim() != host.trim() || existing.port != port) {
                return@inTransaction
            }
            if (existing.serverFingerprint != expectedPriorFingerprint) {
                return@inTransaction
            }
            dao.update(
                existing.copy(
                    serverFingerprint = fingerprint,
                    updatedAt = System.currentTimeMillis(),
                )
            )
        }
    }

    /**
     * Clear this connection's pinned host key, so the next connection is treated as
     * first contact: the key is probed and the user is asked to confirm it again
     * before any credential is sent.
     *
     * Editing the host or port clears the pin automatically. This is the deliberate
     * way out of a pin that no longer describes the endpoint - a different machine
     * at the same address, a rebuilt sshd, a hostname now pointing elsewhere - and
     * the way for a user to re-verify on purpose.
     */
    suspend fun forgetFingerprint(id: Long) {
        dao.getById(id)?.let {
            dao.update(it.copy(serverFingerprint = null, updatedAt = System.currentTimeMillis()))
        }
    }

    // --- Decrypted credentials for the SSH layer (the ONLY decryption site) -------

    /** The connection's plain credentials, or null if the row is gone. */
    suspend fun getSshConnection(id: Long): SshConnection? {
        val c = dao.getById(id) ?: return null
        return SshConnection(
            id = c.id,
            displayName = c.displayName,
            username = c.username,
            host = c.host,
            port = c.port,
            password = crypto.decrypt(c.passwordEnc),
            screenSessionName = c.screenSessionName,
            serverFingerprint = c.serverFingerprint,
        )
    }

    /** Plain credentials for every key attached to a connection. */
    suspend fun getSshKeysForConnection(connectionId: Long): List<SshKeyCredential> =
        keyDao.getKeysForConnection(connectionId).map { it.toCredential(crypto) }

    /** Plain credentials for a single key, or null when it is gone. */
    suspend fun getSshKey(id: Long): SshKeyCredential? =
        keyDao.getById(id)?.toCredential(crypto)

    // --- SSH keys ------------------------------------------------------------

    suspend fun getKey(id: Long): SshKeyEntity? = keyDao.getById(id)

    suspend fun getKeyIdsForConnection(connectionId: Long): List<Long> =
        keyDao.getKeyIdsForConnection(connectionId)

    /**
     * Save a new SSH key, encrypting the private key + passphrase before storage.
     * The key-type tag is captured here (a cheap string check on the plaintext we
     * already hold), so the Keys list never has to decrypt to show a badge.
     */
    suspend fun saveKey(
        name: String,
        privateKeyPlain: String,
        publicKeyPlain: String?,
        passphrasePlain: String,
        /**
         * Use this type tag instead of deriving one from [privateKeyPlain].
         * Only the import path needs it: a plain export carries keys without
         * their private half, so there is nothing to derive a tag from and the
         * exporting device's captured tag is all we have.
         */
        keyAlgoOverride: String? = null,
    ): Long {
        val key = SshKeyEntity(
            id = 0L,
            name = name.trim(),
            privateKeyEnc = crypto.encrypt(privateKeyPlain),
            publicKey = publicKeyPlain?.trim()?.takeIf { it.isNotEmpty() },
            passphraseEnc = if (passphrasePlain.isNotEmpty()) crypto.encrypt(passphrasePlain) else "",
            keyAlgo = keyAlgoOverride ?: KeyValidation.keyAlgoTag(privateKeyPlain),
            createdAt = System.currentTimeMillis(),
        )
        return keyDao.insert(key)
    }

    /**
     * Give a stored key a private half it did not have (re-importing an
     * encrypted export over a plain one). Only the secret fields move; the
     * name, public half and creation time stay. Returns false when no such
     * row exists.
     */
    suspend fun updateKeySecret(
        id: Long,
        privateKeyPlain: String,
        passphrasePlain: String,
        keyAlgoOverride: String? = null,
    ): Boolean {
        val existing = keyDao.getById(id) ?: return false
        keyDao.update(
            existing.copy(
                privateKeyEnc = crypto.encrypt(privateKeyPlain),
                passphraseEnc = if (passphrasePlain.isNotEmpty()) {
                    crypto.encrypt(passphrasePlain)
                } else {
                    existing.passphraseEnc
                },
                keyAlgo = keyAlgoOverride ?: KeyValidation.keyAlgoTag(privateKeyPlain),
            )
        )
        return true
    }

    /** Whether a stored key decrypts to a non-blank private half. */
    fun hasPrivateKey(key: SshKeyEntity): Boolean =
        runCatching { crypto.decrypt(key.privateKeyEnc).isNotBlank() }.getOrDefault(false)

    /** Delete a key and remove it from all connections. */
    suspend fun deleteKey(key: SshKeyEntity) {
        transactionRunner.inTransaction {
            keyDao.deleteConnectionKeysByKeyId(key.id)
            keyDao.delete(key)
        }
    }

    private fun SshKeyEntity.toCredential(crypto: CryptoService) = SshKeyCredential(
        id = id,
        name = name,
        privateKey = crypto.decrypt(privateKeyEnc),
        passphrase = crypto.decrypt(passphraseEnc),
    )
}

/**
 * Whether a pinned host key may survive a write that moves this profile.
 *
 * A host key is a trust statement about an **endpoint**, not about a row: once the
 * host or port moves, the pin describes a machine nobody is dialling any more. Left
 * in place it either silently vouches for a different server or produces a
 * misleading "host key changed" error on a perfectly ordinary profile edit, so the
 * pin is dropped and the next connection is first contact again.
 *
 * The comparison is deliberately exact rather than "close enough": `lab.example`
 * and `10.0.0.5`, or a name that now points elsewhere, are different endpoints for
 * trust purposes even when they reach the same box, and an exact compare can never
 * carry a pin onto a machine it was never confirmed against.
 *
 * Lives outside the repository so every holder of a live SSH transport can ask the
 * same question about the same rule.
 */
internal fun pinSurvives(
    pinned: String?,
    pinnedForHost: String?,
    pinnedForPort: Int?,
    host: String,
    port: Int,
): String? = if (
    pinnedForHost == null || (pinnedForHost == host && pinnedForPort == port)
) {
    pinned
} else {
    null
}

/**
 * The endpoint an SSH transport was dialled for. Holders of a long-lived session
 * (a copy batch, a browse channel, the overview screen) keep this next to the
 * transport and drop the transport when the saved profile no longer matches it:
 * otherwise editing a host leaves the app talking to the machine it used to point
 * at, which reads to the user as "I changed the IP and it still does not work".
 */
internal data class SshEndpoint(val host: String, val port: Int)

/** The endpoint a saved connection currently describes. */
internal fun SshConnection.endpoint(): SshEndpoint = SshEndpoint(host = host, port = port)
