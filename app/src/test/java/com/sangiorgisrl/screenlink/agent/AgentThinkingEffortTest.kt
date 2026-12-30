package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The effort ladder is this app's, not any harness's: every wire value that
 * leaves the app is produced here, so the parsing rules below are the contract
 * the adapters, the store and the picker all rely on.
 */
class AgentThinkingEffortTest {

    @Test
    fun `the default level has no wire value`() {
        assertNull(AgentThinkingEffort.DEFAULT.wire)
        // Every other level sends its own id, verbatim.
        for (level in AgentThinkingEffort.offered) {
            assertEquals(level.id, level.wire)
        }
    }

    @Test
    fun `the ladder is ordered and excludes the no-choice row`() {
        assertEquals(
            listOf("low", "medium", "high", "xhigh", "max"),
            AgentThinkingEffort.offered.map { it.id },
        )
        // DEFAULT stays first in entries: the picker lists it before the ladder.
        assertEquals(AgentThinkingEffort.DEFAULT, AgentThinkingEffort.entries.first())
    }

    @Test
    fun `wireOrNull accepts only real ladder levels`() {
        for (level in AgentThinkingEffort.offered) {
            assertEquals(level, AgentThinkingEffort.wireOrNull(level.id))
        }
        // Case and surrounding space are the user's, the wire value is not:
        // a typed level resolves, an unknown one never reaches a payload.
        assertEquals(AgentThinkingEffort.HIGH, AgentThinkingEffort.wireOrNull(" High "))
        assertNull(AgentThinkingEffort.wireOrNull("default"))
        assertNull(AgentThinkingEffort.wireOrNull(""))
        assertNull(AgentThinkingEffort.wireOrNull(null))
        assertNull(AgentThinkingEffort.wireOrNull("ultra"))
    }

    @Test
    fun `fromId falls back to the default for anything unknown`() {
        // A session file written by an older build, or a hand-edited one,
        // decodes to "no choice" rather than failing the load.
        assertEquals(AgentThinkingEffort.MEDIUM, AgentThinkingEffort.fromId("medium"))
        assertEquals(AgentThinkingEffort.DEFAULT, AgentThinkingEffort.fromId("xhighh"))
        assertEquals(AgentThinkingEffort.DEFAULT, AgentThinkingEffort.fromId(""))
        assertEquals(AgentThinkingEffort.DEFAULT, AgentThinkingEffort.fromId(null))
        assertEquals(AgentThinkingEffort.DEFAULT, AgentThinkingEffort.fromId("default"))
    }

    @Test
    fun `every level has a localized label`() {
        for (level in AgentThinkingEffort.entries) {
            assertTrue(level.labelRes != 0)
            assertFalse(level.id.isBlank())
        }
    }
}