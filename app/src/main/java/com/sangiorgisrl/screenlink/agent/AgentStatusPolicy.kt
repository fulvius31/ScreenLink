package com.sangiorgisrl.screenlink.agent

/**
 * Pure lifecycle policy shared by the store and JVM tests.
 *
 * Streaming output must never overwrite a pending approval: the remote is still
 * blocked even while it emits progress around the approval request. Approval
 * events are the only way out of WAITING_APPROVAL.
 */
internal object AgentStatusPolicy {

    fun next(
        existing: AgentSessionStatus,
        event: AgentEvent,
        timeline: AgentTimeline,
    ): AgentSessionStatus = when (event) {
        is AgentEvent.SessionStarted ->
            when (existing) {
                AgentSessionStatus.RUNNING,
                AgentSessionStatus.WAITING_APPROVAL,
                AgentSessionStatus.ERROR -> existing
                else -> AgentSessionStatus.CONNECTED
            }
        // A settled reconnect snapshot is the answer to a turn that already
        // finished, so the row must not keep saying "Running" just because the
        // text arrived through the history read. A snapshot the server is still
        // writing follows the normal content rule.
        is AgentEvent.AssistantMessage ->
            if (event.history && !event.streaming) {
                AgentSessionStatus.IDLE
            } else {
                contentStatus(existing, timeline)
            }
        is AgentEvent.UserMessage,
        is AgentEvent.AssistantDelta,
        is AgentEvent.ReasoningDelta,
        is AgentEvent.ReasoningMessage,
        is AgentEvent.ToolStarted,
        is AgentEvent.ToolInputDelta,
        is AgentEvent.ToolOutput,
        is AgentEvent.ToolFinished,
        is AgentEvent.Diff -> contentStatus(existing, timeline)
        is AgentEvent.ApprovalRequest ->
            if (existing == AgentSessionStatus.ERROR &&
                !hasNewTurnSinceLastError(timeline)
            ) {
                AgentSessionStatus.ERROR
            } else {
                AgentSessionStatus.WAITING_APPROVAL
            }
        is AgentEvent.ApprovalResolved ->
            when {
                existing == AgentSessionStatus.ERROR &&
                    !hasNewTurnSinceLastError(timeline) -> AgentSessionStatus.ERROR
                timeline.pendingApprovals.isEmpty() -> AgentSessionStatus.RUNNING
                else -> AgentSessionStatus.WAITING_APPROVAL
            }
        is AgentEvent.TurnFinished -> {
            val failed = isFailureStatus(event.status)
            when {
                failed -> AgentSessionStatus.ERROR
                // OpenCode reports a failed execution and then a legacy idle
                // event for the same turn. Do not let that idle erase the error
                // unless the user has started a new turn since the failure.
                existing == AgentSessionStatus.ERROR &&
                    !hasNewTurnSinceLastError(timeline) -> AgentSessionStatus.ERROR
                else -> AgentSessionStatus.IDLE
            }
        }
        is AgentEvent.Error ->
            if (event.terminal || existing == AgentSessionStatus.ERROR) {
                AgentSessionStatus.ERROR
            } else {
                activeOrWaiting(existing, timeline)
            }
        is AgentEvent.Status,
        // A `/models` catalogue is an answer, not activity: it must not move the
        // session out of ERROR or make it look busy while the picker is open.
        is AgentEvent.ModelChoices,
        // A `/btw` side answer: the harness answers it from context and
        // starts no turn, so the row must not start looking busy.
        is AgentEvent.Aside,
        // Neither is a background-job snapshot: reading what is running says
        // nothing about whether this session is busy, so it leaves status alone.
        is AgentEvent.BackgroundJobs -> existing
    }

    private fun contentStatus(
        existing: AgentSessionStatus,
        timeline: AgentTimeline,
    ): AgentSessionStatus =
        if (existing == AgentSessionStatus.ERROR &&
            !hasNewTurnSinceLastError(timeline)
        ) {
            // A late delta/result from the failed turn must not erase the error.
            // A real new turn begins with a UserMessage, which flips this check.
            AgentSessionStatus.ERROR
        } else {
            activeOrWaiting(existing, timeline)
        }

    private fun activeOrWaiting(
        existing: AgentSessionStatus,
        timeline: AgentTimeline,
    ): AgentSessionStatus =
        if (existing == AgentSessionStatus.WAITING_APPROVAL ||
            timeline.pendingApprovals.isNotEmpty()
        ) {
            AgentSessionStatus.WAITING_APPROVAL
        } else {
            AgentSessionStatus.RUNNING
        }

    /**
     * A successful turn can recover an earlier error, but only when the user has
     * actually started a new turn. Without this check, the legacy idle event that
     * follows a failed OpenCode execution would silently turn ERROR back into IDLE.
     */
    /**
     * A turn status that ended badly rather than normally. The harnesses spell it
     * differently (`failed`, `error`, `session.execution.failed`), so the test is on
     * the words, and the notification title uses the same reading as the status
     * policy does.
     */
    fun isFailureStatus(status: String): Boolean =
        status.contains("fail", ignoreCase = true) ||
            status.contains("error", ignoreCase = true)

    private fun hasNewTurnSinceLastError(timeline: AgentTimeline): Boolean {
        val lastError = timeline.entries.indexOfLast { it is AgentTimelineEntry.Error }
        if (lastError < 0) return true
        val lastUserMessage = timeline.entries.indexOfLast { it is AgentTimelineEntry.UserMessage }
        return lastUserMessage > lastError
    }
}
