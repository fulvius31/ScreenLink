package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * When a finished turn deserves to buzz the phone, and what it is allowed to say.
 *
 * The two failures this pins down are the quiet ones: no notification at all for a
 * turn the user was not watching, or one notification per protocol event because a
 * harness ends its turn twice.
 */
class AgentTurnAlertPolicyTest {

    private fun turn(status: String, id: String = "turn-1") =
        AgentEvent.TurnFinished(eventId = id, at = 10, status = status)

    @Test
    fun `a turn the user is already reading stays silent`() {
        assertNull(
            AgentTurnAlertPolicy.alertFor(
                turn = turn("idle"),
                answer = "done",
                viewed = true,
                lastTurnKey = null,
            )
        )
    }

    @Test
    fun `a turn finished elsewhere alerts once, not once per event`() {
        // OpenCode reports session.execution.succeeded and the legacy session.idle
        // for one turn; Codex can repeat as well.
        val first = AgentTurnAlertPolicy.alertFor(
            turn = turn("session.execution.succeeded", id = "turn-1"),
            answer = "all set",
            viewed = false,
            lastTurnKey = null,
        )
        assertNotNull(first)
        assertEquals(false, first!!.failed)
        assertEquals("all set", first.snippet)
        assertNull(
            AgentTurnAlertPolicy.alertFor(
                turn = turn("session.idle", id = "turn-1"),
                answer = "all set",
                viewed = false,
                lastTurnKey = "turn-1",
            )
        )
        // The next turn is a new alert.
        val second = AgentTurnAlertPolicy.alertFor(
            turn = turn("session.execution.succeeded", id = "turn-2"),
            answer = "next",
            viewed = false,
            lastTurnKey = "turn-1",
        )
        assertNotNull(second)
        assertEquals("next", second!!.snippet)
    }

    @Test
    fun `a turn that ended badly is titled as a failure`() {
        for (status in listOf("failed", "error", "session.execution.failed")) {
            val alert = AgentTurnAlertPolicy.alertFor(turn(status), "boom", false, null)
            assertNotNull(alert, status)
            assertEquals(true, alert!!.failed, status)
        }
        for (status in listOf("idle", "ready", "session.execution.succeeded")) {
            assertEquals(false, AgentTurnAlertPolicy.alertFor(turn(status), "ok", false, null)!!.failed, status)
        }
    }

    @Test
    fun `the snippet is the last line of the answer, not the first`() {
        val answer = """
            Long explanation that goes on and on about what the agent did,
            listing step after step of the work it performed.

            Build passed, APK installed on the tablet.
        """.trimIndent()
        assertEquals(
            "Build passed, APK installed on the tablet.",
            AgentTurnAlertPolicy.snippetOf(answer)
        )
    }

    @Test
    fun `a long answer is cut from its tail and marked as cut`() {
        val answer = "x".repeat(400) + " -> gate green"
        val snippet = AgentTurnAlertPolicy.snippetOf(answer)!!
        assertTrue(snippet.startsWith("…"), snippet)
        assertTrue(snippet.endsWith("gate green"), snippet)
        assertEquals(AgentTurnAlertPolicy.SNIPPET_CHARS + 1, snippet.length)
    }

    @Test
    fun `markdown noise does not reach the notification`() {
        assertEquals("done", AgentTurnAlertPolicy.snippetOf("first\n\n## done ##"))
        assertEquals("done", AgentTurnAlertPolicy.snippetOf("text\n\ndone`"))
        // Nothing to read: no body, the title says it alone.
        assertNull(AgentTurnAlertPolicy.snippetOf(null))
        assertNull(AgentTurnAlertPolicy.snippetOf("   "))
        assertNull(AgentTurnAlertPolicy.snippetOf("\n\n### "))
    }

    @Test
    fun `the viewed marker is only cleared by the session that owns it`() {
        // Chat A -> chat B: B claims the marker on resume, then A is paused. Clearing
        // unguarded would drop B's marker and buzz the user about a session they are
        // looking at.
        assertEquals(
            "b",
            AgentSessionStore.nextViewedAfterClear(current = "b", leaving = "a")
        )
        assertNull(AgentSessionStore.nextViewedAfterClear(current = "a", leaving = "a"))
        assertNull(AgentSessionStore.nextViewedAfterClear(current = null, leaving = "a"))
    }

    @Test
    fun `a turn with no answer still alerts`() {
        val alert = AgentTurnAlertPolicy.alertFor(turn("failed"), null, false, null)
        assertNotNull(alert)
        assertEquals(true, alert!!.failed)
        assertNull(alert.snippet)
    }
}
