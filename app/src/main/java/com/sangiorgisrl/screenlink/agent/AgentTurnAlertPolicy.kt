package com.sangiorgisrl.screenlink.agent

/**
 * What a finished turn is worth to the user: a notification naming the agent, with
 * the end of its answer, so they can decide whether to come and read now.
 *
 * The rules live here, away from Android, because they have edges that are cheap to
 * get wrong and cheap to pin down in a test.
 *
 * They are deliberately decided from the **event stream**, not from the store's
 * timeline: the store only keeps a timeline in memory for sessions whose chat screen
 * has been opened, and an event arriving for any other session goes to the log only.
 * A notification built on that timeline would therefore stay silent in exactly the
 * case it exists for - a turn that finished while nobody was looking at it.
 */
data class AgentTurnAlert(
    /** True when the turn ended in failure rather than normally. */
    val failed: Boolean,
    /** The tail of the answer, or null when the turn left nothing to read. */
    val snippet: String?,
)

object AgentTurnAlertPolicy {
    /** Long enough to read in a heads-up line, short enough to fit on one. */
    const val SNIPPET_CHARS = 140

    /**
     * The alert for the turn that just ended, or null to stay silent.
     *
     * [viewed] is whether that session's chat screen is on screen right now, and
     * [lastTurnKey] identifies the turn this session was last alerted for, so a
     * harness that ends one turn twice does not notify twice.
     */
    fun alertFor(
        turn: AgentEvent.TurnFinished,
        answer: String?,
        viewed: Boolean,
        lastTurnKey: String?,
    ): AgentTurnAlert? {
        // Reading it already: nothing to announce.
        if (viewed) return null
        // One turn can be announced by two events (OpenCode reports
        // `session.execution.succeeded` and the legacy `session.idle`, Codex can
        // repeat too). Announce the first, ignore the rest.
        if (turn.eventId == lastTurnKey) return null
        return AgentTurnAlert(
            failed = AgentStatusPolicy.isFailureStatus(turn.status),
            snippet = snippetOf(answer),
        )
    }

    /**
     * The last line of the answer, trimmed to one readable line. The tail and not the
     * head: the final sentence is the one that says "done, and this is what came out".
     */
    fun snippetOf(answer: String?): String? {
        // Markdown markers that read as clutter at the ends of a one-line quote.
        val edgeNoise = charArrayOf(' ', '#', '*', '>', '|', '`', '_', '~')
        val line = answer?.trim()
            ?.lineSequence()
            ?.map { row -> row.trim() }
            ?.lastOrNull { it.isNotEmpty() }
            ?.trim(*edgeNoise)
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        return if (line.length <= SNIPPET_CHARS) {
            line
        } else {
            // Keep the end: it carries the result.
            "…" + line.takeLast(SNIPPET_CHARS)
        }
    }
}
