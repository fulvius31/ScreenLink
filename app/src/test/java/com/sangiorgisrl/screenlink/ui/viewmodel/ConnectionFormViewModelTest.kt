package com.sangiorgisrl.screenlink.ui.viewmodel

import android.app.Application
import com.sangiorgisrl.screenlink.data.ConnectionEntity
import com.sangiorgisrl.screenlink.data.ConnectionRepository
import com.sangiorgisrl.screenlink.data.ConnectionKeyCrossRef
import com.sangiorgisrl.screenlink.data.SshKeyEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Tier 2: the add/edit connection form against a real [ConnectionRepository]
 * backed by in-memory DAO fakes. The ViewModel runs on an unconfined test
 * dispatcher injected as both Main and the IO dispatcher, so every launch and
 * `withContext` resolves synchronously and the assertions see settled state.
 *
 * The live probe path (`ConnectionProbe`) does real socket I/O and has no seam,
 * so only its pre-flight validation is covered here; the probe outcomes
 * themselves are exercised by the E2E suite against a real sshd.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionFormViewModelTest {

    private val mainDispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(mainDispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private val connDao = FakeConnectionDao()
    private val keyDao = FakeSshKeyDao()
    private val repository = ConnectionRepository(connDao, keyDao, FakeCrypto)

    private fun viewModel(connectionId: Long = 0L) = ConnectionFormViewModel(
        Application(),
        connectionId,
        repository,
        mainDispatcher,
    )

    @Test
    fun `new form starts empty and stops loading`() = runTest(mainDispatcher) {
        val vm = viewModel()
        assertFalse(vm.isEditing)
        assertFalse(vm.state.value.isLoading)
        assertEquals("", vm.state.value.displayName)
        assertEquals("", vm.state.value.username)
        assertEquals("", vm.state.value.host)
        assertEquals("22", vm.state.value.port)
        assertFalse(vm.state.value.hasSavedPassword)
        assertFalse(vm.state.value.hasPinnedKey)
        assertTrue(vm.state.value.sshKeys.isEmpty())
    }

    @Test
    fun `edit form loads the stored connection and key links`() = runTest(mainDispatcher) {
        connDao.insert(
            ConnectionEntity(
                id = 7L,
                displayName = "Prod",
                username = "ubuntu",
                host = "10.0.0.5",
                port = 2222,
                passwordEnc = "enc:secret",
                serverFingerprint = "SHA256:abc",
            )
        )
        keyDao.insert(
            SshKeyEntity(id = 3L, name = "deploy", privateKeyEnc = "enc:k", keyAlgo = "ed25519")
        )
        keyDao.insertCrossRef(ConnectionKeyCrossRef(7L, 3L))

        val vm = viewModel(connectionId = 7L)
        assertTrue(vm.isEditing)
        val s = vm.state.value
        assertEquals("Prod", s.displayName)
        assertEquals("ubuntu", s.username)
        assertEquals("10.0.0.5", s.host)
        assertEquals("2222", s.port)
        // The typed password field is never pre-filled, even when one is stored.
        assertEquals("", s.password)
        assertTrue(s.hasSavedPassword)
        assertTrue(s.hasPinnedKey)
        assertEquals(setOf(3L), s.selectedKeyIds)
        assertEquals(listOf("deploy"), s.sshKeys.map { it.name })
    }

    @Test
    fun `ssh key list stays live after the form opens`() = runTest(mainDispatcher) {
        val vm = viewModel()
        keyDao.insert(
            SshKeyEntity(id = 1L, name = "late", privateKeyEnc = "enc:x", keyAlgo = "rsa")
        )
        assertEquals(listOf("late"), vm.state.value.sshKeys.map { it.name })
    }

    @Test
    fun `port input keeps digits only and caps at five`() = runTest(mainDispatcher) {
        val vm = viewModel()
        vm.updatePort("2a2x")
        assertEquals("22", vm.state.value.port)
        vm.updatePort("123456")
        assertEquals("12345", vm.state.value.port)
    }

    @Test
    fun `typing a password cancels a pending wipe and clearing keeps it off`() =
        runTest(mainDispatcher) {
            connDao.insert(
                ConnectionEntity(
                    id = 5L,
                    displayName = "d",
                    username = "u",
                    host = "h",
                    passwordEnc = "enc:old",
                )
            )
            val vm = viewModel(connectionId = 5L)
            assertTrue(vm.state.value.hasSavedPassword)
            vm.toggleClearPassword()
            assertTrue(vm.state.value.clearPassword)
            // Typing a new password replaces the wipe intent.
            vm.updatePassword("new")
            assertFalse(vm.state.value.clearPassword)
            // An empty field must NOT re-arm the wipe, nor clear the flag back on.
            vm.updatePassword("")
            assertFalse(vm.state.value.clearPassword)
        }

    @Test
    fun `screen session name strips control characters`() = runTest(mainDispatcher) {
        val vm = viewModel()
        vm.updateScreenSessionName("main\r\n\u0000session")
        assertEquals("mainsession", vm.state.value.screenSessionName)
    }

    @Test
    fun `toggleKey adds and removes selections`() = runTest(mainDispatcher) {
        val vm = viewModel()
        vm.toggleKey(1L)
        vm.toggleKey(2L)
        assertEquals(setOf(1L, 2L), vm.state.value.selectedKeyIds)
        vm.toggleKey(1L)
        assertEquals(setOf(2L), vm.state.value.selectedKeyIds)
    }

    @Test
    fun `save rejects an invalid form without touching the database`() =
        runTest(mainDispatcher) {
            val vm = viewModel()
            var called = false
            var done: Long? = 42L
            vm.save { id -> called = true; done = id }
            assertTrue(called)
            assertNull(done)
            assertTrue(vm.state.value.showFieldErrors)
            assertNotNull(vm.state.value.error)
            assertTrue(connDao.rows.isEmpty())
        }

    @Test
    fun `save persists the form and reports the new id`() = runTest(mainDispatcher) {
        keyDao.insert(
            SshKeyEntity(id = 4L, name = "k", privateKeyEnc = "enc:k", keyAlgo = "ed25519")
        )
        val vm = viewModel()
        vm.updateDisplayName(" staging ")
        vm.updateUsername("deploy")
        vm.updateHost(" example.com ")
        vm.updatePort("2200")
        vm.updatePassword("s3cret")
        vm.updateScreenSessionName("work")
        vm.toggleKey(4L)

        var savedId: Long? = null
        vm.save { savedId = it }

        assertNotNull(savedId)
        val row = connDao.rows.values.single()
        assertEquals("staging", row.displayName)
        assertEquals("deploy", row.username)
        assertEquals("example.com", row.host)
        assertEquals(2200, row.port)
        assertEquals("enc:s3cret", row.passwordEnc)
        assertEquals("work", row.screenSessionName)
        assertEquals(listOf(4L), keyDao.refs.map { it.keyId })
        assertFalse(vm.state.value.isLoading)
        assertNull(vm.state.value.error)
    }

    @Test
    fun `save surfaces a database failure`() = runTest(mainDispatcher) {
        connDao.failNextWrite = RuntimeException("disk on fire")
        val vm = viewModel()
        vm.updateDisplayName("d")
        vm.updateUsername("u")
        vm.updateHost("h")
        var called = false
        var done: Long? = 42L
        vm.save { id -> called = true; done = id }
        assertTrue(called)
        assertNull(done)
        assertFalse(vm.state.value.isLoading)
        assertNotNull(vm.state.value.error)
    }

    @Test
    fun `delete removes an existing connection`() = runTest(mainDispatcher) {
        connDao.insert(
            ConnectionEntity(id = 9L, displayName = "d", username = "u", host = "h")
        )
        val vm = viewModel(connectionId = 9L)
        var done = false
        vm.delete { done = true }
        assertTrue(done)
        assertTrue(connDao.rows.isEmpty())
    }

    @Test
    fun `delete on a new form is a no-op`() = runTest(mainDispatcher) {
        val vm = viewModel()
        var done = false
        vm.delete { done = true }
        assertTrue(done)
        assertTrue(connDao.rows.isEmpty())
    }

    @Test
    fun `forget host key clears the pin on edits`() = runTest(mainDispatcher) {
        connDao.insert(
            ConnectionEntity(
                id = 8L,
                displayName = "d",
                username = "u",
                host = "h",
                serverFingerprint = "SHA256:x",
            )
        )
        val vm = viewModel(connectionId = 8L)
        assertTrue(vm.state.value.hasPinnedKey)
        vm.forgetHostKey()
        assertFalse(vm.state.value.hasPinnedKey)
        assertTrue(vm.state.value.hostKeyForgotten)
        assertNull(connDao.rows[8L]?.serverFingerprint)
    }

    @Test
    fun `forget host key on a new form does nothing`() = runTest(mainDispatcher) {
        val vm = viewModel()
        vm.forgetHostKey()
        assertFalse(vm.state.value.hostKeyForgotten)
    }

    @Test
    fun `test connection rejects bad input before any probing`() = runTest(mainDispatcher) {
        val vm = viewModel()
        // Blank host: rejected without a socket attempt.
        vm.updateHost("   ")
        vm.testConnection()
        assertEquals(false, vm.state.value.testOk)
        assertFalse(vm.state.value.isTesting)
        assertNotNull(vm.state.value.testResult)

        // Port outside 1..65535: same immediate rejection.
        val vm2 = viewModel()
        vm2.updateHost("example.com")
        vm2.updatePort("0")
        vm2.testConnection()
        assertEquals(false, vm2.state.value.testOk)
        assertFalse(vm2.state.value.isTesting)
    }
}