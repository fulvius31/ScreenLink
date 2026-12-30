package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CodexTurnTrackerTest {

    @Test
    fun `a start response activates a normal turn`() {
        val tracker = CodexTurnTracker()
        tracker.onStartResponse("turn-1")
        assertEquals(CodexTurnTracker.Snapshot(true, "turn-1"), tracker.snapshot())
    }

    @Test
    fun `a turn that finished before its start response is not resurrected`() {
        val tracker = CodexTurnTracker()
        tracker.onStarted("turn-1")
        tracker.onFinished("turn-1")
        tracker.onStartResponse("turn-1")
        assertFalse(tracker.snapshot().active)
        assertEquals(null, tracker.snapshot().turnId)
    }

    @Test
    fun `an out-of-order started notification is ignored after completion`() {
        val tracker = CodexTurnTracker()
        tracker.onFinished("turn-1")
        tracker.onStarted("turn-1")
        assertFalse(tracker.snapshot().active)
    }

    @Test
    fun `a steer response for a completed turn ends the active turn`() {
        val tracker = CodexTurnTracker()
        tracker.onStartResponse("turn-1")
        tracker.onFinished("turn-1")
        tracker.onStarted("turn-2")
        tracker.onSteerResponse("turn-1")
        assertFalse(tracker.snapshot().active)
    }

    @Test
    fun `a steer response for the active turn keeps it active`() {
        val tracker = CodexTurnTracker()
        tracker.onStartResponse("turn-1")
        tracker.onSteerResponse("turn-1")
        assertTrue(tracker.snapshot().active)
        assertEquals("turn-1", tracker.snapshot().turnId)
    }

    @Test
    fun `completion memory is bounded`() {
        val tracker = CodexTurnTracker(completedMemory = 2)
        tracker.onFinished("turn-1")
        tracker.onFinished("turn-2")
        tracker.onFinished("turn-3")
        // turn-1 fell out of the bounded set, so a late start response for it
        // behaves like a new turn rather than being silently ignored forever.
        tracker.onStartResponse("turn-1")
        assertTrue(tracker.snapshot().active)
    }
}
