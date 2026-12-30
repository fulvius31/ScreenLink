package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OpenCodeRefusalPolicyTest {

    @Test
    fun `owned server tells the user to restart this session`() {
        val text = refusedPasswordMessage(
            owned = true, parentChild = false, ownerBorrowed = false, status = 401,
        )
        assertTrue(text.contains("Stop the session and start it again"), text)
    }

    @Test
    fun `child directs the user to the parent server`() {
        val text = refusedPasswordMessage(
            owned = false, parentChild = true, ownerBorrowed = false, status = 401,
        )
        assertTrue(text.contains("parent OpenCode server"), text)
        assertTrue(text.contains("parent session"), text)
    }

    @Test
    fun `owner-borrowed session directs the user to the owner session`() {
        val text = refusedPasswordMessage(
            owned = false, parentChild = false, ownerBorrowed = true, status = 401,
        )
        assertTrue(text.contains("owned by another session"), text)
        assertTrue(text.contains("owner session"), text)
    }

    @Test
    fun `external passwordless server says to start it without a password`() {
        val text = refusedPasswordMessage(
            owned = false, parentChild = false, ownerBorrowed = false, status = 401,
        )
        assertTrue(text.contains("without a password"), text)
        assertFalse(text.contains("with a known password"), text)
    }
}
