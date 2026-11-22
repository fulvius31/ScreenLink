package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Agent output is remote text rendered by Compose, never by a terminal emulator.
 * These cases pin the security boundary (control/escape removal) and the layout
 * boundary (CRLF normalization and a hard cap).
 */
class AgentSanitizerTest {

    @Test
    fun `ANSI CSI and SGR sequences are removed`() {
        assertEquals(
            "red plain",
            AgentSanitizer.clean("\u001B[31mred\u001B[0m \u001B[1mplain\u001B[m"),
        )
        assertEquals("c1", AgentSanitizer.clean("c\u009B31m1"))
    }

    @Test
    fun `OSC clipboard and hyperlink writes are removed`() {
        assertEquals(
            "link",
            AgentSanitizer.clean("\u001B]8;;https://example.test\u0007link\u001B]8;;\u0007"),
        )
        assertEquals("x", AgentSanitizer.clean("\u009D0;not copied\u001B\\x"))
    }

    @Test
    fun `DCS APC and PM payloads are removed`() {
        assertEquals("a", AgentSanitizer.clean("a\u001BPpayload\u001B\\"))
        assertEquals("b", AgentSanitizer.clean("b\u001B_apc payload\u001B\\"))
        assertEquals("c", AgentSanitizer.clean("c\u001B^pm payload\u001B\\"))
        assertEquals("d", AgentSanitizer.clean("d\u0090dcs\u001B\\"))
    }

    @Test
    fun `CRLF becomes LF and a bare CR is dropped`() {
        assertEquals("a\nbc\n", AgentSanitizer.clean("a\r\nb\rc\n"))
    }

    @Test
    fun `other control bytes are dropped but tabs and newlines survive`() {
        assertEquals("a\tb\nc", AgentSanitizer.clean("a\tb\nc\u0000\u0008\u007F"))
    }

    @Test
    fun `C1 and bidirectional control characters are removed`() {
        assertEquals(
            "safeevil",
            AgentSanitizer.clean("safe\u0084\u202Eevil\u202C\u2066\u2069\uFEFF"),
        )
    }

    @Test
    fun `an unterminated escape cannot swallow the rest of the string`() {
        assertEquals("text", AgentSanitizer.clean("text\u001B"))
        assertEquals("", AgentSanitizer.clean("\u001B]unterminated"))
        assertEquals("", AgentSanitizer.clean("\u001B[999"))
    }

    @Test
    fun `overlong text is capped with a visible suffix`() {
        val max = 10
        val cleaned = AgentSanitizer.clean("a".repeat(50), maxChars = max)
        assertTrue(cleaned.startsWith("a".repeat(max)))
        assertTrue(cleaned.endsWith("[output truncated]"))
        assertEquals(max + "\n… [output truncated]".length, cleaned.length)
    }

    @Test
    fun `the cap never splits a surrogate pair`() {
        val max = 10
        val cleaned = AgentSanitizer.clean("a".repeat(max - 1) + "😀" + "tail", maxChars = max)
        assertFalse(cleaned.any { it.isHighSurrogate() || it.isLowSurrogate() })
        assertTrue(cleaned.endsWith("[output truncated]"))
    }

    @Test
    fun `empty input stays empty`() {
        assertEquals("", AgentSanitizer.clean(""))
    }
}
