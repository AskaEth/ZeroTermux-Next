package dev.zerotermux.terminal

import androidx.compose.ui.graphics.Color
import org.connectbot.terminal.SemanticSegment
import org.connectbot.terminal.SemanticType
import org.connectbot.terminal.TerminalLine
import org.connectbot.terminal.reflowScrollback
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Scrollback rewrapping from upstream/patches/termlib/06-reflow-scrollback.patch. Before it,
 * rows that had gone to scrollback kept their old width and a narrower terminal drew only
 * their first columns: pinch zoom on `apt list` output cut a rectangle off the right side
 * of history.
 */
class TermlibScrollbackReflowTest {
    private val fg = Color.White
    private val bg = Color.Black

    /** One row of [width] columns holding [text]; '#' stands for a wide character. */
    private fun row(text: String, width: Int, softWrapped: Boolean = false): TerminalLine {
        val cells = ArrayList<TerminalLine.Cell>()
        for (ch in text) {
            if (ch == '#') {
                cells += TerminalLine.Cell('中', fgColor = fg, bgColor = bg, width = 2)
            } else {
                cells += TerminalLine.Cell(ch, fgColor = fg, bgColor = bg)
            }
        }
        val used = cells.sumOf { it.width }
        repeat(width - used) { cells += TerminalLine.Cell(' ', fgColor = fg, bgColor = bg) }
        return TerminalLine(row = -1, cells = cells, softWrapped = softWrapped)
    }

    // Padding cells hold NUL, which libvterm reads back as an empty cell.
    private fun texts(lines: List<TerminalLine>) = lines.map { it.text.replace('\u0000', ' ').trimEnd() }

    @Test
    fun narrowerHistoryWrapsInsteadOfCuttingTheRightSide() {
        val history = listOf(
            row("bash/stable,now 5.2.37-2+b10 arm64 [installed", 45),
            row("]", 45),
        )
        val result = checkNotNull(reflowScrollback(history, 24, fg, bg))
        assertEquals(
            listOf("bash/stable,now 5.2.37-2", "+b10 arm64 [installed", "]"),
            texts(result.lines),
        )
        assertTrue(result.lines[0].softWrapped)
        assertFalse(result.lines[1].softWrapped)
        assertTrue(result.lines.all { it.cells.size == 24 })
        assertArrayEquals(intArrayOf(0, 2), result.rowMap)
    }

    @Test
    fun softWrappedRowsJoinAndRewrapAtTheWiderWidth() {
        val history = listOf(
            row("ca-certificates/stable,s", 24, softWrapped = true),
            row("table-security,now 20250", 24, softWrapped = true),
            row("419 all", 24),
        )
        val result = checkNotNull(reflowScrollback(history, 45, fg, bg))
        assertEquals(
            listOf("ca-certificates/stable,stable-security,now 20", "250419 all"),
            texts(result.lines),
        )
        assertArrayEquals(intArrayOf(0, 0, 1), result.rowMap)
    }

    @Test
    fun zoomingInAndOutRestoresTheOriginalRows() {
        val original = listOf(
            row("adduser/stable,now 3.152 all [installed]", 45),
            row("apt/stable,stable-security,now 3.0.4 arm64 [i", 45, softWrapped = true),
            row("nstalled]", 45),
        )
        val narrow = checkNotNull(reflowScrollback(original, 17, fg, bg)).lines
        assertTrue(narrow.none { line -> line.cells.size != 17 })
        val back = checkNotNull(reflowScrollback(narrow, 45, fg, bg)).lines
        assertEquals(texts(original), texts(back))
        assertEquals(original.map { it.softWrapped }, back.map { it.softWrapped })
    }

    @Test
    fun wideCharactersAreNeverSplitAcrossRows() {
        val history = listOf(row("ab#cd", 10))
        val result = checkNotNull(reflowScrollback(history, 3, fg, bg))
        assertEquals(listOf("ab", "中c", "d"), texts(result.lines))
        assertEquals(2, result.lines[1].cells.width(0))
    }

    @Test
    fun historyAlreadyAtTheWidthIsLeftAlone() {
        val history = listOf(row("one", 10), row("two", 10, softWrapped = true), row("three", 10))
        assertNull(reflowScrollback(history, 10, fg, bg))
    }

    @Test
    fun aLastRowContinuingOnScreenKeepsItsWrapAndBlanks() {
        val history = listOf(row("prompt\$ echo  ", 14, softWrapped = true))
        val result = checkNotNull(reflowScrollback(history, 7, fg, bg))
        assertEquals(listOf("prompt\$", " echo"), texts(result.lines))
        assertTrue(result.lines.last().softWrapped)
        assertEquals(7, result.lines.last().cells.size)
    }

    @Test
    fun paddingOfALineSplitAtTheScreenEdgeIsNotJoinedAsText() {
        // The history half of a line that continues on screen ends in a padded partial row.
        val first = checkNotNull(reflowScrollback(listOf(row("prompt\$ echo  ", 14, softWrapped = true)), 10, fg, bg)).lines
        assertEquals(listOf("prompt\$ ec", "ho"), texts(first))
        // Its screen half is pushed later, continuing it.
        val history = first + row("rest", 10)
        val result = checkNotNull(reflowScrollback(history, 20, fg, bg))
        assertEquals(listOf("prompt\$ echo  rest"), texts(result.lines))
    }

    @Test
    fun blankLinesStayOneRow() {
        val history = listOf(row("", 30), row("x", 30))
        val result = checkNotNull(reflowScrollback(history, 10, fg, bg))
        assertEquals(listOf("", "x"), texts(result.lines))
    }

    @Test
    fun semanticSegmentsFollowTheirText() {
        val prompt = row("user@host:~\$ apt list --installed", 40)
            .copy(semanticSegments = listOf(SemanticSegment(0, 13, SemanticType.PROMPT)))
        val result = checkNotNull(reflowScrollback(listOf(prompt), 10, fg, bg))
        assertEquals(listOf(SemanticSegment(0, 10, SemanticType.PROMPT)), result.lines[0].semanticSegments)
        assertEquals(listOf(SemanticSegment(0, 3, SemanticType.PROMPT)), result.lines[1].semanticSegments)
        assertTrue(result.lines[2].semanticSegments.isEmpty())
    }
}
