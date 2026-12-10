package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * The two throughput numbers - an estimate while a turn streams, an exact rate
 * once the harness reports its token counts. Both are shown to the user as a
 * reading, so what they refuse to report matters as much as what they report.
 */
class AgentThroughputTest {

    @Test
    fun `the live estimate is a rounded character count over four`() {
        assertEquals(0L, AgentThroughput.estimatedTokens(0))
        assertEquals(1L, AgentThroughput.estimatedTokens(4))
        // 6 characters is 1.5 tokens: nearest, not truncated down to 1.
        assertEquals(2L, AgentThroughput.estimatedTokens(6))
        assertEquals(25L, AgentThroughput.estimatedTokens(100))
    }

    @Test
    fun `a rate over a real window is a whole tokens-per-second`() {
        assertEquals(20L, AgentThroughput.perSecond(tokens = 100L, windowMs = 5_000L))
        // 100 tokens in 8 s is 12.5: rounded, because "12.5 tok/s" claims a
        // precision the harness numbers do not have.
        assertEquals(13L, AgentThroughput.perSecond(tokens = 100L, windowMs = 8_000L))
    }

    @Test
    fun `nothing is reported before the window or the tokens are meaningful`() {
        assertNull(AgentThroughput.perSecond(tokens = 0L, windowMs = 60_000L))
        assertNull(AgentThroughput.perSecond(tokens = -5L, windowMs = 60_000L))
        // The first delta lands a fraction of a second after generation starts;
        // averaging over it would print a huge, meaningless rate.
        assertNull(AgentThroughput.perSecond(tokens = 3L, windowMs = AgentThroughput.MIN_WINDOW_MS - 1L))
        assertNull(AgentThroughput.perSecond(tokens = 3L, windowMs = -1L))
    }

    @Test
    fun `the live estimate and the exact rate share the same floor`() {
        assertNull(AgentThroughput.estimate(chars = 400, windowMs = 300L), "a 300 ms window is noise")
        assertEquals(25L, AgentThroughput.estimate(chars = 500, windowMs = 5_000L))

        assertNull(AgentThroughput.exact(generatedTokens = null, generationMs = 5_000L))
        assertNull(AgentThroughput.exact(generatedTokens = 100L, generationMs = null))
        assertEquals(20L, AgentThroughput.exact(generatedTokens = 100L, generationMs = 5_000L))
    }
}
