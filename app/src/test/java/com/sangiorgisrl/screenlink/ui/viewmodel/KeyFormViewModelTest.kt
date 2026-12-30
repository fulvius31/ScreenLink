package com.sangiorgisrl.screenlink.ui.viewmodel

import android.app.Application
import com.sangiorgisrl.screenlink.data.ConnectionRepository
import com.sangiorgisrl.screenlink.ssh.GeneratedSshKey
import com.sangiorgisrl.screenlink.ssh.SshKeyGenerator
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
 * Tier 2: the add-key form. Generation is injected as a function so the test
 * controls the "key pair"; the save path runs the REAL [com.sangiorgisrl.screenlink.ssh.KeyValidation]
 * (JSch parses the PEM on the plain JVM) against the in-memory repository, so
 * the whole persist-and-encrypt contract is covered without a device.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KeyFormViewModelTest {

    private val mainDispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(mainDispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private val connDao = FakeConnectionDao()
    private val keyDao = FakeSshKeyDao()
    private val repository = ConnectionRepository(connDao, keyDao, FakeCrypto)

    private fun viewModel(
        generateKey: (String) -> GeneratedSshKey = { SshKeyGenerator.generateEd25519(it) },
    ) = KeyFormViewModel(Application(), repository, mainDispatcher, generateKey)

    private val fakePair = GeneratedSshKey(
        privateKeyPem = "-----BEGIN OPENSSH PRIVATE KEY-----\nFAKE\n-----END OPENSSH PRIVATE KEY-----",
        publicKeyOpenSsh = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIFAKE deploy",
    )

    @Test
    fun `generate requires a name first`() = runTest(mainDispatcher) {
        val vm = viewModel()
        vm.generate()
        assertNotNull(vm.state.value.error)
        assertFalse(vm.state.value.generating)
        assertEquals("", vm.state.value.privateKey)
    }

    @Test
    fun `generate fills the form with the injected pair`() = runTest(mainDispatcher) {
        var askedFor: String? = null
        val vm = viewModel { name -> askedFor = name; fakePair }
        vm.updateName("deploy")
        vm.generate()
        assertEquals("deploy", askedFor)
        val s = vm.state.value
        assertFalse(s.generating)
        assertNull(s.error)
        assertEquals(fakePair.privateKeyPem, s.privateKey)
        assertEquals(fakePair.publicKeyOpenSsh, s.publicKey)
        // The card only appears while the private field holds exactly this key.
        assertEquals(fakePair.publicKeyOpenSsh, s.generatedPublicKey)
    }

    @Test
    fun `generate failure is reported and clears the flag`() = runTest(mainDispatcher) {
        val vm = viewModel { throw RuntimeException("no entropy") }
        vm.updateName("deploy")
        vm.generate()
        assertFalse(vm.state.value.generating)
        assertNotNull(vm.state.value.error)
        assertEquals("", vm.state.value.privateKey)
    }

    @Test
    fun `generate asks before overwriting existing material`() = runTest(mainDispatcher) {
        val vm = viewModel { fakePair }
        vm.updateName("deploy")
        vm.updatePrivateKey("-----BEGIN OPENSSH PRIVATE KEY-----\nOLD\n-----END OPENSSH PRIVATE KEY-----")
        vm.generate()
        assertTrue(vm.state.value.confirmOverwrite)
        // Nothing was generated yet; the dialog decides.
        vm.dismissGenerate()
        assertFalse(vm.state.value.confirmOverwrite)
        vm.confirmGenerate()
        assertEquals(fakePair.privateKeyPem, vm.state.value.privateKey)
    }

    @Test
    fun `editing the private key invalidates the generated public key`() = runTest(mainDispatcher) {
        val vm = viewModel { fakePair }
        vm.updateName("deploy")
        vm.generate()
        // Hand-editing the private half must not leave a stale .pub in the field.
        vm.updatePrivateKey("hand edited")
        assertNull(vm.state.value.generatedPublicKey)
        assertEquals("", vm.state.value.publicKey)
    }

    @Test
    fun `a user-pasted public key survives private key edits`() = runTest(mainDispatcher) {
        val vm = viewModel()
        vm.updatePublicKey("ssh-ed25519 AAAA user-pasted")
        vm.updatePrivateKey("whatever")
        assertEquals("ssh-ed25519 AAAA user-pasted", vm.state.value.publicKey)
    }

    @Test
    fun `renaming relabels the generated public key line`() = runTest(mainDispatcher) {
        val vm = viewModel { fakePair }
        vm.updateName("deploy")
        vm.generate()
        vm.updateName("backup-box")
        val relabeled = vm.state.value.generatedPublicKey
        assertNotNull(relabeled)
        assertTrue(relabeled!!.startsWith("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIFAKE "))
        assertTrue(relabeled.endsWith(" backup-box"))
        // The field follows the card only while it still holds the generated line.
        assertEquals(relabeled, vm.state.value.publicKey)
    }

    @Test
    fun `save rejects a non-PEM without touching storage`() = runTest(mainDispatcher) {
        val vm = viewModel()
        vm.updateName("deploy")
        vm.updatePrivateKey("not a pem at all")
        var done: Boolean? = null
        vm.save { done = it }
        assertEquals(false, done)
        assertNotNull(vm.state.value.error)
        assertTrue(keyDao.rows.isEmpty())
    }

    @Test
    fun `save persists a generated key encrypted through the repository`() = runTest(mainDispatcher) {
        // Real generator + real KeyValidation (JSch on the JVM): the full path.
        val vm = viewModel()
        vm.updateName("deploy")
        vm.generate()
        var done: Boolean? = null
        vm.save { done = it }
        assertEquals(true, done)
        val row = keyDao.rows.values.single()
        assertEquals("deploy", row.name)
        assertTrue(row.privateKeyEnc.startsWith("enc:"))
        assertEquals("openssh", row.keyAlgo)
        // A generated PEM carries no passphrase inside it; a passphrase typed
        // before generation belongs to no key and must not be stored (the
        // after-generation case is covered by the next test).
        assertEquals("", row.passphraseEnc)
    }

    @Test
    fun `a passphrase typed after generation is dropped on save`() = runTest(mainDispatcher) {
        val vm = viewModel()
        vm.updateName("deploy")
        vm.generate()
        vm.updatePassphrase("typed-after")
        var done: Boolean? = null
        vm.save { done = it }
        assertEquals(true, done)
        val row = keyDao.rows.values.single()
        assertEquals("", row.passphraseEnc)
    }
}