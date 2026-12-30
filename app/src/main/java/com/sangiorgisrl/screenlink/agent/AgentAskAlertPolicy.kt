package com.sangiorgisrl.screenlink.agent

/**
 * What a request for an answer is worth to the user: a notification naming the agent
 * that stopped, and what it is waiting for, so a question does not sit unanswered for
 * an hour because the phone was face-down.
 *
 * This is the counterpart of the bottom bar's "awaiting approval" mark: that one works
 * while the app is open, this one works while it is not.
 *
 * Like [AgentTurnAlertPolicy], the decision is made from the **event stream** rather
 * than from the store's timeline - the store keeps a timeline only for chats that have
 * been opened, so a timeline-based rule would stay silent exactly when it is needed -
 * and it lives away from Android because the edges are cheap to get wrong and cheap to
 * pin down in a JVM test.
 */
data class AgentAskAlert(
    /**
     * What the agent is waiting for, on one readable line; null when the request
     * carries no text worth showing, in which case the notification says the kind.
     */
    val headline: String?,
    /** Which kind of request this is: it decides the wording when [headline] is null. */
    val kind: AgentApprovalKind,
    /** Requests still waiting besides this one, so the line can say "2 more waiting". */
    val waiting: Int,
)

object AgentAskAlertPolicy {

    /** Long enough to say what is being asked, short enough for one heads-up line. */
    const val HEADLINE_CHARS = 140

    /**
     * The alert for the request that just arrived, or null to stay silent.
     *
     * [viewed] is whether that session's chat is on screen right now: the question is
     * then already in front of the user, and a second copy on the lock screen answers
     * nothing. [alreadyAlerted] holds the request ids this session has been notified
     * for, so a harness that re-sends the same request (Codex and OpenCode both do,
     * across a reconnect) does not notify twice for one question.
     */
    fun alertFor(
        approval: AgentApproval,
        viewed: Boolean,
        alreadyAlerted: Set<String>,
        waiting: Int,
    ): AgentAskAlert? {
        if (viewed) return null
        if (approval.id in alreadyAlerted) return null
        return AgentAskAlert(
            headline = headlineOf(approval),
            kind = approval.kind,
            waiting = waiting.coerceAtLeast(0),
        )
    }

    /**
     * What the agent is waiting for, as one line.
     *
     * The three request kinds carry their question in different places, and the field a
     * user acts on is not the title: a permission request means the COMMAND it wants to
     * run, a question request means the question text, a form means the form's own
     * message. Answering with the title alone would show "Approval requested" for a
     * request whose whole point is `rm -rf`.
     *
     * Unlike a finished turn's quote - where the TAIL carries the result - the START of
     * the text is kept: the first words of a question are the ones that say what is
     * being asked.
     */
    fun headlineOf(approval: AgentApproval): String? {
        val raw = when (approval.kind) {
            AgentApprovalKind.PERMISSION ->
                approval.command ?: approval.input ?: approval.toolName ?: approval.title
            AgentApprovalKind.USER_INPUT ->
                approval.questions.firstOrNull()?.question ?: approval.title
            AgentApprovalKind.FORM ->
                approval.form?.message ?: approval.form?.title ?: approval.title
        }
        return oneLine(raw)
    }

    /**
     * The first non-blank line, with the inner runs of whitespace and any terminal
     * control sequences removed, cut to one heads-up line. A multi-line command or
     * question still says what it is about.
     */
    private fun oneLine(value: String?): String? {
        val cleaned = value
            ?.let { AgentSanitizer.clean(it, AgentSanitizer.MAX_TEXT_CHARS) }
            ?.lineSequence()
            ?.map { line -> line.trim() }
            ?.firstOrNull { it.isNotEmpty() }
            ?.replace(Regex("""\s+"""), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        return if (cleaned.length <= HEADLINE_CHARS) {
            cleaned
        } else {
            // The beginning is the sense of a question: keep the front, mark the cut.
            cleaned.take(HEADLINE_CHARS - 1).trimEnd() + "…"
        }
    }
}
