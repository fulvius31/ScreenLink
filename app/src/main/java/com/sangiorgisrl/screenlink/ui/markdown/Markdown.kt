package com.sangiorgisrl.screenlink.ui.markdown

/**
 * A deliberately small Markdown reader for agent transcripts.
 *
 * The harnesses answer in Markdown, so the transcript has to render it, but a
 * full CommonMark implementation is neither needed nor wanted here: this parses
 * the subset agents actually emit (headings, paragraphs, fenced code, lists,
 * block quotes, rules, and the inline emphasis / code / link forms) and treats
 * everything else as literal text.
 *
 * Two rules keep it safe for a transcript:
 * - **Nothing is dropped.** Text that is not a recognised construct is emitted
 *   exactly as typed, including an unbalanced `**` or a stray `#`. A renderer
 *   that swallows characters makes an agent answer impossible to trust.
 * - **Streaming is expected.** An unterminated fence becomes a code block of
 *   what has arrived so far, so a turn being written never flashes raw markers
 *   at the end and then re-lays itself.
 *
 * The model is pure Kotlin: [Markdown.blocks] and [Markdown.inline] can be
 * tested without Compose, and the renderer in `MarkdownContent.kt` only maps
 * these values onto text styles.
 */
sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock

    /** A fenced block. [unclosed] marks a fence the stream has not finished. */
    data class Code(val language: String?, val text: String, val unclosed: Boolean) : MarkdownBlock

    data class Quote(val text: String) : MarkdownBlock
    data class ListBlock(val ordered: Boolean, val items: List<ListItem>) : MarkdownBlock
    data object Rule : MarkdownBlock

    /**
     * A GitHub-flavoured pipe table. Harnesses emit these constantly (model
     * catalogues, diff summaries, cost tables), and without a block of its own a
     * table is just a paragraph: the user reads `|---|---|` instead of a grid.
     *
     * [header], every row of [rows] and [alignments] all have the same number of
     * entries. A table that does not have that shape is not a table: the parser
     * leaves it as a paragraph so no text is dropped.
     */
    data class Table(
        val header: List<String>,
        val rows: List<List<String>>,
        val alignments: List<TableAlignment>,
    ) : MarkdownBlock
}

/** Column alignment, read from the `:---:` markers of the delimiter row. */
enum class TableAlignment { Left, Center, Right }

data class ListItem(val depth: Int, val text: String)

/** One run of characters sharing a set of inline styles. */
data class InlineSegment(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strike: Boolean = false,
    val code: Boolean = false,
    val link: String? = null,
)

object Markdown {
    private val heading = Regex("^(#{1,6})\\s+(.*?)\\s*#*$")
    private val rule = Regex("^ {0,3}([-*_])(?:\\s*\\1){2,} *$")
    private val bullet = Regex("^( {0,10})([-*+])\\s+(.*)$")
    private val numbered = Regex("^( {0,10})(\\d{1,3})[.)]\\s+(.*)$")
    private val fence = Regex("^ {0,3}(`{3,}|~{3,})(.*)$")
    private val delimiterCell = Regex("^:?-+:?$")
    private val url = Regex("https?://[^\\s<>()\\[\\]\"']+|www\\.[A-Za-z0-9.-]+\\.[A-Za-z]{2,}[^\\s<>()\\[\\]\"']*")
    private val emphasisMarkers = listOf("**", "__", "~~", "*", "_")

    /**
     * How deep link labels and emphasis may nest before the rest is literal text.
     * Real Markdown stays in single digits; the cap exists so a hostile message
     * cannot overflow the stack while rendering.
     */
    private const val MAX_INLINE_DEPTH = 8

    /**
     * Bounds on a pipe table. A hostile harness can send a grid with a million
     * cells, and the block model would then hold a million strings the layout has
     * to measure. Past the bound the grid is abandoned - and the text is not: the
     * lines fall back to paragraphs, so the losslessness rule still holds.
     */
    private const val MAX_TABLE_COLUMNS = 24
    private const val MAX_TABLE_ROWS = 200

    /** A cell longer than this is only measured up to here when sizing a column. */
    private const val MAX_MEASURED_CHARS = 120

    /** Column weight bounds: below/above these lengths the weight is flat. */
    private const val SHORT_CELL_CHARS = 8
    private const val WIDE_CELL_CHARS = 40
    private const val MIN_COLUMN_WEIGHT = 1f
    private const val MAX_COLUMN_WEIGHT = 5f

    fun blocks(text: String): List<MarkdownBlock> {
        if (text.isEmpty()) return emptyList()
        val lines = text.split('\n')
        val out = ArrayList<MarkdownBlock>()
        val paragraph = ArrayList<String>()

        fun flushParagraph() {
            if (paragraph.isEmpty()) return
            out += MarkdownBlock.Paragraph(paragraph.joinToString("\n"))
            paragraph.clear()
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                flushParagraph()
                i++
                continue
            }
            val fenceMatch = fence.matchEntire(line)
            if (fenceMatch != null) {
                flushParagraph()
                val marker = fenceMatch.groupValues[1]
                val language = fenceMatch.groupValues[2].trim().split(Regex("[\\s,]")).firstOrNull()
                    ?.takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() || c == '+' || c == '-' || c == '.' } }
                val body = ArrayList<String>()
                var closed = false
                i++
                while (i < lines.size) {
                    val candidate = lines[i].trim()
                    if (candidate.isNotEmpty() && candidate.all { it == marker[0] } &&
                        candidate.length >= marker.length
                    ) {
                        closed = true
                        i++
                        break
                    }
                    body += lines[i]
                    i++
                }
                out += MarkdownBlock.Code(language, body.joinToString("\n"), unclosed = !closed)
                continue
            }
            val headingMatch = heading.matchEntire(trimmed)
            if (headingMatch != null) {
                flushParagraph()
                out += MarkdownBlock.Heading(headingMatch.groupValues[1].length, headingMatch.groupValues[2])
                i++
                continue
            }
            if (rule.matches(trimmed)) {
                flushParagraph()
                out += MarkdownBlock.Rule
                i++
                continue
            }
            if (trimmed.startsWith(">")) {
                flushParagraph()
                val quote = ArrayList<String>()
                while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                    quote += lines[i].trimStart().removePrefix(">").trimStart()
                    i++
                }
                out += MarkdownBlock.Quote(quote.joinToString("\n"))
                continue
            }
            if (bullet.matchEntire(line) != null || numbered.matchEntire(line) != null) {
                flushParagraph()
                val ordered = numbered.matchEntire(line) != null
                val items = ArrayList<ListItem>()
                while (i < lines.size) {
                    val match = (if (ordered) numbered else bullet).matchEntire(lines[i]) ?: break
                    val indent = match.groupValues[1].length
                    val body = StringBuilder(match.groupValues[3])
                    i++
                    // A continuation line is indented and starts no new block.
                    while (i < lines.size) {
                        val next = lines[i]
                        if (next.isBlank() || next.startsWith("```") || next.startsWith("~~~") ||
                            heading.matches(next.trim()) || bullet.matchEntire(next) != null ||
                            numbered.matchEntire(next) != null || next.trimStart().startsWith(">") ||
                            tableAt(lines, i) != null
                        ) {
                            break
                        }
                        body.append('\n').append(next.trimStart())
                        i++
                    }
                    items += ListItem(depth = if (indent >= 4) 2 else if (indent >= 2) 1 else 0, text = body.toString())
                }
                if (items.isNotEmpty()) out += MarkdownBlock.ListBlock(ordered, items)
                continue
            }
            val table = tableAt(lines, i)
            if (table != null) {
                flushParagraph()
                out += table.block
                i = table.next
                continue
            }
            paragraph += line
            i++
        }
        flushParagraph()
        return out
    }

    /** Result of a table run: the block plus the first line after it. */
    private class TableRun(val block: MarkdownBlock.Table, val next: Int)

    /**
     * Recognises a pipe table at [at]: a header row containing `|` with a
     * `---`-only delimiter row under it, then any number of rows that line up.
     *
     * Anything that does not fit that shape returns null, and the lines are left to
     * the paragraph branch. That is deliberate: dropping a row that does not line up
     * with the header would hide characters the harness actually sent.
     */
    private fun tableAt(lines: List<String>, at: Int): TableRun? {
        val headerLine = lines[at]
        if (!headerLine.contains('|') || at + 1 >= lines.size) return null
        val header = splitRow(headerLine)
        val delimiter = splitRow(lines[at + 1])
        if (header.isEmpty() || header.size > MAX_TABLE_COLUMNS) return null
        if (delimiter.size != header.size) return null
        val alignments = ArrayList<TableAlignment>(delimiter.size)
        for (cell in delimiter) {
            if (!delimiterCell.matches(cell)) return null
            alignments += when {
                cell.startsWith(":") && cell.endsWith(":") -> TableAlignment.Center
                cell.endsWith(":") -> TableAlignment.Right
                else -> TableAlignment.Left
            }
        }
        val rows = ArrayList<List<String>>()
        var i = at + 2
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank() || !line.contains('|') || fence.matches(line)) break
            val cells = splitRow(line)
            if (cells.size != header.size) break
            rows += cells
            i++
            // Over the bound the grid is abandoned, but the text is not: the source
            // falls back to paragraphs and every character still reaches the screen.
            if (rows.size >= MAX_TABLE_ROWS) return null
        }
        return TableRun(MarkdownBlock.Table(header, rows, alignments), next = i)
    }

    /**
     * Splits one table row into cells. A `|` inside a backtick span, or escaped as
     * `\|`, is content rather than a column break: a cell holding `` `a | b` `` is
     * one cell, and unescaping it is what lets the cell show the pipe at all (the
     * inline parser has no rule for `\|`).
     */
    private fun splitRow(line: String): List<String> {
        var s = line.trim()
        if (s.startsWith("|")) s = s.substring(1)
        if (s.endsWith("|") && !s.endsWith("\\|")) s = s.substring(0, s.length - 1)
        val cells = ArrayList<String>()
        val current = StringBuilder()
        var i = 0
        var codeRun = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length && s[i + 1] == '|') {
                current.append('|')
                i += 2
                continue
            }
            if (c == '`') {
                val run = backtickRun(s, i)
                codeRun = when {
                    codeRun == 0 -> run
                    run == codeRun -> 0
                    else -> codeRun
                }
                current.append(s, i, i + run)
                i += run
                continue
            }
            if (c == '|' && codeRun == 0) {
                cells += current.toString().trim()
                current.setLength(0)
                i++
                continue
            }
            current.append(c)
            i++
        }
        cells += current.toString().trim()
        return cells
    }

    /**
     * Relative column widths for the Compose layout: a column of one-character
     * flags must not take the room a column of file paths needs. Pure so the rule
     * is testable off the device; the renderer only feeds the result to
     * `Modifier.weight`.
     */
    fun columnWeights(header: List<String>, rows: List<List<String>>): List<Float> {
        if (header.isEmpty()) return emptyList()
        val widths = IntArray(header.size)
        fun consider(column: Int, text: String) {
            val length = minOf(text.length, MAX_MEASURED_CHARS)
            if (length > widths[column]) widths[column] = length
        }
        header.forEachIndexed { column, text -> consider(column, text) }
        rows.forEach { row ->
            row.forEachIndexed { column, text ->
                if (column < widths.size) consider(column, text)
            }
        }
        return widths.map { length ->
            when {
                length <= SHORT_CELL_CHARS -> MIN_COLUMN_WEIGHT
                length >= WIDE_CELL_CHARS -> MAX_COLUMN_WEIGHT
                else -> MIN_COLUMN_WEIGHT + length / 8f
            }
        }
    }

    fun inline(text: String): List<InlineSegment> = parseInline(text, link = null, bold = false, italic = false, strike = false)

    private fun parseInline(
        text: String,
        link: String?,
        bold: Boolean,
        italic: Boolean,
        strike: Boolean,
        depth: Int = 0,
    ): List<InlineSegment> {
        val out = ArrayList<InlineSegment>()
        val buffer = StringBuilder()

        fun flush() {
            if (buffer.isEmpty()) return
            out += InlineSegment(buffer.toString(), bold, italic, strike, code = false, link = link)
            buffer.setLength(0)
        }

        // Link labels and emphasis nest by recursing. A harness can send tens of
        // thousands of nested brackets inside one message; recursing that deep
        // overflows the JVM stack, and a StackOverflowError is not catchable, so
        // it would take the UI down. Past this depth the rest is literal text.
        if (depth > MAX_INLINE_DEPTH) {
            out += InlineSegment(text, bold, italic, strike, code = false, link = link)
            return out
        }

        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length && text[i + 1].isPunctuation()) {
                buffer.append(text[i + 1])
                i += 2
                continue
            }
            if (c == '`') {
                val close = closingBacktick(text, i)
                if (close != null) {
                    flush()
                    val inner = text.substring(i + backtickRun(text, i), close)
                    out += InlineSegment(inner.trimIfSpaced(), bold, italic, strike, code = true, link = link)
                    i = close + backtickRun(text, close)
                    continue
                }
            }
            if (c == '[') {
                val linkEnd = linkBounds(text, i)
                if (linkEnd != null) {
                    val (labelEnd, targetEnd, target) = linkEnd
                    flush()
                    out += parseInline(text.substring(i + 1, labelEnd), target, bold, italic, strike, depth + 1)
                    i = targetEnd
                    continue
                }
            }
            // Only text that can actually start a URL is offered to the regex.
            // Running it at every character rescans the rest of the paragraph,
            // which is quadratic on a long message and can stall the UI.
            if (c == 'h' || c == 'w') {
                val urlMatch = url.find(text, i)
                if (urlMatch != null && urlMatch.range.first == i) {
                    val value = urlMatch.value.trimEnd('.', ',', ';', ':', '!', '?', ')', '\'')
                    flush()
                    out += InlineSegment(value, bold, italic, strike, code = false, link = normalizeUrl(value))
                    i += value.length
                    continue
                }
            }
            val marker = emphasisMarkers.firstOrNull { text.startsWith(it, i) }
            if (marker != null && canOpen(text, i, marker)) {
                val close = findCloser(text, i + marker.length, marker)
                if (close != null) {
                    val inner = text.substring(i + marker.length, close)
                    if (inner.isNotEmpty()) {
                        flush()
                        out += parseInline(
                            inner,
                            link,
                            bold = bold || marker == "**" || marker == "__",
                            italic = italic || marker == "*" || marker == "_",
                            strike = strike || marker == "~~",
                            depth = depth + 1,
                        )
                        i = close + marker.length
                        continue
                    }
                }
            }
            buffer.append(c)
            i++
        }
        flush()
        return out
    }

    private fun backtickRun(text: String, at: Int): Int {
        var n = 0
        while (at + n < text.length && text[at + n] == '`') n++
        return n
    }

    /** Index of the closing run of the same length, or null when the span never closes. */
    private fun closingBacktick(text: String, at: Int): Int? {
        val size = backtickRun(text, at)
        var i = at + size
        while (i + size <= text.length) {
            if (text[i] == '`' && backtickRun(text, i) == size && (i + size >= text.length || text[i + size] != '`')) {
                return i
            }
            i++
        }
        return null
    }

    private data class LinkBounds(val labelEnd: Int, val targetEnd: Int, val target: String)

    private fun linkBounds(text: String, at: Int): LinkBounds? {
        var label = at + 1
        var depth = 1
        while (label < text.length) {
            when (text[label]) {
                '[' -> depth++
                ']' -> depth--
            }
            if (depth == 0) break
            label++
        }
        if (label >= text.length || text[label] != ']' || label + 1 >= text.length || text[label + 1] != '(') return null
        var end = label + 2
        var nested = 0
        while (end < text.length) {
            when (text[end]) {
                '(' -> nested++
                ')' -> if (nested == 0) {
                        return LinkBounds(label, end + 1, text.substring(label + 2, end).trim())
                    } else nested--
            }
            end++
        }
        return null
    }

    private fun canOpen(text: String, at: Int, marker: String): Boolean {
        val after = at + marker.length
        if (after >= text.length || text[after].isWhitespace()) return false
        if (marker == "_" || marker == "__") {
            if (at > 0 && text[at - 1].isLetterOrDigit()) return false
        }
        return true
    }

    private fun findCloser(text: String, from: Int, marker: String): Int? {
        var i = from
        while (i + marker.length <= text.length) {
            if (text.startsWith(marker, i) && !text[i - 1].isWhitespace() &&
                (marker != "_" && marker != "__" || i + marker.length >= text.length || !text[i + marker.length].isLetterOrDigit())
            ) {
                return i
            }
            i++
        }
        return null
    }

    private fun normalizeUrl(value: String): String =
        if (value.startsWith("www.")) "https://$value" else value

    private fun String.trimIfSpaced(): String =
        if (length >= 2 && first() == ' ' && last() == ' ') trim() else this

    private fun Char.isPunctuation(): Boolean = this in "\\`*_[]()<>#~+-=.!:;,?\"'${'$'}"
}
