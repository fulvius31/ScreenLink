package com.sangiorgisrl.screenlink.terminal.emulator

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The row's cell model: how java chars pack into display columns.
 *
 * [TerminalRow] stores cells as a packed run of chars rather than one char per column,
 * because a column can hold a surrogate pair, a wide character spanning two columns, or a
 * base character plus combining marks. Every rule here - where a column starts, what a
 * wide character swallows, the flood cap on combining marks - is what keeps the renderer's
 * column arithmetic and the stored text in sync. Get one wrong and the terminal drifts
 * out of alignment with the cursor.
 */
class TerminalRowTest {

    private val han = 0x6F22 // 漢, two cells
    private val combiningAcute = 0x0301 // zero-width combining mark
    private val cyclone = 0x1F300 // 🌀, two cells, one surrogate pair

    @Test
    fun `a fresh row is all blanks and claims every column as used`() {
        val row = TerminalRow(10, 0L)

        assertTrue(row.isBlank())
        assertEquals(10, row.spaceUsed)
        // Spare capacity for inserts: 1.5x the column count.
        assertEquals(15, row.text.size)
        assertFalse(row.hasNonOneWidthOrSurrogateChars)
    }

    @Test
    fun `writing single-width chars keeps the fast path and the column-to-char identity`() {
        val row = TerminalRow(10, 0L)

        row.setChar(0, 'a'.code, 0L)
        row.setChar(4, 'z'.code, 0L)

        assertEquals('a', row.text[0])
        assertEquals('z', row.text[4])
        assertEquals(10, row.spaceUsed, "overwriting a blank cell must not grow the row")
        assertFalse(row.hasNonOneWidthOrSurrogateChars)
    }

    @Test
    fun `styles are indexed by display column`() {
        val row = TerminalRow(10, 0L)

        row.setChar(3, 'a'.code, 77L)

        assertEquals(77L, row.getStyle(3))
        assertEquals(0L, row.getStyle(2))
    }

    @Test
    fun `a wide char swallows the column after it`() {
        val row = TerminalRow(10, 0L)

        row.setChar(0, han, 0L)

        assertTrue(row.hasNonOneWidthOrSurrogateChars)
        assertEquals(han.toChar(), row.text[0])
        assertEquals(9, row.spaceUsed, "the swallowed cell's char is freed")
        assertEquals(0, row.findStartOfColumn(0))
        assertEquals(0, row.findStartOfColumn(1), "column 1 is the wide char's right half")
        assertEquals(1, row.findStartOfColumn(2))
    }

    @Test
    fun `a wide char in the last column is refused`() {
        val row = TerminalRow(10, 0L)

        assertThrows(IllegalArgumentException::class.java) {
            row.setChar(9, han, 0L)
        }
    }

    @Test
    fun `narrowing a wide char leaves an explicit blank in the freed half`() {
        val row = TerminalRow(10, 0L)
        row.setChar(0, han, 0L)

        row.setChar(0, 'x'.code, 0L)

        assertEquals('x', row.text[0])
        assertEquals(' ', row.text[1], "the freed second half becomes an explicit blank")
        // Back to ten single-width chars for ten columns; the blank is now a real cell.
        assertEquals(10, row.spaceUsed)
        assertEquals(1, row.findStartOfColumn(1))
    }

    @Test
    fun `a combining mark joins the column it was written to`() {
        val row = TerminalRow(10, 0L)
        row.setChar(0, 'e'.code, 0L)

        row.setChar(0, combiningAcute, 0L)

        assertEquals(11, row.spaceUsed, "the mark extends the column by one char")
        assertEquals('e', row.text[0])
        assertEquals(combiningAcute.toChar(), row.text[1])
        assertEquals(2, row.findStartOfColumn(1), "column 1 starts after the mark")
    }

    @Test
    fun `a combining mark written onto a wide char's right half attaches to the wide char`() {
        val row = TerminalRow(10, 0L)
        row.setChar(0, han, 0L)

        row.setChar(1, combiningAcute, 0L)

        assertEquals(han.toChar(), row.text[0], "the wide char is untouched")
        assertEquals(combiningAcute.toChar(), row.text[1], "the mark sits beside it, in the same column")
        assertEquals(10, row.spaceUsed)
    }

    @Test
    fun `a flood of combining marks on one column is capped`() {
        val row = TerminalRow(10, 0L)
        row.setChar(0, 'e'.code, 0L)

        repeat(20) { row.setChar(1, combiningAcute, 0L) }

        // Base char + 8 marks is the ceiling; further marks are dropped, not stored.
        assertEquals(18, row.spaceUsed, "10 blanks + 8 accepted marks")
        var marks = 0
        for (i in 0 until row.spaceUsed) if (row.text[i] == combiningAcute.toChar()) marks++
        assertEquals(8, marks)
    }

    @Test
    fun `a surrogate pair occupies two columns and is found as one char`() {
        val row = TerminalRow(10, 0L)

        row.setChar(0, cyclone, 0L)

        assertTrue(row.hasNonOneWidthOrSurrogateChars)
        // Two java chars for two columns: the swallow frees the next cell, the pair costs two.
        assertEquals(10, row.spaceUsed)
        assertEquals(0, row.findStartOfColumn(1), "column 1 is the emoji's right half")
        assertEquals(2, row.findStartOfColumn(2))
        // The pair is stored back to back: high surrogate then low.
        assertTrue(Character.isHighSurrogate(row.text[0]))
        assertTrue(Character.isLowSurrogate(row.text[1]))
    }

    @Test
    fun `clear restores blanks, the given style, and the fast path`() {
        val row = TerminalRow(10, 0L)
        row.setChar(0, han, 0L)
        row.setChar(1, 'x'.code, 5L)

        row.clear(9L)

        assertTrue(row.isBlank())
        assertEquals(10, row.spaceUsed)
        assertFalse(row.hasNonOneWidthOrSurrogateChars)
        for (column in 0 until 10) assertEquals(9L, row.getStyle(column))
    }

    @Test
    fun `isBlank sees through a wide char and trailing marks`() {
        val row = TerminalRow(10, 0L)
        assertTrue(row.isBlank())

        row.setChar(0, han, 0L)
        assertFalse(row.isBlank())

        row.clear(0L)
        assertTrue(row.isBlank())
    }

    @Test
    fun `copyInterval copies a plain range with its styles`() {
        val source = TerminalRow(11, 0L)
        "hello world".forEachIndexed { column, c -> source.setChar(column, c.code, column.toLong()) }
        val target = TerminalRow(10, 0L)

        target.copyInterval(source, sourceX1 = 0, sourceX2 = 5, destinationX = 0)

        assertArrayEquals("hello".toCharArray(), target.text.copyOfRange(0, 5))
        assertEquals(' ', target.text[5])
        for (column in 0 until 5) assertEquals(column.toLong(), target.getStyle(column))
    }

    @Test
    fun `copyInterval copies a range within the same row via a snapshot`() {
        val row = TerminalRow(10, 0L)
        "abcdef".forEachIndexed { column, c -> row.setChar(column, c.code, 0L) }

        row.copyInterval(row, sourceX1 = 0, sourceX2 = 3, destinationX = 3)

        assertArrayEquals("abcabc    ".toCharArray(), row.text.copyOfRange(0, 10))
    }

    @Test
    fun `copyInterval turns the tail half of a wide char into a blank and carries marks along`() {
        val source = TerminalRow(10, 0L)
        source.setChar(0, han, 0L)
        source.setChar(2, 'x'.code, 0L)
        val target = TerminalRow(10, 0L)

        target.copyInterval(source, sourceX1 = 1, sourceX2 = 5, destinationX = 0)

        assertEquals(' ', target.text[0], "starting mid-wide-char copies the half as a blank")
        assertEquals('x', target.text[1])
        assertTrue(target.hasNonOneWidthOrSurrogateChars, "the wide-char flag propagates")

        // Combining marks travel with their base column.
        val marked = TerminalRow(10, 0L)
        marked.setChar(0, 'e'.code, 0L)
        marked.setChar(0, combiningAcute, 0L)
        val copy = TerminalRow(10, 0L)

        copy.copyInterval(marked, sourceX1 = 0, sourceX2 = 1, destinationX = 0)

        assertEquals('e', copy.text[0])
        assertEquals(combiningAcute.toChar(), copy.text[1])
        assertEquals(11, copy.spaceUsed)
    }
}