package com.sangiorgisrl.screenlink.agent

import org.json.JSONObject

/**
 * Turns a failed OpenCode HTTP call into one line the user can act on.
 *
 * A raw status is not an explanation. The body that comes back with a 405 is
 * usually either empty or an HTML error page from the server's own web app, and
 * both readings are worse than useless: an empty body leaves the bare text
 * "OpenCode HTTP 405:" and an HTML body buries the sentence in two kilobytes of
 * markup. The number is only worth showing together with what it means for this
 * transport - a route the server does not have is a version mismatch, not a
 * message the user can retype.
 *
 * These messages stay English literals, like every other harness error: they
 * quote what a remote program answered, and the app cannot translate words it
 * did not write.
 */
object OpenCodeErrors {
    /** A server body past this size is noise: keep the sentence, drop the dump. */
    private const val DETAIL_CHARS = 240

    /**
     * One-line description of a failed request. [code] is the HTTP status and
     * [body] whatever the server sent as its error (JSON, HTML, or nothing).
     */
    fun httpFailure(method: String, path: String, code: Int, body: String?): String =
        buildString {
            append("OpenCode answered HTTP ").append(code)
            append(" for ").append(method).append(' ').append(path)
            statusHint(code, method)?.let { append(" - ").append(it) }
            bodyDetail(body)?.let { append(". The server said: ").append(it) }
        }

    /**
     * What a capability probe saw. `null` means the request never got an answer
     * (connection refused, reset, timeout), which is a different problem from a
     * status code the server deliberately returned.
     */
    fun probeOutcome(path: String, code: Int?): String =
        "$path " + when (code) {
            null -> "did not answer"
            else -> "answered HTTP $code"
        }

    private fun statusHint(code: Int, method: String): String? = when (code) {
        400 -> "the server rejected the request body"
        401, 403 ->
            "the server refused ScreenLink's password for this session - start the session again " +
                "so the server and ScreenLink agree on it"
        404 ->
            "the server has no such route - it speaks a different API version from the one " +
                "ScreenLink detected"
        405 ->
            "the server does not accept $method on that route - it speaks a different API version " +
                "from the one ScreenLink detected"
        409 -> "the server refused because of the session's current state"
        413 -> "the server rejected the request as too large"
        429 -> "the server is rate limiting ScreenLink - try again in a moment"
        in 500..599 -> "the OpenCode server itself failed"
        else -> null
    }

    /**
     * The readable part of an error body: a JSON `message` when the server sent
     * one, a short plain-text body when it sent that, and an explicit note when
     * it sent markup instead of an answer.
     */
    private fun bodyDetail(body: String?): String? {
        val text = body?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (looksLikeMarkup(text)) {
            return "an HTML page instead of JSON, which is what a server serves for a route it does not know"
        }
        val fromJson = runCatching { JSONObject(text) }.getOrNull()?.let { json ->
            sequenceOf("message", "error.message", "error", "data.message", "error.name", "name")
                .mapNotNull { key -> readPath(json, key) }
                .firstOrNull { it.isNotBlank() }
        }
        val detail = (fromJson ?: text).oneLine()
        return detail.takeIf { it.isNotEmpty() }?.let {
            if (it.length <= DETAIL_CHARS) it else it.take(DETAIL_CHARS) + "..."
        }
    }

    /** A v2 server serves its web app for unknown routes, so HTML is a route mismatch. */
    private fun looksLikeMarkup(text: String): Boolean {
        val head = text.take(400).lowercase()
        return head.contains("<!doctype html") || head.contains("<html") || head.contains("<body")
    }

    /** Reads `error.message`-style keys; a nested object becomes its own compact text. */
    private fun readPath(json: JSONObject, path: String): String? {
        var current: Any? = json
        for (segment in path.split('.')) {
            current = (current as? JSONObject)?.opt(segment) ?: return null
        }
        return when (current) {
            null, JSONObject.NULL -> null
            is String -> current
            is JSONObject -> current.optString("message").ifBlank { current.toString() }
            else -> current.toString()
        }
    }

    private fun String.oneLine(): String = replace('\n', ' ').replace('\r', ' ').replace(Regex("\\s+"), " ").trim()
}
