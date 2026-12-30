package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The slash-command registry. The contract under test is the honest one: a
 * command is only carried when the harness's machine protocol really implements
 * it, anything else is refused with a reason, and no unknown `/...` text is
 * ever sent to a model as a guess.
 */
class SlashCommandsTest {

    // ---- parsing ---------------------------------------------------------

    @Test
    fun `ordinary text is not a command`() {
        assertNull(SlashCommands.parse("hello"))
        assertNull(SlashCommands.parse(""))
        assertNull(SlashCommands.parse("   "))
        // A slash that is not the first character is ordinary text.
        assertNull(SlashCommands.parse("please /deploy this"))
    }

    @Test
    fun `a path-like first token is a prompt, not a command`() {
        // "/home/asangior/file" must reach the model instead of being refused.
        assertNull(SlashCommands.parse("/home/asangior/file"))
        assertNull(SlashCommands.parse("/"))
        assertNull(SlashCommands.parse("/ deploy"))
    }

    @Test
    fun `a command with no argument parses to an empty argument`() {
        val invocation = SlashCommands.parse("/model")
        assertNotNull(invocation)
        assertEquals("model", invocation!!.name)
        assertEquals("", invocation.args)
    }

    @Test
    fun `arguments keep their text and lose surrounding spaces`() {
        assertEquals("gpt-5.1-codex", SlashCommands.parse("  /model   gpt-5.1-codex   ")!!.args)
        assertEquals("base=origin/main", SlashCommands.parse("/review base=origin/main")!!.args)
    }

    @Test
    fun `the command name is case insensitive but the argument is not`() {
        assertEquals("compact", SlashCommands.parse("/COMPACT")!!.name)
        assertEquals("gpt-5.1-Codex", SlashCommands.parse("/model gpt-5.1-Codex")!!.args)
    }

    @Test
    fun `an over-long command token is not a command`() {
        assertNull(SlashCommands.parse("/" + "x".repeat(65)))
    }

    // ---- per-harness support matrix --------------------------------------

    @Test
    fun `local commands are local for every harness`() {
        for (harness in AgentHarness.entries) {
            assertEquals(SlashAction.LOCAL, SlashCommands.resolve(harness, "help")?.action, harness.name)
            assertEquals(SlashAction.LOCAL, SlashCommands.resolve(harness, "status")?.action, harness.name)
            assertEquals(SlashAction.LOCAL, SlashCommands.resolve(harness, "usage")?.action, harness.name)
            assertEquals(SlashAction.LOCAL, SlashCommands.resolve(harness, "stop")?.action, harness.name)
            // /exit must never be forwarded: every harness would read the word.
            assertEquals(SlashAction.LOCAL, SlashCommands.resolve(harness, "exit")?.action, harness.name)
        }
    }

    @Test
    fun `codex commands map to app-server calls`() {
        val harness = AgentHarness.CODEX
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "compact")?.action)
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "models")?.action)
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "model")?.action)
        // The v2 turn/start schema carries an effort override, so /effort is a
        // real app-server call rather than forwarded text.
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "effort")?.action)
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "review")?.action)
        // thread/start accepts `sessionStartSource: "clear"`, which starts a
        // replacement thread with empty history.
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "clear")?.action)
        // The app-server has no diff, share or permission-mode call.
        assertEquals(SlashAction.UNSUPPORTED, SlashCommands.resolve(harness, "diff")?.action)
        assertNull(SlashCommands.resolve(harness, "share"))
        assertEquals(SlashAction.UNSUPPORTED, SlashCommands.resolve(harness, "permissions")?.action)
    }

    @Test
    fun `claude commands map to control requests and forwarded text`() {
        val harness = AgentHarness.CLAUDE
        // Claude's own input processor implements /compact and /init, so the
        // raw line is the correct machine instruction.
        assertEquals(SlashAction.FORWARD, SlashCommands.resolve(harness, "compact")?.action)
        assertEquals(SlashAction.FORWARD, SlashCommands.resolve(harness, "init")?.action)
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "model")?.action)
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "permissions")?.action)
        // `list_models` is a real control call on Claude Code 2.1.289, so /models
        // asks the CLI rather than guessing. review, share and diff have no
        // stream-json equivalent at all.
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "models")?.action)
        // Claude Code implements /effort in its own input processor the way it
        // does /compact, so the raw line is the machine instruction.
        assertEquals(SlashAction.FORWARD, SlashCommands.resolve(harness, "effort")?.action)
        // /clear is dispatchable through the SDK (Claude Code 2.1.117+) as a
        // prompt line; the CLI answers with `conversation_reset`.
        assertEquals(SlashAction.FORWARD, SlashCommands.resolve(harness, "clear")?.action)
        assertNull(SlashCommands.resolve(harness, "review"))
        assertNull(SlashCommands.resolve(harness, "share"))
        assertNull(SlashCommands.resolve(harness, "diff"))
    }

    @Test
    fun `opencode commands map to server routes`() {
        val harness = AgentHarness.OPENCODE
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "compact")?.action)
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "models")?.action)
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "model")?.action)
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "share")?.action)
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "unshare")?.action)
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "diff")?.action)
        assertNull(SlashCommands.resolve(harness, "review"))
        assertEquals(SlashAction.UNSUPPORTED, SlashCommands.resolve(harness, "init")?.action)
        // Measured on `opencode v2.4.2`: the catalogue exposes each model's
        // effort variants and the session model ref carries the chosen one, so
        // /effort is a real protocol call. The adapter refuses a level the
        // model does not offer; it never lands in routeMisses.
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "effort")?.action)
        // The TUI's /clear is an alias of /new; the machine equivalent is a
        // replacement session through POST /api/session (v2) or /session (v1).
        assertEquals(SlashAction.REMOTE, SlashCommands.resolve(harness, "clear")?.action)
    }

    @Test
    fun `a command another harness has is absent here, never forwarded`() {
        assertNull(SlashCommands.resolve(AgentHarness.OPENCODE, "review"))
        assertNull(SlashCommands.resolve(AgentHarness.CLAUDE, "review"))
        assertNull(SlashCommands.resolve(AgentHarness.CLAUDE, "diff"))
        assertNull(SlashCommands.resolve(AgentHarness.CODEX, "share"))
        assertNull(SlashCommands.resolve(AgentHarness.OPENCODE, "permissions"))
        assertNull(SlashCommands.resolve(AgentHarness.CODEX, "undo"))
    }

    @Test
    fun `aliases resolve to the same command as their canonical name`() {
        for (harness in AgentHarness.entries) {
            assertEquals(
                SlashCommands.resolve(harness, "compact")?.name,
                SlashCommands.resolve(harness, "summarize")?.name,
                harness.name,
            )
            assertEquals(
                SlashCommands.resolve(harness, "stop")?.name,
                SlashCommands.resolve(harness, "cancel")?.name,
                harness.name,
            )
            assertEquals(
                SlashCommands.resolve(harness, "exit")?.name,
                SlashCommands.resolve(harness, "quit")?.name,
                harness.name,
            )
        }
    }

    @Test
    fun `an unknown command resolves to nothing so the caller can reject it`() {
        for (harness in AgentHarness.entries) {
            assertNull(SlashCommands.resolve(harness, "frobnicate"))
            assertNull(SlashCommands.resolve(harness, ""))
        }
    }

    @Test
    fun `a side question is carried per harness as that harness actually implements it`() {
        // Measured surfaces: Claude Code 2.1.289 has /btw itself, OpenCode answers
        // it over its v2 generate route, and codex-cli 0.173.0 has no /btw at all -
        // for Codex the app must refuse by name, not send the word to the model.
        assertEquals(
            SlashAction.FORWARD,
            SlashCommands.resolve(AgentHarness.CLAUDE, "btw")?.action,
        )
        assertEquals(
            SlashAction.REMOTE,
            SlashCommands.resolve(AgentHarness.OPENCODE, "btw")?.action,
        )
        assertEquals(
            SlashAction.UNSUPPORTED,
            SlashCommands.resolve(AgentHarness.CODEX, "btw")?.action,
        )
        // It takes a question, so the composer leaves a space after it.
        assertEquals(true, SlashCommands.resolve(AgentHarness.OPENCODE, "btw")?.takesArgs)
    }

    // ---- what the composer offers ----------------------------------------

    @Test
    fun `the registry keeps unsupported commands so the refusal can name them`() {
        val codex = SlashCommands.forHarness(AgentHarness.CODEX)
        assertEquals(
            SlashAction.UNSUPPORTED,
            codex.first { it.name == "mcp" }.action,
        )
        assertEquals(
            SlashAction.UNSUPPORTED,
            codex.first { it.name == "permissions" }.action,
        )
        // A command this CLI does not have at all is absent, not unsupported.
        assertTrue(codex.none { it.name == "share" })
    }

    @Test
    fun `autocomplete hides commands this harness cannot run`() {
        val claude = SlashCommands.autocomplete(AgentHarness.CLAUDE, "/")
        assertTrue(claude.any { it.name == "permissions" })
        assertTrue(claude.any { it.name == "clear" })
        assertTrue(claude.none { it.name == "mcp" })

        val openCode = SlashCommands.autocomplete(AgentHarness.OPENCODE, "/")
        assertTrue(openCode.any { it.name == "share" })
        assertTrue(openCode.any { it.name == "clear" })
        assertTrue(openCode.none { it.name == "init" })
    }

    @Test
    fun `autocomplete drops the commands this server has no route for`() {
        // Measured, not version-guessed: the v2 line moves routes between builds.
        // A command that answered 404 on both spellings must stop being offered,
        // while typing it still resolves so the transcript can explain it.
        val withShare = SlashCommands.autocomplete(AgentHarness.OPENCODE, "/sh")
        assertEquals(listOf("share"), withShare.map { it.name })

        val without = SlashCommands.autocomplete(AgentHarness.OPENCODE, "/sh", setOf("share"))
        assertTrue(without.isEmpty())
        assertEquals(
            SlashAction.REMOTE,
            SlashCommands.resolve(AgentHarness.OPENCODE, "share")?.action,
            "hiding it from the popup must not un-know the command",
        )

        // An alias is the same command: hiding "compact" has to hide "/summarize" too,
        // or the popup advertises the refused route under its other name.
        // ...but the prefix also matches /subagents, which stays offered.
        assertEquals(
            listOf("subagents"),
            SlashCommands.autocomplete(AgentHarness.OPENCODE, "/su", setOf("compact"))
                .map { it.name },
        )
        assertTrue(
            SlashCommands.autocomplete(AgentHarness.OPENCODE, "/", setOf("share", "unshare"))
                .none { it.name == "share" || it.name == "unshare" },
        )
    }

    @Test
    fun `autocomplete matches the prefix and stops once an argument starts`() {
        assertEquals(
            listOf("compact"),
            SlashCommands.autocomplete(AgentHarness.CODEX, "/comp").map { it.name },
        )
        assertTrue(SlashCommands.autocomplete(AgentHarness.CODEX, "/xyz").isEmpty())
        assertTrue(SlashCommands.autocomplete(AgentHarness.CODEX, "hello").isEmpty())
        assertTrue(SlashCommands.autocomplete(AgentHarness.CODEX, "/model gpt").isEmpty())
    }

    @Test
    fun `autocomplete is bounded so a bare slash cannot flood the popup`() {
        assertTrue(SlashCommands.autocomplete(AgentHarness.CODEX, "/").size <= 16)
        // The bound must still sit above the harness's own supported set: the list
        // is alphabetical, so a cap in the middle of it would hide the tail of the
        // answer to "what can this session do".
        assertEquals(
            SlashCommands.forHarness(AgentHarness.OPENCODE)
                .filter { it.action != SlashAction.UNSUPPORTED }
                .size,
            SlashCommands.autocomplete(AgentHarness.OPENCODE, "/").size,
        )
    }

    @Test
    fun `background work is an OpenCode capability, not a general one`() {
        // Measured on opencode v2.4.2: the job list and the background route both
        // exist and answer 200/204. codex-cli 0.173.0 has neither command, so it
        // must not be offered one at all.
        assertNull(SlashCommands.resolve(AgentHarness.CODEX, "jobs"))
        assertNull(SlashCommands.resolve(AgentHarness.CODEX, "background"))
        assertEquals(
            SlashAction.REMOTE,
            SlashCommands.resolve(AgentHarness.OPENCODE, "jobs")?.action,
        )
        assertEquals(
            SlashAction.REMOTE,
            SlashCommands.resolve(AgentHarness.OPENCODE, "background")?.action,
        )
        // Claude Code does know /background, but its own command frees a terminal
        // this app never had: honest answer is "not available here", not a guess.
        assertEquals(
            SlashAction.UNSUPPORTED,
            SlashCommands.resolve(AgentHarness.CLAUDE, "background")?.action,
        )
        assertEquals("background", SlashCommands.resolve(AgentHarness.CLAUDE, "bg")?.name)
        // Not advertised in the popup, but typing it still explains itself.
        assertTrue(SlashCommands.autocomplete(AgentHarness.CLAUDE, "/ba").isEmpty())
    }

    @Test
    fun `subagents lists child sessions on every harness that can answer`() {
        // OpenCode reads its job list, Codex lists descendant threads, and
        // Claude enumerates the transcripts on the host. Antigravity's
        // stream has no child-session list, so it is refused, not promised.
        for (harness in AgentHarness.entries) {
            val expected = if (harness == AgentHarness.ANTIGRAVITY) {
                SlashAction.UNSUPPORTED
            } else {
                SlashAction.REMOTE
            }
            assertEquals(
                expected,
                SlashCommands.resolve(harness, "subagents")?.action,
                harness.id,
            )
        }
        assertEquals("subagents", SlashCommands.resolve(AgentHarness.OPENCODE, "children")?.name)
        assertEquals("subagents", SlashCommands.resolve(AgentHarness.CODEX, "children")?.name)
        // Offered in the popup: the whole point is to ask on demand rather
        // than wait for the background card to refresh itself.
        assertTrue(
            SlashCommands.autocomplete(AgentHarness.OPENCODE, "/sub")
                .any { it.name == "subagents" }
        )
    }

    @Test
    fun `commands that take an argument are marked so the composer keeps the caret usable`() {
        assertTrue(SlashCommands.forHarness(AgentHarness.CODEX).first { it.name == "model" }.takesArgs)
        assertTrue(SlashCommands.forHarness(AgentHarness.CLAUDE).first { it.name == "permissions" }.takesArgs)
        assertFalse(SlashCommands.forHarness(AgentHarness.CODEX).first { it.name == "compact" }.takesArgs)
    }

    // ---- machine values --------------------------------------------------

    @Test
    fun `machine values are bounded and free of whitespace and control characters`() {
        assertTrue(SlashCommands.isSafeMachineValue("gpt-5.1-codex"))
        assertTrue(SlashCommands.isSafeMachineValue("accept-edits"))
        assertTrue(SlashCommands.isSafeMachineValue("origin/main"))
        assertTrue(SlashCommands.isSafeMachineValue("anthropic/claude-sonnet-4.5"))
        assertFalse(SlashCommands.isSafeMachineValue(""))
        assertFalse(SlashCommands.isSafeMachineValue("   "))
        assertFalse(SlashCommands.isSafeMachineValue("a b"))
        assertFalse(SlashCommands.isSafeMachineValue("model\n"))
        assertFalse(SlashCommands.isSafeMachineValue("a".repeat(257)))
    }
}
