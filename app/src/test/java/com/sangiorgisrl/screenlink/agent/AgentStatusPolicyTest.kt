package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AgentStatusPolicyTest {

    private fun waitingTimeline(): AgentTimeline = AgentTimeline().apply(
        AgentEvent.ApprovalRequest(
            eventId = "approval",
            at = 1,
            approval = AgentApproval(id = "ap-1", title = "Run tests"),
        )
    )

    @Test
    fun `streaming and tool output do not hide a pending approval`() {
        val timeline = waitingTimeline()
        assertEquals(
            AgentSessionStatus.WAITING_APPROVAL,
            AgentStatusPolicy.next(
                AgentSessionStatus.RUNNING,
                AgentEvent.AssistantDelta(eventId = "a1", at = 2, text = "working"),
                timeline,
            ),
        )
        assertEquals(
            AgentSessionStatus.WAITING_APPROVAL,
            AgentStatusPolicy.next(
                AgentSessionStatus.WAITING_APPROVAL,
                AgentEvent.ToolOutput(eventId = "o1", at = 3, toolId = "t1", text = "ok"),
                timeline,
            ),
        )
    }

    @Test
    fun `resolving the last approval returns to running`() {
        val timeline = waitingTimeline().apply(
            AgentEvent.ApprovalResolved(
                eventId = "resolved",
                at = 2,
                approvalId = "ap-1",
                decision = ApprovalDecision.ALLOW_ONCE,
            )
        )
        assertEquals(
            AgentSessionStatus.RUNNING,
            AgentStatusPolicy.next(
                AgentSessionStatus.WAITING_APPROVAL,
                AgentEvent.ApprovalResolved(eventId = "resolved-2", at = 3, approvalId = "ap-1"),
                timeline,
            ),
        )
    }

    @Test
    fun `a failed turn remains an error and a successful turn becomes idle`() {
        assertEquals(
            AgentSessionStatus.ERROR,
            AgentStatusPolicy.next(
                AgentSessionStatus.RUNNING,
                AgentEvent.TurnFinished(eventId = "t1", at = 1, status = "failed"),
                AgentTimeline(),
            ),
        )
        assertEquals(
            AgentSessionStatus.IDLE,
            AgentStatusPolicy.next(
                AgentSessionStatus.RUNNING,
                AgentEvent.TurnFinished(eventId = "t2", at = 2, status = "completed"),
                AgentTimeline(),
            ),
        )
    }

    @Test
    fun `a late session identity does not hide a running turn`() {
        assertEquals(
            AgentSessionStatus.RUNNING,
            AgentStatusPolicy.next(
                AgentSessionStatus.RUNNING,
                AgentEvent.SessionStarted(
                    eventId = "started",
                    at = 1,
                    remoteSessionId = "remote-1",
                ),
                AgentTimeline(),
            ),
        )
        assertEquals(
            AgentSessionStatus.CONNECTED,
            AgentStatusPolicy.next(
                AgentSessionStatus.CONNECTING,
                AgentEvent.SessionStarted(
                    eventId = "started-2",
                    at = 2,
                    remoteSessionId = "remote-2",
                ),
                AgentTimeline(),
            ),
        )
    }

    @Test
    fun `a new turn can recover a prior error`() {
        val timeline = AgentTimeline().apply(
            AgentEvent.Error(eventId = "e1", at = 1, message = "failed"),
        ).apply(
            AgentEvent.TurnFinished(eventId = "t1", at = 2, status = "failed"),
        ).apply(
            AgentEvent.UserMessage(eventId = "u1", at = 3, text = "try again"),
        )
        assertEquals(
            AgentSessionStatus.IDLE,
            AgentStatusPolicy.next(
                AgentSessionStatus.ERROR,
                AgentEvent.TurnFinished(eventId = "t3", at = 4, status = "success"),
                timeline,
            ),
        )
    }

    @Test
    fun `a legacy idle after a failed turn does not erase the error`() {
        val timeline = AgentTimeline().apply(
            AgentEvent.Error(eventId = "e1", at = 1, message = "failed"),
        ).apply(
            AgentEvent.TurnFinished(eventId = "t1", at = 2, status = "failed"),
        )
        assertEquals(
            AgentSessionStatus.ERROR,
            AgentStatusPolicy.next(
                AgentSessionStatus.ERROR,
                AgentEvent.TurnFinished(eventId = "t2", at = 3, status = "idle"),
                timeline,
            ),
        )
    }

    @Test
    fun `a late session identity does not clear an error`() {
        assertEquals(
            AgentSessionStatus.ERROR,
            AgentStatusPolicy.next(
                AgentSessionStatus.ERROR,
                AgentEvent.SessionStarted(
                    eventId = "started-late",
                    at = 5,
                    remoteSessionId = "remote-late",
                ),
                AgentTimeline(),
            ),
        )
    }

    @Test
    fun `a turn status is read as a failure on the words the harnesses use`() {
        // The three harnesses spell a failed turn differently, and the notification
        // title must agree with what the status policy decides for the row.
        for (status in listOf("failed", "error", "session.execution.failed", "ERROR")) {
            assertEquals(true, AgentStatusPolicy.isFailureStatus(status), status)
        }
        for (status in listOf("idle", "ready", "session.execution.succeeded", "completed")) {
            assertEquals(false, AgentStatusPolicy.isFailureStatus(status), status)
        }
    }

    @Test
    fun `a side answer leaves the status alone`() {
        // The harness answers /btw from the session's context and starts no turn,
        // so the row must not start looking busy - and an errored row must not be
        // made to look healthy either.
        for (status in AgentSessionStatus.entries) {
            assertEquals(
                status,
                AgentStatusPolicy.next(
                    status,
                    AgentEvent.Aside(
                        eventId = "aside-1",
                        at = 1,
                        question = "is it done yet?",
                        text = "not yet",
                    ),
                    AgentTimeline(),
                ),
                status.name,
            )
        }
    }

    @Test
    fun `reading the background jobs leaves the status alone`() {
        // What is running on the server is not whether this session is busy: a
        // turn that has finished can still own background work, and an idle
        // session reading its job list must not start looking busy.
        for (status in AgentSessionStatus.entries) {
            assertEquals(
                status,
                AgentStatusPolicy.next(
                    status,
                    AgentEvent.BackgroundJobs(
                        eventId = "jobs-1",
                        at = 1,
                        jobs = listOf(
                            AgentBackgroundJob(id = "job-1", kind = "shell", status = "running"),
                        ),
                    ),
                    AgentTimeline(),
                ),
                status.name,
            )
        }
    }

    @Test
    fun `a non-terminal error does not clear an existing error`() {
        assertEquals(
            AgentSessionStatus.ERROR,
            AgentStatusPolicy.next(
                AgentSessionStatus.ERROR,
                AgentEvent.Error(
                    eventId = "e-late",
                    at = 6,
                    message = "late denial",
                    terminal = false,
                ),
                AgentTimeline(),
            ),
        )
    }

    @Test
    fun `a non-terminal error leaves a live session running`() {
        assertEquals(
            AgentSessionStatus.RUNNING,
            AgentStatusPolicy.next(
                AgentSessionStatus.RUNNING,
                AgentEvent.Error(
                    eventId = "e2",
                    at = 2,
                    message = "tool denied",
                    terminal = false,
                ),
                AgentTimeline(),
            ),
        )
        assertEquals(
            AgentSessionStatus.WAITING_APPROVAL,
            AgentStatusPolicy.next(
                AgentSessionStatus.WAITING_APPROVAL,
                AgentEvent.Error(
                    eventId = "e3",
                    at = 3,
                    message = "tool denied",
                    terminal = false,
                ),
                waitingTimeline(),
            ),
        )
    }

    @Test
    fun `an error event is terminal even with an approval pending`() {
        assertEquals(
            AgentSessionStatus.ERROR,
            AgentStatusPolicy.next(
                AgentSessionStatus.WAITING_APPROVAL,
                AgentEvent.Error(eventId = "e1", at = 1, message = "boom"),
                waitingTimeline(),
            ),
        )
    }

    @Test
    fun `late content after a failed turn does not clear the error`() {
        val timeline = AgentTimeline().apply(
            AgentEvent.Error(eventId = "e1", at = 1, message = "failed"),
        ).apply(
            AgentEvent.TurnFinished(eventId = "t1", at = 2, status = "failed"),
        )
        assertEquals(
            AgentSessionStatus.ERROR,
            AgentStatusPolicy.next(
                AgentSessionStatus.ERROR,
                AgentEvent.AssistantMessage(eventId = "a1", at = 3, text = "late"),
                timeline,
            ),
        )
        assertEquals(
            AgentSessionStatus.ERROR,
            AgentStatusPolicy.next(
                AgentSessionStatus.ERROR,
                AgentEvent.ApprovalResolved(eventId = "r1", at = 3, approvalId = "stale"),
                timeline,
            ),
        )
    }

    @Test
    fun `a settled reconnect snapshot returns the row to idle`() {
        val timeline = AgentTimeline().apply(
            AgentEvent.AssistantMessage(
                eventId = "msg_history",
                at = 3,
                text = "the answer",
                history = true,
            ),
        )
        assertEquals(
            AgentSessionStatus.IDLE,
            AgentStatusPolicy.next(
                AgentSessionStatus.CONNECTED,
                AgentEvent.AssistantMessage(
                    eventId = "msg_history",
                    at = 3,
                    text = "the answer",
                    history = true,
                ),
                timeline,
            ),
        )
        // A snapshot the server is still writing is a running turn.
        assertEquals(
            AgentSessionStatus.RUNNING,
            AgentStatusPolicy.next(
                AgentSessionStatus.CONNECTED,
                AgentEvent.AssistantMessage(
                    eventId = "msg_history",
                    at = 3,
                    text = "half",
                    streaming = true,
                    history = true,
                ),
                timeline,
            ),
        )
    }

    @Test
    fun `a user message starts a new turn after an error`() {
        val timeline = AgentTimeline().apply(
            AgentEvent.Error(eventId = "e1", at = 1, message = "failed"),
        ).apply(
            AgentEvent.TurnFinished(eventId = "t1", at = 2, status = "failed"),
        ).apply(
            AgentEvent.UserMessage(eventId = "u1", at = 3, text = "try again"),
        )
        assertEquals(
            AgentSessionStatus.RUNNING,
            AgentStatusPolicy.next(
                AgentSessionStatus.ERROR,
                AgentEvent.AssistantDelta(eventId = "a1", at = 4, text = "working"),
                timeline,
            ),
        )
    }
}
