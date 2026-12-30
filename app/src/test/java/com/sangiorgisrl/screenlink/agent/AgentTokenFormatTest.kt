package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The compact display of token counts and context percentages. The numbers
 * themselves come from the harness; this only shortens them, so the guards
 * here are about the shortening staying honest: exact below a thousand, one
 * decimal above it, and never a percentage against a window that was not
 * reported.
 */
class AgentTokenFormatTest {

    @Test
    fun `counts below a thousand stay exact`() {
        assertEquals("0", AgentTokenFormat.count(0))
        assertEquals("942", AgentTokenFormat.count(942))
        assertEquals("999", AgentTokenFormat.count(999))
    }

    @Test
    fun `counts are abbreviated the way a terminal status line does`() {
        assertEquals("1K", AgentTokenFormat.count(1_000))
        assertEquals("6.3K", AgentTokenFormat.count(6_300))
        assertEquals("12.4K", AgentTokenFormat.count(12_431))
        assertEquals("258K", AgentTokenFormat.count(258_000))
        assertEquals("1M", AgentTokenFormat.count(1_000_000))
        assertEquals("1.5M", AgentTokenFormat.count(1_500_000))
    }

    @Test
    fun `a percentage is only computed against a positive window`() {
        assertEquals("?", AgentTokenFormat.percent(10, 0))
        assertEquals("?", AgentTokenFormat.percent(10, -1))
        assertEquals("0%", AgentTokenFormat.percent(0, 258_000))
        assertEquals("<1%", AgentTokenFormat.percent(10, 258_000))
        assertEquals("5%", AgentTokenFormat.percent(12_900, 258_000))
        assertEquals("50%", AgentTokenFormat.percent(129_000, 258_000))
        assertEquals("99%+", AgentTokenFormat.percent(258_000, 258_000))
    }
}