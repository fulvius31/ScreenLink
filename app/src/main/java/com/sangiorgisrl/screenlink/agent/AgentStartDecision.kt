package com.sangiorgisrl.screenlink.agent

/**
 * What to do with a start request for a session that already has a runner.
 *
 * This table is the difference between a working retry and a dead session. The
 * service cannot answer a start request with a message - it is a fire-and-forget
 * intent - so a wrong branch here is a button that visibly does nothing.
 */
enum class AgentStartAction {
    /** No runner exists: start one. */
    START,

    /** A runner is up and the row says so: this start is a duplicate. */
    KEEP,

    /**
     * The row says the session is over while the runner's transport is still
     * open. Replacing that transport would break a working session, so the row is
     * what gets corrected - otherwise the user has a Reconnect button that the
     * service silently ignores, and prompts are refused because the row is not
     * live.
     */
    RESTATE_ROW,

    /** The row is dead and the old runner is finished or finishing: take over. */
    REPLACE_RUNNER,
}

/** One start request, one decision, with no Android in the way. */
object AgentStartDecision {
    fun decide(
        runnerPresent: Boolean,
        rowIsLive: Boolean,
        runnerStopping: Boolean,
        runnerFinished: Boolean,
        transportIsOpen: Boolean,
    ): AgentStartAction = when {
        !runnerPresent -> AgentStartAction.START
        // A live row plus a live runner is the ordinary double tap; the runner is
        // already doing the work and a second one would split the harness output.
        rowIsLive -> AgentStartAction.KEEP
        // Not finished and not stopping: an attempt is still dialing, so the row
        // belongs to it. It is CONNECTING while that happens, which the screen
        // already explains.
        !runnerStopping && !runnerFinished ->
            if (transportIsOpen) AgentStartAction.RESTATE_ROW else AgentStartAction.KEEP
        else -> AgentStartAction.REPLACE_RUNNER
    }
}
