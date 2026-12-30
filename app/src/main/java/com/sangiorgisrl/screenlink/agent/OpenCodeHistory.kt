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
    /**
     * The message's creation time on the server's clock. Used only inside this
     * reader to choose the newest answer and to tell whether it belongs to the
     * current turn; it is never copied onto the timeline's local row timestamp.
     */
    val at: Long,
    val text: String,
    /** True when the server reports the message completed; false while it streams. */
    val settled: Boolean,
)

/** One text-bearing message of a session's history, in transcript order. */
data class OpenCodeHistoryEntry(
    /** The server's stable message id, used as the event id so a repeat is cheap. */
    val id: String,
    val at: Long,
    /** `"user"` or `"assistant"`; tool/reasoning-only rows never reach here. */
    val role: String,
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

    /**
     * Every text-bearing user and assistant message on the page, oldest first,
     * for opening a child session whose transcript this device has never seen.
     * A single-session page can arrive newest-first (v2) or oldest-first (v1),
     * so the order is taken from `created`, not from the array. Rows with no
     * text - reasoning or tool calls only - are skipped, exactly as the
     * current-answer read skips them: they are not the conversation the user
     * came back for.
     */
    fun transcript(messages: JSONArray): List<OpenCodeHistoryEntry> {
        // v2 pages are newest-first, v1 oldest-first. Equal timestamps must
        // keep transcript order, so the tiebreak follows the page direction
        // instead of trusting the array order blindly.
        val newestFirst = (0 until messages.length()).any {
            val m = messages.optJSONObject(it)
            m != null && m.has("type") && !m.has("info")
        }
        val parsed = ArrayList<Pair<OpenCodeHistoryEntry, Int>>()
        for (i in 0 until messages.length()) {
            val message = messages.optJSONObject(i) ?: continue
            val entry = parseEntry(message, i) ?: continue
            parsed += entry to i
        }
        return parsed
            .sortedWith(
                compareBy<Pair<OpenCodeHistoryEntry, Int>> { it.first.at }
                    .thenBy { if (newestFirst) -it.second else it.second }
            )
            .map { it.first }
    }

    private fun parse(message: JSONObject): OpenCodeHistoryMessage? {
        val entry = parseEntry(message, 0) ?: return null
        if (entry.role != "assistant") return null
        return OpenCodeHistoryMessage(
            id = entry.id,
            at = entry.at,
            text = entry.text,
            settled = entry.settled,
        )
    }

    private fun parseEntry(message: JSONObject, index: Int = 0): OpenCodeHistoryEntry? {
        val info = message.optJSONObject("info")
        val type = message.optString("type").ifBlank { info?.optString("role").orEmpty() }
        if (type != "user" && type != "assistant") return null
        val id = message.optString("id").ifBlank { info?.optString("id").orEmpty() }
        val time = message.optJSONObject("time") ?: info?.optJSONObject("time")
        val at = time?.optLong("created") ?: 0L
        val completed = time?.optLong("completed") ?: 0L
        val text = textOf(message)
        if (text.isBlank()) return null
        return OpenCodeHistoryEntry(
            id = id.ifBlank { "history-$type-$at-$index" },
            at = at.takeIf { it > 0L } ?: System.currentTimeMillis(),
            role = type,
            text = text,
            settled = completed > 0L,
        )
    }

    /**
     * The text blocks of a message: the `content`/`parts` arrays on both API
     * lines, or the bare `text` field some user rows carry. Non-text parts
     * (reasoning, tools) are skipped.
     */
    private fun textOf(message: JSONObject): String {
        val parts = message.optJSONArray("content") ?: message.optJSONArray("parts")
        if (parts == null) return message.optString("text")
        return buildString {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optString("type") != "text") continue
                val value = part.optString("text")
                if (value.isBlank()) continue
                if (isNotEmpty()) append("\n\n")
                append(value)
            }
        }
    }
}
