package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * `codex app-server` has no `--profile` flag, so a profile is applied by turning
 * its file into `-c key=value` overrides. These tests pin what is forwarded and,
 * more importantly, what is refused instead of guessed.
 */
class CodexProfilesTest {

    @Test
    fun `profile names cannot escape the config directory`() {
        assertTrue(CodexProfiles.isValidName("work"))
        assertTrue(CodexProfiles.isValidName("fast-gpt5_1"))
        assertTrue(CodexProfiles.isValidName("a.b"))
        assertFalse(CodexProfiles.isValidName(""))
        assertFalse(CodexProfiles.isValidName(".hidden"))
        assertFalse(CodexProfiles.isValidName("../other"))
        assertFalse(CodexProfiles.isValidName("a/b"))
        assertFalse(CodexProfiles.isValidName("with space"))
        assertFalse(CodexProfiles.isValidName("a".repeat(CodexProfiles.MAX_NAME_LENGTH + 1)))
    }

    @Test
    fun `top level assignments become config overrides`() {
        val parsed = CodexProfiles.overrides(
            """
            # a comment
            model = "gpt-6.2-sol"
            model_provider = "homelab"

            approval_policy = "on-request"
            """.trimIndent()
        )
        assertEquals(
            listOf(
                """model="gpt-6.2-sol"""",
                """model_provider="homelab"""",
                """approval_policy="on-request"""",
            ),
            parsed.args,
        )
        assertEquals(0, parsed.skipped)
    }

    @Test
    fun `tables are forwarded as dotted paths`() {
        val parsed = CodexProfiles.overrides(
            """
            [model_providers.local]
            name = "Local"
            base_url = "http://127.0.0.1:8080/v1"

            [features]
            web_search = true
            """.trimIndent()
        )
        assertEquals(
            listOf(
                """model_providers.local.name="Local"""",
                """model_providers.local.base_url="http://127.0.0.1:8080/v1"""",
                """features.web_search=true""",
            ),
            parsed.args,
        )
    }

    @Test
    fun `comments after a value are stripped but a hash inside a string is kept`() {
        val parsed = CodexProfiles.overrides(
            """
            model = "gpt-6.2-sol" # the fast one
            instructions = "use #tags"
            """.trimIndent()
        )
        assertEquals(
            listOf(
                """model="gpt-6.2-sol"""",
                """instructions="use #tags"""",
            ),
            parsed.args,
        )
    }

    @Test
    fun `values that cannot be one argument are skipped and counted`() {
        val parsed = CodexProfiles.overrides(
            """
            instructions = ${"\"\"\""}multi
            line${"\"\"\""}
            notes = [
              "a",
              "b",
            ]
            [[plugins]]
            name = "x"
            """.trimIndent()
        )
        // Nothing here is safe to express as one `-c` argument.
        assertTrue(parsed.args.isEmpty())
        assertTrue(parsed.skipped >= 3, "skipped=${parsed.skipped}")
    }

    @Test
    fun `inline tables and arrays stay one value`() {
        val parsed = CodexProfiles.overrides(
            """
            tools = ["a", "b"]
            headers = { "X-Test" = "1" }
            """.trimIndent()
        )
        assertEquals(
            listOf(
                """tools=["a", "b"]""",
                """headers={ "X-Test" = "1" }""",
            ),
            parsed.args,
        )
    }

    @Test
    fun `the remote path honors CODEX_HOME`() {
        assertEquals(
            "\"\${CODEX_HOME:-\$HOME/.codex}/work.config.toml\"",
            CodexProfiles.remotePathExpression("work"),
        )
    }
}
