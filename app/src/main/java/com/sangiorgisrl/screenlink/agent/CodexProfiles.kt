package com.sangiorgisrl.screenlink.agent

/**
 * Codex configuration profiles for the app-server transport.
 *
 * `codex --profile <name>` layers `$CODEX_HOME/<name>.config.toml` on top of the
 * base user config, but it only applies to runtime commands. Measured against
 * codex-cli 0.173.0: `codex app-server` rejects `--profile` ("only applies to
 * runtime commands"), while `codex app-server -c key=value` is accepted and
 * really changes the config (a thread started with `-c model="x"` reports `x`).
 *
 * So a profile is applied the way Codex itself applies it: by reading the
 * profile file and passing each assignment through as a `-c` override. The value
 * is parsed by Codex as TOML, which means the right-hand side can be forwarded
 * verbatim instead of being re-encoded here.
 */
object CodexProfiles {

    /** Long enough for any profile name, short enough to stay a safe file name. */
    const val MAX_NAME_LENGTH = 64

    /** A profile file is small; refuse to read a runaway one. */
    const val MAX_FILE_BYTES = 64 * 1024

    /**
     * A profile name becomes part of a remote path, so only characters that
     * cannot escape `$CODEX_HOME` are accepted: no `/`, no `.` as the first
     * character, no whitespace or control characters.
     */
    private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,${MAX_NAME_LENGTH - 1}}")

    /** A bare or dotted TOML key. Quoted keys are skipped rather than guessed at. */
    private val KEY = Regex("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*")

    /** What a profile file turns into. [skipped] counts assignments that were not safe to forward. */
    data class Overrides(val args: List<String>, val skipped: Int) {
        val isEmpty: Boolean get() = args.isEmpty()
    }

    fun isValidName(name: String): Boolean = NAME.matches(name)

    /**
     * The profile file Codex would load, as a shell expression. `CODEX_HOME` is
     * honored the same way Codex honors it; `$HOME/.codex` is the default.
     */
    fun remotePathExpression(name: String): String =
        "\"\${CODEX_HOME:-\$HOME/.codex}/$name.config.toml\""

    /**
     * Convert profile TOML into `-c key=value` arguments.
     *
     * Handles the shape profiles actually have: top-level assignments, `[table]`
     * headers (forwarded as dotted paths), comments and blank lines. A value that
     * spans lines (multiline string, array, array-of-tables) cannot be expressed
     * as one `-c` argument and is counted in [Overrides.skipped] instead of being
     * silently mangled.
     */
    fun overrides(toml: String): Overrides {
        val args = ArrayList<String>()
        var skipped = 0
        var table: String? = null
        var insideUnsupportedTable = false
        for (rawLine in toml.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.startsWith("[[")) {
                // Arrays of tables have no `-c` spelling.
                insideUnsupportedTable = true
                table = null
                continue
            }
            if (line.startsWith("[")) {
                val close = line.indexOf(']')
                if (close < 0) {
                    skipped++
                    continue
                }
                val header = line.substring(1, close).trim()
                if (KEY.matches(header)) {
                    table = header
                    insideUnsupportedTable = false
                } else {
                    insideUnsupportedTable = true
                    table = null
                }
                continue
            }
            if (insideUnsupportedTable) {
                skipped++
                continue
            }
            val equals = line.indexOf('=')
            if (equals <= 0) {
                skipped++
                continue
            }
            val key = line.substring(0, equals).trim()
            if (!KEY.matches(key)) {
                skipped++
                continue
            }
            val value = stripComment(line.substring(equals + 1)).trim()
            if (value.isEmpty() || !isSingleLineValue(value)) {
                skipped++
                continue
            }
            args += (if (table == null) key else "$table.$key") + "=" + value
        }
        return Overrides(args, skipped)
    }

    /** Cut a trailing `# comment`, ignoring `#` inside a quoted string. */
    private fun stripComment(text: String): String {
        var quote: Char? = null
        var escaped = false
        for (i in text.indices) {
            val c = text[i]
            when {
                escaped -> escaped = false
                c == '\\' && quote == '"' -> escaped = true
                quote == null && (c == '"' || c == '\'') -> quote = c
                quote == c -> quote = null
                quote == null && c == '#' -> return text.substring(0, i)
            }
        }
        return text
    }

    /**
     * A value is forwarded only when it is self-contained on one line: balanced
     * quotes, brackets and braces. A false negative only means the setting is
     * skipped and reported, never guessed.
     */
    private fun isSingleLineValue(value: String): Boolean {
        if (value.startsWith("\"\"\"") || value.startsWith("'''")) return false
        var quote: Char? = null
        var escaped = false
        var square = 0
        var curly = 0
        for (c in value) {
            when {
                escaped -> escaped = false
                c == '\\' && quote == '"' -> escaped = true
                quote == null && (c == '"' || c == '\'') -> quote = c
                quote == c -> quote = null
                quote == null && c == '[' -> square++
                quote == null && c == ']' -> square--
                quote == null && c == '{' -> curly++
                quote == null && c == '}' -> curly--
            }
            if (square < 0 || curly < 0) return false
        }
        return quote == null && square == 0 && curly == 0
    }
}
