package com.sangiorgisrl.screenlink.ui.markdown

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Parser tests for the transcript Markdown reader.
 *
 * The contract that matters most here is losslessness: an agent answer that is
 * not Markdown has to come back character for character, and an answer that is
 * half-written (streaming) must still render as the block it is becoming.
 */
class MarkdownTest {

    @Test
    fun `ordinary text is one paragraph and nothing is rewritten`() {
        assertEquals(
            listOf(MarkdownBlock.Paragraph("Running the tests now.\nThey passed.")),
            Markdown.blocks("Running the tests now.\nThey passed."),
        )
    }

    @Test
    fun `blank lines split paragraphs`() {
        assertEquals(
            listOf(MarkdownBlock.Paragraph("one"), MarkdownBlock.Paragraph("two")),
            Markdown.blocks("one\n\ntwo"),
        )
    }

    @Test
    fun `headings keep their level and drop the trailing hashes`() {
        assertEquals(MarkdownBlock.Heading(1, "Title"), Markdown.blocks("# Title").single())
        assertEquals(MarkdownBlock.Heading(3, "Sub"), Markdown.blocks("### Sub ##").single())
        // No space after the hashes is not a heading.
        assertEquals(MarkdownBlock.Paragraph("#hashtag"), Markdown.blocks("#hashtag").single())
    }

    @Test
    fun `a fenced block keeps its body verbatim and reports the language`() {
        assertEquals(
            MarkdownBlock.Code("kotlin", "val x = 1\nval y = 2", unclosed = false),
            Markdown.blocks("```kotlin\nval x = 1\nval y = 2\n```").single(),
        )
    }

    @Test
    fun `an unterminated fence is a code block, not stray markers`() {
        assertEquals(
            MarkdownBlock.Code(null, "git status", unclosed = true),
            Markdown.blocks("```\ngit status").single(),
        )
    }

    @Test
    fun `lists keep order, nesting and continuation lines`() {
        assertEquals(
            MarkdownBlock.ListBlock(
                ordered = false,
                items = listOf(ListItem(0, "first"), ListItem(1, "nested"), ListItem(0, "second\nwrapped")),
            ),
            Markdown.blocks("- first\n  - nested\n- second\n  wrapped").let { blocks ->
                blocks.single() as MarkdownBlock.ListBlock
            },
        )
        assertEquals(
            listOf(ListItem(0, "one"), ListItem(0, "two")),
            (Markdown.blocks("1. one\n2. two").single() as MarkdownBlock.ListBlock).items,
        )
    }

    @Test
    fun `quotes and rules become their own blocks`() {
        assertEquals(MarkdownBlock.Quote("quoted\nmore"), Markdown.blocks("> quoted\n> more").single())
        assertEquals(MarkdownBlock.Rule, Markdown.blocks("---").single())
    }

    @Test
    fun `a pipe table becomes a grid instead of a wall of pipes`() {
        val source = """
            | Model | Context | Price |
            | --- | --- | --- |
            | gpt-5 | 200k | 1.25 |
            | qwen | 262k | 0.00 |
        """.trimIndent()
        assertEquals(
            MarkdownBlock.Table(
                header = listOf("Model", "Context", "Price"),
                rows = listOf(
                    listOf("gpt-5", "200k", "1.25"),
                    listOf("qwen", "262k", "0.00"),
                ),
                alignments = List(3) { TableAlignment.Left },
            ),
            Markdown.blocks(source).single(),
        )
    }

    @Test
    fun `the delimiter row sets the column alignment`() {
        val block = Markdown.blocks("| a | b | c |\n| :--- | :---: | ---: |\n| 1 | 2 | 3 |")
            .single() as MarkdownBlock.Table
        assertEquals(
            listOf(TableAlignment.Left, TableAlignment.Center, TableAlignment.Right),
            block.alignments,
        )
    }

    @Test
    fun `a pipe inside a code span or escaped as a marker stays inside its cell`() {
        // Agents put `a | b` in a cell constantly; splitting on that pipe would
        // shift every later column by one and invent a column out of nothing.
        val source = """
            | `a | b` | c\|d | x |
            | --- | --- | --- |
            | `a | b` | c\|d | x |
        """.trimIndent()
        assertEquals(
            listOf("`a | b`", "c|d", "x"),
            (Markdown.blocks(source).single() as MarkdownBlock.Table).rows.single(),
        )
    }

    @Test
    fun `pipe text without a delimiter row is left as an ordinary paragraph`() {
        assertEquals(
            listOf(MarkdownBlock.Paragraph("| Model | Price |\n| gpt-5 | 1.25 |")),
            Markdown.blocks("| Model | Price |\n| gpt-5 | 1.25 |"),
        )
    }

    @Test
    fun `a row that does not line up ends the table and keeps its text`() {
        val source = """
            | a | b |
            | --- | --- |
            | 1 | 2 |
            | 3 | 4 | 5 |
        """.trimIndent()
        assertEquals(
            listOf(
                MarkdownBlock.Table(
                    header = listOf("a", "b"),
                    rows = listOf(listOf("1", "2")),
                    alignments = List(2) { TableAlignment.Left },
                ),
                MarkdownBlock.Paragraph("| 3 | 4 | 5 |"),
            ),
            Markdown.blocks(source),
        )
    }

    @Test
    fun `a table that is still arriving is a table, not stray markers`() {
        assertEquals(
            MarkdownBlock.Table(
                header = listOf("Model", "Context"),
                rows = listOf(listOf("gpt-5", "200k")),
                alignments = List(2) { TableAlignment.Left },
            ),
            Markdown.blocks("| Model | Context |\n| --- | --- |\n| gpt-5 | 200k").single(),
        )
    }

    @Test
    fun `a table that follows a list is a table and its cells keep their markers`() {
        val source = """
            - two models compared
            - prices per million tokens

            | Model | Context |
            |:------|--------:|
            | `gpt-5` | 200k |
        """.trimIndent()
        val table = Markdown.blocks(source).last() as MarkdownBlock.Table
        assertEquals(listOf("Model", "Context"), table.header)
        assertEquals(listOf("`gpt-5`", "200k"), table.rows.single())
        assertEquals(
            listOf(TableAlignment.Left, TableAlignment.Right),
            table.alignments,
        )
    }

    @Test
    fun `an oversized table stays text rather than becoming a million cells`() {
        // The block model is held in memory and laid out by Compose, so a hostile
        // harness must not be able to hand it a grid of unbounded size. Over the
        // bound the grid is abandoned and the characters fall back to paragraphs.
        val wideHeader = "| " + (1..40).joinToString(" | ") { "c$it" } + " |"
        val wideDelimiter = "| " + (1..40).joinToString(" | ") { "---" } + " |"
        assertTrue(Markdown.blocks("$wideHeader\n$wideDelimiter").none { it is MarkdownBlock.Table })

        val manyRows = "| a | b |\n| --- | --- |\n" +
            (1..250).joinToString("\n") { "| a | b |" }
        assertTrue(Markdown.blocks(manyRows).none { it is MarkdownBlock.Table })
    }

    @Test
    fun `column weights follow the content and keep a floor`() {
        val weights = Markdown.columnWeights(
            header = listOf("ok", "path"),
            rows = listOf(listOf("y", "/srv/api/app/src/main/kotlin/ScreenLinkApplicationModule.kt")),
        )
        assertEquals(2, weights.size)
        assertTrue(weights[1] > weights[0])
        // An empty cell must not collapse its column to nothing.
        assertEquals(listOf(1f, 1f), Markdown.columnWeights(listOf("a", "b"), listOf(listOf("", ""))))
        // A runaway cell is only measured so far, so one cell cannot widen the grid.
        val capped = Markdown.columnWeights(listOf("x"), listOf(listOf("z".repeat(10_000))))
        assertTrue(capped.single() <= 5f)
    }

    @Test
    fun `emphasis spans carry their style and the text is unchanged`() {
        assertEquals(
            listOf(
                InlineSegment("done "),
                InlineSegment("fast", bold = true),
                InlineSegment(" and "),
                InlineSegment("slow", italic = true),
            ),
            Markdown.inline("done **fast** and *slow*"),
        )
    }

    @Test
    fun `code spans suppress emphasis inside them`() {
        assertEquals(
            listOf(InlineSegment("a **b** c", code = true)),
            Markdown.inline("`a **b** c`"),
        )
    }

    @Test
    fun `unbalanced markers stay literal`() {
        assertEquals(listOf(InlineSegment("**unclosed")), Markdown.inline("**unclosed"))
        assertEquals(listOf(InlineSegment("snake_case_name")), Markdown.inline("snake_case_name"))
        assertEquals(listOf(InlineSegment("a * b")), Markdown.inline("a * b"))
    }

    @Test
    fun `backslash escapes remove the marker`() {
        assertEquals(listOf(InlineSegment("*not emphasis*")), Markdown.inline("\\*not emphasis\\*"))
    }

    @Test
    fun `links keep their label and resolve a target`() {
        assertEquals(
            listOf(
                InlineSegment("see "),
                InlineSegment("the docs", link = "https://example.com/d"),
            ),
            Markdown.inline("see [the docs](https://example.com/d)"),
        )
    }

    @Test
    fun `bare urls are linked and trailing punctuation is left outside`() {
        assertEquals(
            listOf(
                InlineSegment("open "),
                InlineSegment("https://example.com/x", link = "https://example.com/x"),
                InlineSegment("."),
            ),
            Markdown.inline("open https://example.com/x."),
        )
        assertEquals(
            "https://www.example.com",
            Markdown.inline("www.example.com").single().link,
        )
    }

    @Test
    fun `text with no markdown constructs survives verbatim`() {
        val samples = listOf(
            "plain text",
            "a * b _ c __ d f",
            "C:\\path\\to\\file and 100% sure",
            "``unbalanced and ](stray",
            "snake_case_name and 2 * 3 * 4",
        )
        samples.forEach { sample ->
            assertEquals(sample, Markdown.inline(sample).joinToString("") { it.text }, "for: $sample")
        }
    }

    @Test
    fun `only the markers are consumed, never the words`() {
        val segments = Markdown.inline("**bold** and `code` and [link](http://x.y)")
        assertEquals("bold and code and link", segments.joinToString("") { it.text })
        assertEquals(
            listOf(
                InlineSegment("bold", bold = true),
                InlineSegment(" and "),
                InlineSegment("code", code = true),
                InlineSegment(" and "),
                InlineSegment("link", link = "http://x.y"),
            ),
            segments,
        )
    }

    @Test
    fun `a realistic harness answer lays out as blocks, not markers`() {
        val answer = """
            ## What I changed

            1. Added `AgentScreenChannel` to own the pipes.
            2. Detached the harness on **disconnect**.

            ```kotlin
            val channel = AgentScreenChannel(ssh, session)
            channel.attach()
            ```

            - Reconnect re-attaches; it never restarts the turn
            - Delete is the only path that kills it

            > Note: the port file stays in the 0600 session directory.

            See the [protocol docs](https://opencode.ai/docs/api).
        """.trimIndent()
        val kinds = Markdown.blocks(answer).map { block ->
            when (block) {
                is MarkdownBlock.Heading -> "heading${block.level}"
                is MarkdownBlock.Paragraph -> "paragraph"
                is MarkdownBlock.Code -> "code:${block.language}"
                is MarkdownBlock.Quote -> "quote"
                is MarkdownBlock.ListBlock -> "list${if (block.ordered) ":ordered" else ""}"
                is MarkdownBlock.Table -> "table${block.header.size}x${block.rows.size}"
                MarkdownBlock.Rule -> "rule"
            }
        }
        assertEquals(
            listOf("heading2", "list:ordered", "code:kotlin", "list", "quote", "paragraph"),
            kinds,
        )
        // The words survive; only the markers are consumed.
        val heading = Markdown.blocks(answer).filterIsInstance<MarkdownBlock.Heading>().single()
        assertEquals("What I changed", heading.text)
        val last = Markdown.inline(Markdown.blocks(answer).filterIsInstance<MarkdownBlock.Paragraph>().single().text)
        val linkSegment = last.first { it.link != null }
        assertEquals("protocol docs", linkSegment.text)
        assertEquals("https://opencode.ai/docs/api", linkSegment.link)
    }

    @Test
    fun `block parsing never loses text`() {
        val source = """
            # Plan

            - run tests
            - push

            ```sh
            make gate
            ```

            > note
            ---
            trailing paragraph
        """.trimIndent()
        val blocks = Markdown.blocks(source)
        val rendered = blocks.joinToString(separator = "") { block ->
            when (block) {
                is MarkdownBlock.Heading -> block.text
                is MarkdownBlock.Paragraph -> block.text
                is MarkdownBlock.Code -> block.text
                is MarkdownBlock.Quote -> block.text
                is MarkdownBlock.ListBlock -> block.items.joinToString("") { it.text }
                is MarkdownBlock.Table ->
                    (block.header + block.rows.flatten()).joinToString("")
                MarkdownBlock.Rule -> ""
            }
        }
        source.split('\n').filter { it.isNotBlank() && !it.startsWith("#") && it != "---" &&
            !it.startsWith("- ") && !it.startsWith(">") && !it.startsWith("```")
        }.forEach { line -> assertTrue(rendered.contains(line.trim()), "missing: $line") }
        assertTrue(rendered.contains("Plan"))
        assertTrue(rendered.contains("run tests"))
        assertTrue(rendered.contains("make gate"))
        assertTrue(rendered.contains("note"))
        assertTrue(rendered.contains("trailing paragraph"))
        assertNull(blocks.filterIsInstance<MarkdownBlock.Paragraph>().firstOrNull { it.text.contains("```") })
    }

    @Test
    fun `deeply nested links do not overflow the stack`() {
        // A harness can emit tens of thousands of nested brackets inside one
        // message. The inline parser recurses per level, and a StackOverflowError
        // would take the UI down, so the depth is capped and the rest is text.
        val depth = 5_000
        val text = "[".repeat(depth) + "x" + "]".repeat(depth) + "(https://example.com)"
        val blocks = Markdown.blocks(text)
        assertTrue(blocks.isNotEmpty())
        val inline = Markdown.inline(text)
        assertTrue(inline.isNotEmpty())
        assertTrue(inline.joinToString("") { it.text }.contains("x"))
    }

    @Test
    fun `a long paragraph without links is parsed in one pass`() {
        // The URL matcher used to run at every character, which is quadratic on a
        // long message. This only has to finish quickly; correctness is the
        // ordinary-text test above.
        val text = "a".repeat(120_000)
        val inline = Markdown.inline(text)
        assertEquals(1, inline.size)
        assertEquals(text, inline.single().text)
    }
}
