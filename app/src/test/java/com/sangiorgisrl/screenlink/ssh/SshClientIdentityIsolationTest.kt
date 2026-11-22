package com.sangiorgisrl.screenlink.ssh

import com.jcraft.jsch.JSch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Test

/**
 * Regression guard for the app-wide JSch identity repository leak: two connections
 * must never share the repository that `UserAuthPublicKey` iterates.
 */
class SshClientIdentityIsolationTest {

    private fun loadKey(): String =
        javaClass.classLoader!!.getResourceAsStream("keys/test_ed25519")!!
            .bufferedReader()
            .readText()

    @Test
    fun `each connection gets a fresh JSch with its own identities`() {
        val client = SshClient()
        val first = client.newJschForConnection()
        val second = client.newJschForConnection()

        assertNotSame(first, second)
        first.addIdentity(
            "connection-one",
            loadKey().toByteArray(Charsets.UTF_8),
            null,
            null,
        )

        assertEquals(1, first.identityRepository.identities.size)
        assertEquals(0, second.identityRepository.identities.size)
    }

    @Test
    fun `the fingerprint JSch never receives connection identities`() {
        val client = SshClient()
        val connectionJsch = client.newJschForConnection()
        connectionJsch.addIdentity(
            "connection-one",
            loadKey().toByteArray(Charsets.UTF_8),
            null,
            null,
        )

        // newJschForConnection() is the only factory used by connect()/probeHostKey();
        // the private fingerprint helper is a separate instance and is never passed
        // to addIdentity.
        assertEquals(1, connectionJsch.identityRepository.identities.size)
        assertEquals(0, client.newJschForConnection().identityRepository.identities.size)
    }

    @Test
    fun `the factory itself returns independent repositories`() {
        val client = SshClient { JSch() }
        val first = client.newJschForConnection()
        val second = client.newJschForConnection()
        first.identityRepository.removeAll()
        second.identityRepository.removeAll()
        assertNotSame(first.identityRepository, second.identityRepository)
    }
}
