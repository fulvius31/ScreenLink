package com.sangiorgisrl.screenlink.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * The newest assistant text a server still has for one session.
 *
 * This exists because the SSE stream is live-only: it does not replay the text
 * that was produced while the app's connection was down. On reconnect the app
 * re-reads the session's projected messages and merges this one message into the
 * local timeline, which repairs the tail of the turn instead of leaving the user
 * with a transcript that stops mid-answer.
 */
data class OpenCodeHistoryMessage(
    /** The server's stable message id, used as the event id so a repeat is cheap. */
    val id: String,
    /** The message's creation time; the timeline uses it for ordering and rates. */
    val at: Long,
    val text: String,
    /** True when the server reports the message completed; false while it streams. */
    val settled: Boolean,
)

/**
 * Reads the message list both OpenCode lines return.
 *
 * v2 projects an assistant as `{id, type:"assistant", time:{created,completed?},
 * content:[{type:"text", text}, …]}`; v1 wraps the same parts as
 * `{info:{id, role, time}, parts:[…]}`. Both shapes are accepted here, and the
 * parser is pure so the merge rules can be pinned without an SSH host.
 */
object OpenCodeHistory {

    /**
     * The newest assistant message that carries text, or null when the page has
     * none. A message made only of reasoning/tool rows is skipped: those are
     * transcript rows, not the answer the user came back for. When the newest
     * assistant row has no text, the text block just before it still wins.
     */
    fun latestAssistant(messages: JSONArray): OpenCodeHistoryMessage? {
        var best: OpenCodeHistoryMessage? = null
        for (i in 0 until messages.length()) {
            val message = messages.optJSONObject(i) ?: continue
            val parsed = parse(message) ?: continue
            // Strictly greater keeps the first of equal timestamps: v2 pages
            // newest-first, so on a page whose rows share a timestamp the first
            // is the one that came last in the turn.
            if (best == null || parsed.at > best.at) best = parsed
        }
        return best
    }

    /**
     * The newest assistant text that belongs to the **current** turn: it must be
     * newer than the newest user message on the page. Without that check, a page
     * fetched while the new prompt has produced no text yet would return the
     * previous turn's answer, which the local transcript already has, and the
     * merge would append it after the new prompt.
     */
    fun currentAnswer(messages: JSONArray): OpenCodeHistoryMessage? {
        var latestUserAt = Long.MIN_VALUE
        var best: OpenCodeHistoryMessage? = null
        for (i in 0 until messages.length()) {
            val message = messages.optJSONObject(i) ?: continue
            val at = timestampOf(message) ?: continue
            if (isUser(message)) {
                if (at > latestUserAt) latestUserAt = at
                continue
            }
            val parsed = parse(message) ?: continue
            if (best == null || parsed.at > best.at) best = parsed
        }
        return best?.takeIf { latestUserAt == Long.MIN_VALUE || it.at > latestUserAt }
    }

    private fun timestampOf(message: JSONObject): Long? {
        val info = message.optJSONObject("info")
        val time = message.optJSONObject("time") ?: info?.optJSONObject("time")
        val created = time?.optLong("created") ?: 0L
        return created.takeIf { it > 0L }
    }

    private fun isUser(message: JSONObject): Boolean {
        val info = message.optJSONObject("info")
        return message.optString("type").ifBlank { info?.optString("role").orEmpty() } == "user"
    }

    private fun parse(message: JSONObject): OpenCodeHistoryMessage? {
        val info = message.optJSONObject("info")
        val type = message.optString("type").ifBlank { info?.optString("role").orEmpty() }
        if (type != "assistant") return null
        val id = message.optString("id").ifBlank { info?.optString("id").orEmpty() }
        val time = message.optJSONObject("time") ?: info?.optJSONObject("time")
        val at = time?.optLong("created") ?: 0L
        val completed = time?.optLong("completed") ?: 0L
        val parts = message.optJSONArray("content")
            ?: message.optJSONArray("parts")
            ?: JSONArray()
        val text = buildString {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optString("type") != "text") continue
                val value = part.optString("text")
                if (value.isBlank()) continue
                if (isNotEmpty()) append("\n\n")
                append(value)
            }
        }
        if (text.isBlank()) return null
        return OpenCodeHistoryMessage(
            id = id.ifBlank { "history-$at" },
            at = at.takeIf { it > 0L } ?: System.currentTimeMillis(),
            text = text,
            settled = completed > 0L,
        )
    }
}
