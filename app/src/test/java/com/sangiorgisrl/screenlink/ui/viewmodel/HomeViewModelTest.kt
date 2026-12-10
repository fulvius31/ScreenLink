package com.sangiorgisrl.screenlink.ui.viewmodel

import android.app.Application
import com.sangiorgisrl.screenlink.data.ConnectionEntity
import com.sangiorgisrl.screenlink.data.ConnectionKeyCrossRef
import com.sangiorgisrl.screenlink.data.ConnectionRepository
import com.sangiorgisrl.screenlink.data.SshKeyEntity
import com.sangiorgisrl.screenlink.transfer.TransferStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Tier 2: the Home list ViewModel - search filtering, the undoable delete
 * (Material 3: destructive actions must be reversible), and the transfer queue
 * hand-over. The queue is passed as a bare StateFlow so the test can observe
 * the passthrough without constructing a TransferStore.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {

    private val mainDispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(mainDispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private val connDao = FakeConnectionDao()
    private val keyDao = FakeSshKeyDao()
    private val repository = ConnectionRepository(connDao, keyDao, FakeCrypto)
    private val transferJobs = MutableStateFlow(emptyList<TransferStore.Job>())

    private fun viewModel() = HomeViewModel(Application(), repository, transferJobs)

    @Test
    fun `search filters by name host or username case insensitively`() =
        runTest(mainDispatcher) {
            connDao.insert(
                ConnectionEntity(
                    id = 1L,
                    displayName = "Prod Web",
                    username = "ubuntu",
                    host = "web.example.com",
                )
            )
            connDao.insert(
                ConnectionEntity(
                    id = 2L,
                    displayName = "Staging DB",
                    username = "postgres",
                    host = "db.internal",
                )
            )
            val vm = viewModel()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.connections.collect { }
            }
            testScheduler.advanceUntilIdle()

            assertEquals(2, vm.connections.value.size)
            vm.setSearchQuery("prod")
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("Prod Web"), vm.connections.value.map { it.displayName })

            vm.setSearchQuery("INTERNAL")
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("Staging DB"), vm.connections.value.map { it.displayName })

            vm.setSearchQuery("postgres")
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("Staging DB"), vm.connections.value.map { it.displayName })

            // Blank query shows everything again.
            vm.setSearchQuery("   ")
            testScheduler.advanceUntilIdle()
            assertEquals(2, vm.connections.value.size)
        }

    @Test
    fun `delete removes the row and emits it for undo with its key links`() =
        runTest(mainDispatcher) {
            connDao.insert(
                ConnectionEntity(id = 4L, displayName = "d", username = "u", host = "h")
            )
            keyDao.insert(
                SshKeyEntity(id = 2L, name = "k", privateKeyEnc = "enc:k", keyAlgo = "rsa")
            )
            keyDao.insertCrossRef(ConnectionKeyCrossRef(4L, 2L))

            val vm = viewModel()
            vm.deleteConnection(connDao.rows.getValue(4L))
            testScheduler.advanceUntilIdle()

            assertTrue(connDao.rows.isEmpty())
            val deleted = vm.deleted.receive()
            assertEquals(4L, deleted.connection.id)
            assertEquals(listOf(2L), deleted.keyIds)
        }

    @Test
    fun `restore puts the connection back with its original id and links`() =
        runTest(mainDispatcher) {
            connDao.insert(
                ConnectionEntity(id = 6L, displayName = "d", username = "u", host = "h")
            )
            keyDao.insert(
                SshKeyEntity(id = 3L, name = "k", privateKeyEnc = "enc:k", keyAlgo = "rsa")
            )
            keyDao.insertCrossRef(ConnectionKeyCrossRef(6L, 3L))

            val vm = viewModel()
            val row = connDao.rows.getValue(6L)
            vm.deleteConnection(row)
            testScheduler.advanceUntilIdle()
            assertTrue(connDao.rows.isEmpty())

            vm.restoreConnection(vm.deleted.receive())
            testScheduler.advanceUntilIdle()

            val restored = connDao.rows.getValue(6L)
            assertEquals("d", restored.displayName)
            assertEquals(listOf(3L), keyDao.refs.map { it.keyId })
        }

    @Test
    fun `transfer queue is handed over as-is with no re-sharing`() = runTest(mainDispatcher) {
        val vm = viewModel()
        // Hand-over identity: the same StateFlow instance the queue owns, so a
        // running job is never hidden behind an empty initial value.
        assertSame(transferJobs, vm.transfers)
    }
}