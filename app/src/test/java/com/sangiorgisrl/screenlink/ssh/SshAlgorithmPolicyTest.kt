package com.sangiorgisrl.screenlink.ssh

import com.jcraft.jsch.JSch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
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
            "curve25519-sha256,curve25519-sha256@libssh.org," +
                "ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521," +
                "diffie-hellman-group-exchange-sha256,diffie-hellman-group16-sha512," +
                "diffie-hellman-group18-sha512,diffie-hellman-group14-sha256",
            kex,
        )
        // The global default keeps the post-quantum KEX out: OpenSSH negotiates by
        // its own preference, so offering mlkem768x25519-sha256 to a modern server
        // guarantees the 1 KB+ hybrid packets a 1400-MTU VPN path drops. A Wi-Fi
        // session opts in per-session (see kex(true)) where the path has the headroom.
        assertFalse(kex.contains("mlkem"), "the global default must stay mobile-safe")
        assertEquals(SshAlgorithmPolicy.kex(includePostQuantum = false), kex)
    }

    @Test
    fun `the KEX override is per session, not process-wide`() {
        // JSch reads a session's own config before its static table. That is what
        // lets one Wi-Fi dial offer the hybrid while a concurrent mobile dial does
        // not, without either connection changing the other.
        SshAlgorithmPolicy.apply()
        val wifi = JSch().getSession("u", "host", 22)
        val mobile = JSch().getSession("u", "host", 22)
        wifi.setConfig("kex", SshAlgorithmPolicy.kex(includePostQuantum = true))
        mobile.setConfig("kex", SshAlgorithmPolicy.kex(includePostQuantum = false))
        assertTrue(wifi.getConfig("kex").contains(SshAlgorithmPolicy.POST_QUANTUM_KEX))
        assertFalse(mobile.getConfig("kex").contains("mlkem"))
        // The global default must stay mobile-safe even after a session opts in.
        assertFalse(JSch.getConfig("kex").contains("mlkem"))
    }

    @Test
    fun `a Wi-Fi session can opt into the post-quantum KEX`() {
        val quantum = SshAlgorithmPolicy.kex(includePostQuantum = true)
        assertTrue(
            quantum.startsWith("${SshAlgorithmPolicy.POST_QUANTUM_KEX},"),
            "the hybrid KEX must be first so OpenSSH picks it",
        )
        assertTrue(quantum.contains("curve25519-sha256"))
        assertFalse(quantum.contains("sha1", ignoreCase = true))
    }
}
