package com.sangiorgisrl.screenlink.ui.viewmodel

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FormStateRedactionTest {

    @Test
    fun `connection form state redacts the typed password`() {
        val text = ConnectionFormViewModel.FormState(
            displayName = "lab",
            username = "ops",
            host = "host.example",
            password = "hunter2",
        ).toString()

        assertFalse(text.contains("hunter2"))
        assertTrue(text.contains("password=<redacted>"))
        assertTrue(text.contains("host.example"))
    }

    @Test
    fun `key form state redacts private material and passphrase`() {
        val text = KeyFormViewModel.KeyFormState(
            name = "phone",
            privateKey = "-----BEGIN OPENSSH PRIVATE KEY-----secret",
            passphrase = "key-passphrase",
            publicKey = "ssh-ed25519 AAAATEST phone",
        ).toString()

        assertFalse(text.contains("PRIVATE KEY-----secret"))
        assertFalse(text.contains("key-passphrase"))
        assertTrue(text.contains("privateKey=<redacted>"))
        assertTrue(text.contains("passphrase=<redacted>"))
    }
}
