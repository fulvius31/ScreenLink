package com.sangiorgisrl.screenlink.agent

import java.util.Locale

/**
 * Compact display of a token count and of a context-usage percentage.
 *
 * The numbers themselves are never computed here: callers pass what a harness
 * reported (or arithmetic on reported facts), and this only shortens them the
 * way a terminal status line does. A count below 1000 stays exact; above it one
 * decimal is shown, because "12.4K" is readable where "12,431" is not.
 */
object AgentTokenFormat {

    /** `942`, `6.3K`, `258K`, `1.0M` - one decimal under 100 of the unit. */
    fun count(tokens: Long): String = when {
        tokens <= 0L -> "0"
        tokens < 1_000L -> tokens.toString()
        tokens < 1_000_000L -> scaled(tokens, 1_000.0) + "K"
        tokens < 1_000_000_000L -> scaled(tokens, 1_000_000.0) + "M"
        else -> scaled(tokens, 1_000_000_000.0) + "B"
    }

    /**
     * The share of the model's context window a usage fills. Percentages are
     * only ever shown when the harness reported the window itself; callers
     * must not call this with an invented one. Below one percent the answer is
     * `<1%` rather than `0%`, which would read as "nothing is there".
     */
    fun percent(used: Long, window: Long): String {
        if (window <= 0L) return "?"
        if (used <= 0L) return "0%"
        val pct = used.toDouble() * 100.0 / window.toDouble()
        return when {
            pct < 1.0 -> "<1%"
            pct >= 99.5 -> "99%+"
            else -> "${Math.round(pct).toInt()}%"
        }
    }

    private fun scaled(tokens: Long, unit: Double): String {
        val value = tokens / unit
        return if (value >= 100.0) {
            value.toLong().toString()
        } else {
            String.format(Locale.US, "%.1f", value).trimEnd('0').trimEnd('.')
        }
    }
}