package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * When an agent's request for an answer is worth a notification, and what it says.
 *
 * The failure modes here are quiet ones: a re-sent request that buzzes three times for
 * one question, a permission notice that says "Approval requested" instead of the
 * command the user is being asked to allow, or a heads-up for a question that is
 * already on the screen in front of them. None of them is visible in the app.
 */
class AgentAskAlertPolicyTest {

    private fun approval(
        id: String = "req-1",
        title: String = "Approval requested",
        kind: AgentApprovalKind = AgentApprovalKind.PERMISSION,
        command: String? = null,
        input: String? = null,
        toolName: String? = null,
        questions: List<AgentQuestion> = emptyList(),
        form: AgentForm? = null,
    ) = AgentApproval(
        id = id,
        title = title,
        kind = kind,
        command = command,
        input = input,
        toolName = toolName,
        questions = questions,
        form = form,
    )

    @Test
    fun `a question already on the screen is not announced again`() {
        assertNull(
            AgentAskAlertPolicy.alertFor(
                approval = approval(),
                viewed = true,
                alreadyAlerted = emptySet(),
                waiting = 0,
            ),
        )
    }

    @Test
    fun `one request is one notification, however often the harness repeats it`() {
        // Codex and OpenCode both re-announce an unanswered request across a reconnect.
        assertNull(
            AgentAskAlertPolicy.alertFor(
                approval = approval(id = "req-1"),
                viewed = false,
                alreadyAlerted = setOf("req-1"),
                waiting = 0,
            ),
        )
        // A DIFFERENT request is a different question, and still needs saying.
        val alert = AgentAskAlertPolicy.alertFor(
            approval = approval(id = "req-2"),
            viewed = false,
            alreadyAlerted = setOf("req-1"),
            waiting = 1,
        )
        assertEquals(1, alert?.waiting, "the line has to admit another question is open too")
    }

    /**
     * A permission request's meaning is the command, not the caption: "Approval
     * requested" tells the user nothing about what they are being asked to allow, and
     * the difference matters most for the requests worth interrupting for.
     */
    @Test
    fun `a permission request is announced by what it wants to run`() {
        assertEquals(
            "rm -rf build/",
            AgentAskAlertPolicy.headlineOf(
                approval(title = "Approval requested", command = "rm -rf build/"),
            ),
        )
        // No command: the tool's input, then the tool name, then the caption.
        assertEquals(
            "{\"path\":\"/etc\"}",
            AgentAskAlertPolicy.headlineOf(approval(input = "{\"path\":\"/etc\"}")),
        )
        assertEquals("mcp__db__query", AgentAskAlertPolicy.headlineOf(approval(toolName = "mcp__db__query")))
        assertEquals("Approval requested", AgentAskAlertPolicy.headlineOf(approval()))
    }

    @Test
    fun `a question request is announced by the question`() {
        val approval = approval(
            kind = AgentApprovalKind.USER_INPUT,
            title = "request_user_input",
            questions = listOf(
                AgentQuestion(id = "q1", header = "Deploy", question = "Deploy to production now?"),
                AgentQuestion(id = "q2", question = "Which region?"),
            ),
        )
        assertEquals("Deploy to production now?", AgentAskAlertPolicy.headlineOf(approval))
        // A question request with no questions is still a request: the caption is better
        // than silence.
        assertEquals(
            "request_user_input",
            AgentAskAlertPolicy.headlineOf(
                approval(kind = AgentApprovalKind.USER_INPUT, title = "request_user_input"),
            ),
        )
    }

    @Test
    fun `a form request is announced by the form's own message`() {
        assertEquals(
            "Sign in to the registry",
            AgentAskAlertPolicy.headlineOf(
                approval(
                    kind = AgentApprovalKind.FORM,
                    title = "form",
                    form = AgentForm(id = "f", title = "Registry login", message = "Sign in to the registry"),
                ),
            ),
        )
        assertEquals(
            "Registry login",
            AgentAskAlertPolicy.headlineOf(
                approval(
                    kind = AgentApprovalKind.FORM,
                    title = "form",
                    form = AgentForm(id = "f", title = "Registry login"),
                ),
            ),
        )
    }

    @Test
    fun `a long or multi-line request still fits one readable line`() {
        val multi = "npm run build\n  --if-present --silent"
        assertEquals("npm run build", AgentAskAlertPolicy.headlineOf(approval(command = multi)))

        val long = "a".repeat(400)
        val line = AgentAskAlertPolicy.headlineOf(approval(command = long))!!
        assertTrue(
            line.length <= AgentAskAlertPolicy.HEADLINE_CHARS,
            "a heads-up line that is cut by the system reads worse than one cut here",
        )
        // The START is kept: the first words of a question are the ones that say what is
        // being asked (unlike a finished answer, whose tail carries the result).
        assertTrue(line.startsWith("aaaa"), "the front of the request is the sense of it")
        assertTrue(line.endsWith("…"))
    }

    /**
     * Harness text is remote text. The sanitizer is the app's boundary against ANSI and
     * control sequences, and the notification is a place that text is displayed, so it
     * has to pass through the same boundary rather than straight onto the lock screen.
     */
    @Test
    fun `terminal control sequences never reach the notification`() {
        val sneaky = "ls \u001B[31m; \u001B]0;pwned\u0007 ."
        val line = AgentAskAlertPolicy.headlineOf(approval(command = sneaky))!!
        assertTrue(!line.contains("\u001B"), "escape sequences must be stripped: $line")
        assertTrue(!line.contains("\u0007"), "the OSC terminator must be stripped: $line")
        assertTrue(line.contains("ls"), "the command itself must survive the cleaning: $line")
    }

    @Test
    fun `a request with no text at all has no headline, and the kind is reported instead`() {
        assertNull(AgentAskAlertPolicy.headlineOf(approval(title = "   ")))
        val alert = AgentAskAlertPolicy.alertFor(
            approval = approval(title = ""),
            viewed = false,
            alreadyAlerted = emptySet(),
            waiting = -3,
        )
        assertNull(alert?.headline)
        assertEquals(AgentApprovalKind.PERMISSION, alert?.kind)
        assertEquals(0, alert?.waiting, "a negative count would read as a nonsense plural")
    }
}
