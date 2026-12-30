package com.sangiorgisrl.screenlink.agent

/**
 * Turns remote agent output into text that is safe for Compose.
 *
 * Agent CLIs and tool output can carry ANSI colour/cursor sequences, OSC
 * clipboard/hyperlink writes, DCS/APC payloads and raw control bytes. The app
 * deliberately never hands this text to a terminal emulator in the agent UI, so
 * stripping it here is the security boundary as well as the layout fix.
 *
 * The parser is a small state machine rather than a regex: unterminated escape
 * sequences cannot make it backtrack catastrophically, and every control byte
 * is dropped except the two whitespace controls Compose can render.
 */
object AgentSanitizer {

    /** Hard cap for one event/message, so a malicious or runaway tool cannot OOM the UI. */
    const val MAX_TEXT_CHARS: Int = 120_000

    private const val TRUNCATED_SUFFIX = "\n… [output truncated]"

    fun clean(input: String, maxChars: Int = MAX_TEXT_CHARS): String {
        if (input.isEmpty()) return input
        val out = StringBuilder(minOf(input.length, maxChars + TRUNCATED_SUFFIX.length))
        var i = 0
        while (i < input.length && out.length < maxChars) {
            val c = input[i]
            when {
                c == '\u001B' -> i = skipEscape(input, i)
                c == '\u009B' -> i = skipCsi(input, i + 1)
                c == '\u009D' -> i = skipOsc(input, i + 1)
                c == '\u0090' || c == '\u0098' || c == '\u009E' || c == '\u009F' ->
                    i = skipStringControl(input, i + 1)
                c == '\n' || c == '\t' -> {
                    out.append(c)
                    i++
                }
                c == '\r' -> {
                    // Normalize CRLF and drop a bare CR: agent text is not a terminal screen.
                    if (i + 1 < input.length && input[i + 1] == '\n') {
                        i += 2
                        out.append('\n')
                    } else {
                        i++
                    }
                }
                c.code < 0x20 || c.code == 0x7F || c.code in 0x80..0x9F -> i++
                // Bidirectional overrides can make a command/diff look different
                // from the bytes that will actually run. Drop them at the boundary.
                c == '\u200E' || c == '\u200F' ||
                    c.code in 0x202A..0x202E || c.code in 0x2066..0x2069 ||
                    c == '\uFEFF' -> i++
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        if (i < input.length) {
            // Keep the cap but never split a surrogate pair in the middle.
            if (out.isNotEmpty() && out.last().isHighSurrogate()) out.setLength(out.length - 1)
            out.append(TRUNCATED_SUFFIX)
        }
        return out.toString()
    }

    private fun skipEscape(s: String, esc: Int): Int {
        val next = esc + 1
        if (next >= s.length) return s.length
        return when (val kind = s[next]) {
            '[' -> skipCsi(s, next + 1)
            ']' -> skipOsc(s, next + 1)
            'P', 'X', '^', '_' -> skipStringControl(s, next + 1)
            else -> {
                // Charset designators (ESC ( B, ESC # 8, ESC % G) have one
                // intermediate byte followed by a final byte. Other Fe escapes
                // (ESC 7, ESC =, ESC c) are a single final byte.
                if (kind.code in 0x20..0x2F) (next + 2).coerceAtMost(s.length)
                else next + 1
            }
        }
    }

    /** CSI: parameter/intermediate bytes then one final byte in 0x40..0x7E. */
    private fun skipCsi(s: String, start: Int): Int {
        var i = start
        while (i < s.length) {
            val c = s[i].code
            i++
            if (c in 0x40..0x7E) return i
        }
        return s.length
    }

    /** OSC: terminated by BEL or ST (ESC \). */
    private fun skipOsc(s: String, start: Int): Int {
        var i = start
        while (i < s.length) {
            val c = s[i]
            if (c == '\u0007') return i + 1
            if (c == '\u001B' && i + 1 < s.length && s[i + 1] == '\\') return i + 2
            i++
        }
        return s.length
    }

    /** DCS/SOS/PM/APC: terminated by ST (ESC \). */
    private fun skipStringControl(s: String, start: Int): Int {
        var i = start
        while (i < s.length) {
            if (s[i] == '\u001B' && i + 1 < s.length && s[i + 1] == '\\') return i + 2
            i++
        }
        return s.length
    }
}
