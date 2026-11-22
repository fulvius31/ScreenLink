package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AgentRunnerOwnershipTest {

    @Test
    fun `a replacement runner owns the session and old cleanup is inert`() {
        val ownership = AgentRunnerOwnership()
        val first = ownership.begin("session-1")
        assertTrue(ownership.isCurrent("session-1", first))

        val second = ownership.begin("session-1")
        assertTrue(ownership.isCurrent("session-1", second))
        assertFalse(ownership.isCurrent("session-1", first))

        // The old cleanup must not remove the replacement's token.
        ownership.finish("session-1", first)
        assertTrue(ownership.isCurrent("session-1", second))

        ownership.finish("session-1", second)
        assertFalse(ownership.isCurrent("session-1", second))
    }

    @Test
    fun `ownership is independent per session`() {
        val ownership = AgentRunnerOwnership()
        val first = ownership.begin("session-1")
        val second = ownership.begin("session-2")
        ownership.finish("session-1", first)
        assertFalse(ownership.isCurrent("session-1", first))
        assertTrue(ownership.isCurrent("session-2", second))
    }
}
