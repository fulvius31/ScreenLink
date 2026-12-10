package com.sangiorgisrl.screenlink.agent

/**
 * Tokens-per-second for an agent turn.
 *
 * Two different numbers, and presenting them as one would be a lie:
 *
 *  - **while a turn streams** the app only ever sees character deltas, so the
 *    rate is an estimate from a characters-per-token rule of thumb;
 *  - **when a turn closes** the harness itself has reported its token counts, so
 *    the rate is arithmetic on facts, and it replaces the estimate on that turn's
 *    row.
 *
 * Both are measured over the time the model was actually writing: for a finished
 * turn that is the sum of the spans its generated rows streamed over, with the
 * gaps between rows - prompt handling, tool runs and approval waits - left out,
 * because folding them in would make a slow harness look fast.
 *
 * The exact numerator and the window must measure the same thing. The window
 * spans the answer rows and the reasoning rows alike, so when a harness reports
 * thinking tokens as a count separate from the answer ([AgentUsage.reasoningTokens]),
 * both belong in the numerator - [AgentUsage.generationTokens] is
 * exactly that sum, and dividing answer-only tokens by a window that also covers
 * thinking would report every thinking turn as slower than it was.
 */
object AgentThroughput {

    /**
     * Rule of thumb behind the live estimate. Prose and code both sit near four
     * characters per token for the models these harnesses drive. It is a scaling
     * factor, never a measurement, which is why the live number is labelled an
     * estimate and is never presented as a token count.
     */
    const val CHARS_PER_TOKEN = 4

    /**
     * Below this window there is no average worth showing: the first delta lands a
     * fraction of a second after generation starts, and one character over 300 ms
     * would be reported as a spectacular rate.
     */
    const val MIN_WINDOW_MS = 2_000L

    /** Rounded token count behind [chars] of streamed text. */
    fun estimatedTokens(chars: Int): Long =
        if (chars <= 0) 0L else ((chars + CHARS_PER_TOKEN / 2) / CHARS_PER_TOKEN).toLong()

    /**
     * Tokens per second over [windowMs], or null when there is nothing to divide:
     * no tokens, no window, or a window too short to average over. A whole number
     * on purpose: "31 tok/s" is a reading, "31.42 tok/s" claims a precision this
     * measurement does not have.
     */
    fun perSecond(tokens: Long, windowMs: Long): Long? {
        if (tokens <= 0L || windowMs < MIN_WINDOW_MS) return null
        return (tokens * 1_000L + windowMs / 2) / windowMs
    }

    /** Live estimate for the text streamed so far over [windowMs]. */
    fun estimate(chars: Int, windowMs: Long): Long? = perSecond(estimatedTokens(chars), windowMs)

    /**
     * Exact rate of a finished turn, from the tokens the turn generated - the
     * answer count plus, when the harness reports it apart, the reasoning count
     * ([AgentUsage.generationTokens]) - over the time the turn spent writing.
     * Null when either half is missing - Claude reports no usage at all when the
     * turn was interrupted, and a turn that only ran tools, or one rebuilt from
     * complete history messages, has no observed writing window.
     */
    fun exact(generatedTokens: Long?, generationMs: Long?): Long? =
        perSecond(generatedTokens ?: 0L, generationMs ?: -1L)
}
