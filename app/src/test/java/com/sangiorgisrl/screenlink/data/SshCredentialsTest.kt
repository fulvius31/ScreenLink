package com.sangiorgisrl.screenlink.data

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SshCredentialsTest {

    @Test
    fun `connection toString redacts the password`() {
        val connection = SshConnection(
            id = 7L,
            displayName = "lab",
            username = "ops",
            host = "host.example",
            port = 22,
            password = "hunter2",
            screenSessionName = null,
            serverFingerprint = "SHA256:AAA",
        )

        val text = connection.toString()
        assertFalse(text.contains("hunter2"))
        assertTrue(text.contains("password=<redacted>"))
        assertTrue(text.contains("host.example"))
    }

    @Test
    fun `key toString redacts private material and passphrase`() {
        val key = SshKeyCredential(
            id = 8L,
            name = "id_ed25519",
            privateKey = "PRIVATE KEY MATERIAL",
            passphrase = "key-passphrase",
        )

        val text = key.toString()
        assertFalse(text.contains("PRIVATE KEY MATERIAL"))
        assertFalse(text.contains("key-passphrase"))
        assertTrue(text.contains("privateKey=<redacted>"))
        assertTrue(text.contains("passphrase=<redacted>"))
    }
}
