package com.sangiorgisrl.screenlink.agent

/**
 * Session naming.
 *
 * A session is named after the folder it works in, because that is the thing a
 * user recognises when the list has three Codex sessions open: `screen-on-android`
 * beats `Codex (2)`. A typed name always wins, and the typed name is what is
 * stored, so a rename survives a reconnect.
 *
 * The path is only ever used as a *label*: it is never spliced into a command,
 * which is why this can be plain string work with no quoting concerns.
 */
object AgentSessionTitles {
    /** Long enough for a real project folder, short enough for a one-line row. */
    const val MAX_LENGTH = 48

    /**
     * Joins the name and the model in the row. Punctuation only, so it needs no
     * translation: both sides of it are user data (a folder name the user chose or
     * a model id the harness sent), never a word this app invented.
     */
    private const val MODEL_SEPARATOR = " \u00b7 "

    private const val HOME = "home"

    /** The last path component: `/srv/api` -> `api`, `~/projects/x/` -> `x`. */
    fun fromWorkspace(workspace: String): String {
        val raw = workspace.trim()
        if (raw.isEmpty()) return HOME
        if (raw == "/") return "/"
        val value = raw.trimEnd('/')
        return when {
            value.isEmpty() -> HOME
            value == "~" -> HOME
            else -> value.substringAfterLast('/').ifBlank { HOME }
        }
    }

    /** Trim, collapse runs of whitespace, cap the length. Never reorders or re-cases. */
    fun normalize(raw: String): String {
        val collapsed = raw.trim().replace(Regex("\\s+"), " ")
        return if (collapsed.length <= MAX_LENGTH) collapsed
        else collapsed.take(MAX_LENGTH - 1).trimEnd() + "\u2026"
    }

    /**
     * The name to store: the user's own words first, then the folder, then the
     * harness label. A blank at every step is impossible in practice, but the
     * fallback keeps the list from ever showing an empty row.
     */
    fun resolve(custom: String, workspace: String, fallback: String): String =
        normalize(custom).ifBlank { normalize(fromWorkspace(workspace)) }.ifBlank { fallback }

    /**
     * The stored name plus the model that ran last, for the list row and the
     * transcript header: with three Codex sessions open, "screen-on-android ·
     * gpt-5" answers the question the name alone cannot - which one was the
     * expensive model, and which one is the local one.
     *
     * Display only. The stored title stays exactly what the user named it, so a
     * rename still survives a reconnect and a model switch can never rewrite a
     * session's name. The model is shortened, never the name.
     */
    fun withModel(title: String, model: String?): String {
        val name = normalize(title)
        val value = normalize(model.orEmpty())
        if (value.isEmpty()) return name
        val room = MAX_LENGTH - name.length - MODEL_SEPARATOR.length
        if (room < 2) return name
        val shown = if (value.length <= room) value else value.take(room - 1).trimEnd() + "\u2026"
        return name + MODEL_SEPARATOR + shown
    }
}
