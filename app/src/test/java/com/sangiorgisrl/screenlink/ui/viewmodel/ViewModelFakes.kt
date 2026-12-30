package com.sangiorgisrl.screenlink.ui.viewmodel

import com.sangiorgisrl.screenlink.data.ConnectionDao
import com.sangiorgisrl.screenlink.data.ConnectionEntity
import com.sangiorgisrl.screenlink.data.ConnectionKeyCrossRef
import com.sangiorgisrl.screenlink.data.SshKeyDao
import com.sangiorgisrl.screenlink.data.SshKeyEntity
import com.sangiorgisrl.screenlink.security.CryptoService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Hand-written fakes shared by the ViewModel tests (Tier 2). No mocking library:
 * both DAOs are interfaces and [CryptoService] is an interface, so the whole
 * ViewModel stack runs on the plain JVM against in-memory storage. The shapes
 * mirror `ConnectionRepositoryTest`'s fakes; they live here so the ViewModel
 * tests can seed and inspect rows directly.
 */

/** In-memory connections table. Insert order is preserved for stable lists. */
internal class FakeConnectionDao : ConnectionDao {
    val rows = LinkedHashMap<Long, ConnectionEntity>()
    private val stream = MutableStateFlow(emptyList<ConnectionEntity>())
    private var nextId = 1L

    /** When set, the next insert/update throws it once (for failure-path tests). */
    var failNextWrite: RuntimeException? = null

    override fun observeAll(): Flow<List<ConnectionEntity>> = stream

    override suspend fun getById(id: Long): ConnectionEntity? = rows[id]

    override suspend fun count(): Int = rows.size

    override suspend fun insert(connection: ConnectionEntity): Long {
        failNextWrite?.let { failNextWrite = null; throw it }
        val id = if (connection.id == 0L) nextId++ else connection.id
        rows[id] = connection.copy(id = id)
        stream.value = rows.values.toList()
        return id
    }

    override suspend fun update(connection: ConnectionEntity): Int {
        failNextWrite?.let { failNextWrite = null; throw it }
        if (!rows.containsKey(connection.id)) return 0
        rows[connection.id] = connection
        stream.value = rows.values.toList()
        return 1
    }

    override suspend fun delete(connection: ConnectionEntity) {
        rows.remove(connection.id)
        stream.value = rows.values.toList()
    }
}

/** In-memory ssh_keys table plus the connection_keys junction. */
internal class FakeSshKeyDao : SshKeyDao {
    val rows = LinkedHashMap<Long, SshKeyEntity>()
    val refs = mutableListOf<ConnectionKeyCrossRef>()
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

/** Reversible stand-in for the Keystore: prefix instead of AES/GCM. */
internal object FakeCrypto : CryptoService {
    override fun encrypt(plain: String): String = if (plain.isEmpty()) "" else "enc:$plain"
    override fun decrypt(encoded: String): String = encoded.removePrefix("enc:")
}