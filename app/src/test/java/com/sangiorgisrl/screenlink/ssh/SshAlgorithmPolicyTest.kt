package com.sangiorgisrl.screenlink.ssh

import com.jcraft.jsch.JSch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/**
 * JSch's own defaults still advertise HMAC-SHA1. This test runs the same policy
 * the app applies at startup and inspects the real JSch configuration, so a
 * library upgrade that re-introduces a weak default cannot ship unnoticed.
 */
class SshAlgorithmPolicyTest {

    @Test
    fun `sha1 macs are not negotiable`() {
        SshAlgorithmPolicy.apply()

        val macs = JSch.getConfig("mac.s2c")
        assertEquals(
            "hmac-sha2-256-etm@openssh.com,hmac-sha2-512-etm@openssh.com," +
                "hmac-sha2-256,hmac-sha2-512",
            macs,
        )
        assertFalse(macs.contains("hmac-sha1", ignoreCase = true))
        assertEquals(macs, JSch.getConfig("mac.c2s"))
    }

    @Test
    fun `legacy host keys and ciphers are not offered`() {
        SshAlgorithmPolicy.apply()

        val hostKeys = JSch.getConfig("server_host_key")
        assertFalse(hostKeys.contains("ssh-rsa", ignoreCase = true))
        assertFalse(hostKeys.contains("ssh-dss", ignoreCase = true))

        val pubkey = JSch.getConfig("PubkeyAcceptedAlgorithms")
        assertFalse(pubkey.contains("ssh-rsa", ignoreCase = true))
        assertFalse(pubkey.contains("ssh-dss", ignoreCase = true))

        for (direction in listOf("cipher.s2c", "cipher.c2s")) {
            val ciphers = JSch.getConfig(direction)
            assertFalse(ciphers.contains("cbc", ignoreCase = true), direction)
            assertFalse(ciphers.contains("3des", ignoreCase = true), direction)
        }
        for (direction in listOf("compression.s2c", "compression.c2s")) {
            assertEquals("none", JSch.getConfig(direction), direction)
        }
        val kex = JSch.getConfig("kex")
        assertFalse(kex.contains("sha1", ignoreCase = true))
        assertFalse(kex.contains("diffie-hellman-group1-sha1", ignoreCase = true))
        assertEquals(
            "mlkem768x25519-sha256,curve25519-sha256,curve25519-sha256@libssh.org," +
                "ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521," +
                "diffie-hellman-group-exchange-sha256,diffie-hellman-group16-sha512," +
                "diffie-hellman-group18-sha512,diffie-hellman-group14-sha256",
            kex,
        )
    }
}
