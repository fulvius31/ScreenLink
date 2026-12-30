package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AgentVersionParserTest {

    @Test
    fun `codex-cli prefixes are removed`() {
        assertEquals(
            "0.171.0",
            AgentVersionParser.parse(AgentHarness.CODEX, "codex-cli 0.171.0"),
        )
    }

    @Test
    fun `a Claude banner does not hide the version line`() {
        assertEquals(
            "2.1.289 (Claude Code)",
            AgentVersionParser.parse(
                AgentHarness.CLAUDE,
                "Welcome to the build box\n2.1.289 (Claude Code)",
            ),
        )
    }

    @Test
    fun `an OpenCode version is not the command path`() {
        assertEquals(
            "1.0.0",
            AgentVersionParser.parse(AgentHarness.OPENCODE, "1.0.0"),
        )
    }

    @Test
    fun `control sequences are stripped`() {
        assertEquals(
            "1.2.3",
            AgentVersionParser.parse(AgentHarness.OPENCODE, "\u001B[32m1.2.3\u001B[0m"),
        )
    }

    @Test
    fun `blank output has no version`() {
        assertNull(AgentVersionParser.parse(AgentHarness.OPENCODE, "\n  \n"))
    }
}
