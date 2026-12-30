package com.sangiorgisrl.screenlink.ui.screens

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The rules the session-name field enforces before Create may fire.
 *
 * `screen` rejects names outside [A-Za-z0-9._-], so the field filters while the user
 * types and gates the button on the same pattern. These are the two halves of that
 * contract: what survives typing, and what the server would accept.
 */
class ScreenSessionNameTest {

    @Test
    fun `the filter keeps letters digits dash underscore and dot`() {
        assertEquals("prod-db_01.test", screenNameFilter("prod-db_01.test"))
    }

    @Test
    fun `the filter strips everything screen would reject`() {
        assertEquals("prod-db_01test", screenNameFilter("prod-db_01 (test)!"))
        assertEquals("mysession", screenNameFilter("my session"))
        assertEquals("ab", screenNameFilter("a/b"))
        assertEquals("tabbedname", screenNameFilter("tabbed name"))
    }

    @Test
    fun `the filter caps the name at 64 characters`() {
        assertEquals(64, screenNameFilter("a".repeat(100)).length)
        // The cap applies after filtering, not to the raw input.
        val input = "!".repeat(35) + "b".repeat(35)
        assertEquals("b".repeat(35), screenNameFilter(input))
    }

    @Test
    fun `the filter keeps unicode letters even though the gate will reject them`() {
        // Deliberate: filtering is permissive, acceptance is the strict regex check.
        assertEquals("café", screenNameFilter("café"))
    }

    @Test
    fun `an empty or blank name is never accepted`() {
        assertFalse(screenNameAccepted(""))
        assertFalse(screenNameAccepted("   "))
        assertFalse(screenNameAccepted("\t\n"))
    }

    @Test
    fun `a plain screen-legal name is accepted`() {
        assertTrue(screenNameAccepted("build"))
        assertTrue(screenNameAccepted("prod-db_01"))
        assertTrue(screenNameAccepted("my.session-01_test"))
        assertTrue(screenNameAccepted("a"))
    }

    @Test
    fun `the acceptance gate is the same regex screen enforces`() {
        assertFalse(screenNameAccepted("a".repeat(65)), "65 characters is past the cap")
        assertTrue(screenNameAccepted("a".repeat(64)), "64 characters is the cap")
        assertFalse(screenNameAccepted("with space"))
        assertFalse(screenNameAccepted("slash/name"))
        assertFalse(screenNameAccepted("tilde~name"))
        assertFalse(screenNameAccepted("café"), "the regex is ASCII-only")
    }

    @Test
    fun `whatever the filter produces is always acceptable when non-blank`() {
        // The two functions are a pair: filter output fed back into the gate must pass,
        // otherwise the Create button could light up on a name screen would still refuse.
        val samples = listOf("build", "prod-db_01 (test)!", "a".repeat(100), "...", "___", "x9.Y-z_w")
        for (sample in samples) {
            val filtered = screenNameFilter(sample)
            if (filtered.isNotBlank()) {
                assertTrue(screenNameAccepted(filtered), "filtered '$filtered' must be accepted")
            }
        }
    }
}