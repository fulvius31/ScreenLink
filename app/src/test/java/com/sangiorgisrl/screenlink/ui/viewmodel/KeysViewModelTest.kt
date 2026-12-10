package com.sangiorgisrl.screenlink.ui.viewmodel

import android.app.Application
import com.sangiorgisrl.screenlink.data.ConnectionEntity
import com.sangiorgisrl.screenlink.data.ConnectionKeyCrossRef
import com.sangiorgisrl.screenlink.data.ConnectionRepository
import com.sangiorgisrl.screenlink.data.SshKeyEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Tier 2: the keys list ViewModel. The mapping that feeds the UI must never
 * carry private key material - [KeysViewModel.KeyListItem] is checked by
 * reflection so adding a secret-bearing field later fails the suite instead of
 * shipping a leak.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KeysViewModelTest {

    private val mainDispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(mainDispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private val connDao = FakeConnectionDao()
    private val keyDao = FakeSshKeyDao()
    private val repository = ConnectionRepository(connDao, keyDao, FakeCrypto)

    private fun viewModel() = KeysViewModel(Application(), repository)

    @Test
    fun `keys map to UI rows without secret material`() = runTest(mainDispatcher) {
        keyDao.insert(
            SshKeyEntity(
                id = 1L,
                name = "alpha",
                privateKeyEnc = "enc:PRIVATE",
                passphraseEnc = "enc:pass",
                keyAlgo = "ed25519",
            )
        )
        keyDao.insert(
            SshKeyEntity(
                id = 2L,
                name = "beta",
                privateKeyEnc = "enc:PRIVATE2",
                passphraseEnc = "",
                keyAlgo = "rsa",
            )
        )
        val vm = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.keys.collect { } }
        testScheduler.advanceUntilIdle()

        val items = vm.keys.value
        assertEquals(listOf("alpha", "beta"), items.map { it.name })
        assertEquals(listOf("ed25519", "rsa"), items.map { it.keyAlgo })
        assertEquals(listOf(true, false), items.map { it.hasPassphrase })
    }

    @Test
    fun `KeyListItem has no field that could carry a secret`() {
        val fieldNames = KeysViewModel.KeyListItem::class.java.declaredFields
            .map { it.name }
            .filterNot { it.contains('$') }
            .toSet()
        assertEquals(setOf("id", "name", "keyAlgo", "hasPassphrase"), fieldNames)
    }

    @Test
    fun `deleteKey removes the row and its junction links`() = runTest(mainDispatcher) {
        keyDao.insert(
            SshKeyEntity(id = 1L, name = "alpha", privateKeyEnc = "enc:k", keyAlgo = "rsa")
        )
        connDao.insert(
            ConnectionEntity(id = 5L, displayName = "d", username = "u", host = "h")
        )
        keyDao.insertCrossRef(ConnectionKeyCrossRef(5L, 1L))

        val vm = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.keys.collect { } }
        testScheduler.advanceUntilIdle()
        val item = vm.keys.value.single()

        vm.deleteKey(item)
        testScheduler.advanceUntilIdle()

        assertTrue(keyDao.rows.isEmpty())
        assertTrue(keyDao.refs.isEmpty())
        assertEquals(emptyList<KeysViewModel.KeyListItem>(), vm.keys.value)
    }
}