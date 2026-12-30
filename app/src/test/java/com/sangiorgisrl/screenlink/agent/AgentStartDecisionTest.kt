package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The Reconnect table. A start request is an intent the service cannot answer,
 * so every branch that ends in "return without doing anything" is a button that
 * does nothing when pressed - which is exactly the failure these cases pin down.
 */
class AgentStartDecisionTest {

    @Test
    fun `a session with no runner gets one`() {
        assertEquals(
            AgentStartAction.START,
            AgentStartDecision.decide(
                runnerPresent = false,
                rowIsLive = false,
                runnerStopping = false,
                runnerFinished = false,
                transportIsOpen = false,
            ),
        )
    }

    @Test
    fun `a duplicate start on a live session is ignored`() {
        assertEquals(
            AgentStartAction.KEEP,
            AgentStartDecision.decide(
                runnerPresent = true,
                rowIsLive = true,
                runnerStopping = false,
                runnerFinished = false,
                transportIsOpen = true,
            ),
        )
    }

    @Test
    fun `a row that lies about a live transport gets its status back, not a new runner`() {
        // The reported dead end: a refused request left the row in ERROR while the
        // session's transport stayed open. Replacing the runner would break a
        // working session; leaving the row alone leaves the user stuck, because the
        // screen refuses prompts on a non-live row and the service refuses to
        // replace the runner.
        assertEquals(
            AgentStartAction.RESTATE_ROW,
            AgentStartDecision.decide(
                runnerPresent = true,
                rowIsLive = false,
                runnerStopping = false,
                runnerFinished = false,
                transportIsOpen = true,
            ),
        )
    }

    @Test
    fun `a start attempt that is still dialing owns the row`() {
        assertEquals(
            AgentStartAction.KEEP,
            AgentStartDecision.decide(
                runnerPresent = true,
                rowIsLive = false,
                runnerStopping = false,
                runnerFinished = false,
                transportIsOpen = false,
            ),
        )
    }

    @Test
    fun `a finished or stopping runner is replaced`() {
        assertEquals(
            AgentStartAction.REPLACE_RUNNER,
            AgentStartDecision.decide(
                runnerPresent = true,
                rowIsLive = false,
                runnerStopping = false,
                runnerFinished = true,
                transportIsOpen = false,
            ),
        )
        // Reconnect pressed while the old cleanup is still running: its own
        // teardown detaches its handle, so the replacement is what the user asked
        // for and the old runner becomes inert.
        assertEquals(
            AgentStartAction.REPLACE_RUNNER,
            AgentStartDecision.decide(
                runnerPresent = true,
                rowIsLive = false,
                runnerStopping = true,
                runnerFinished = false,
                transportIsOpen = true,
            ),
        )
    }
}
