package com.sangiorgisrl.screenlink.session

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The guard in front of a terminal connect. `TerminalSessionService` itself needs an
 * Android framework to run, so the decision it makes is pinned here: the three states
 * of the runner map lead to exactly one no-op, and getting that wrong is either a
 * duplicate reconnect of a live tab or a tab that sits at "Opening…" forever.
 */
class TerminalRunnerGuardTest {

    @Test
    fun `a tab with no runner connects`() {
        assertTrue(startsNewRunner(hasRunnerForTab = false, runnerIsClosing = false))
    }

    @Test
    fun `a tab with a live runner is left alone`() {
        // Coming back to the terminal screen, or a duplicate intent after
        // backgrounding, must not reconnect a working session.
        assertFalse(startsNewRunner(hasRunnerForTab = true, runnerIsClosing = false))
    }

    @Test
    fun `a tab whose runner is closing gets a new one`() {
        // The old runner is still in the map while its SSH disconnect runs on the IO
        // scope. Treating that as "already running" swallows the Retry and strands
        // the tab at "Opening…" with no connect ever issued.
        assertTrue(startsNewRunner(hasRunnerForTab = true, runnerIsClosing = true))
    }
}
