package dev.zerotermux.terminal

import androidx.compose.ui.graphics.Color
import org.connectbot.terminal.ScrollbackHistory
import org.connectbot.terminal.TerminalLine
import org.connectbot.terminal.TerminalScreenState
import org.connectbot.terminal.TerminalSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Scroll-lock behavior added by upstream/patches/termlib/18-auto-scroll-state.patch:
 * - Default (`freezeAtBottom = false`) preserves legacy ConnectBot behavior: a view
 *   at the bottom stays at the bottom, and a manually scrolled-up view stays at
 *   its content on new output or cursor blink.
 * - Scroll-lock (`freezeAtBottom = true`) freezes the viewport even when starting
 *   at the bottom (`scrollbackPosition == 0`), including when a bounded
 *   [ScrollbackHistory] is full and evicts old lines.
 */
class TermlibAutoScrollTest {

    private fun line(row: Int, text: String, cols: Int = 12): TerminalLine =
        TerminalLine(
            row = row,
            cells = text.padEnd(cols).map { ch ->
                TerminalLine.Cell(char = ch, fgColor = Color.White, bgColor = Color.Black)
            },
        )

    private fun snapshot(
        scrollback: List<TerminalLine>,
        screenLines: List<TerminalLine> = List(3) { line(it, "scr-$it") },
        seq: Long = 0L,
        scrollbackTotalPushed: Long = 0L,
    ): TerminalSnapshot = TerminalSnapshot.empty(rows = screenLines.size, cols = 12).copy(
        lines = screenLines,
        scrollback = scrollback,
        sequenceNumber = seq,
        scrollbackTotalPushed = scrollbackTotalPushed,
    )

    private fun emptyLines(count: Int, prefix: String = "sb"): List<TerminalLine> =
        List(count) { line(-(it + 1), "$prefix-$it") }

    @Test
    fun `default policy keeps bottom at bottom and preserves scrolled-up position`() {
        val state = TerminalScreenState(snapshot(emptyLines(3))) { false }
        assertEquals(0, state.scrollbackPosition)

        // At bottom: new output keeps position at 0.
        state.updateSnapshot(snapshot(emptyLines(5), seq = 1))
        assertEquals(0, state.scrollbackPosition)

        // Manually scrolled up: cursor blink / in-place redraw (delta = 0) and new output
        // must NOT snap the view back to the bottom.
        state.scrollBy(2)
        assertEquals(2, state.scrollbackPosition)

        state.updateSnapshot(snapshot(emptyLines(5), seq = 2))
        assertEquals(2, state.scrollbackPosition)

        state.updateSnapshot(snapshot(emptyLines(7), seq = 3))
        assertEquals(4, state.scrollbackPosition)
    }

    @Test
    fun `freeze at bottom holds viewport even when starting at position zero`() {
        val state = TerminalScreenState(
            snapshot(
                scrollback = emptyLines(2),
                screenLines = listOf(line(0, "kept-0"), line(1, "kept-1"), line(2, "kept-2")),
            ),
        ) { true }
        assertEquals(0, state.scrollbackPosition)

        // In-place update / cursor blink (delta = 0) does not shift from 0.
        state.updateSnapshot(
            snapshot(
                scrollback = emptyLines(2),
                screenLines = listOf(line(0, "kept-0"), line(1, "kept-1"), line(2, "kept-2")),
                seq = 1,
            ),
        )
        assertEquals(0, state.scrollbackPosition)

        // New output pushes 3 lines into scrollback: position shifts from 0 to 3.
        state.updateSnapshot(
            snapshot(
                scrollback = emptyLines(2) + listOf(line(-3, "kept-0"), line(-4, "kept-1"), line(-5, "kept-2")),
                screenLines = listOf(line(0, "new-0"), line(1, "new-1"), line(2, "new-2")),
                seq = 2,
            ),
        )
        assertEquals(3, state.scrollbackPosition)
        assertEquals("kept-0", state.getVisibleLine(0).text.trimEnd())

        // Subsequent output continues to keep the frozen viewport steady.
        state.updateSnapshot(
            snapshot(
                scrollback = emptyLines(2) + listOf(
                    line(-3, "kept-0"),
                    line(-4, "kept-1"),
                    line(-5, "kept-2"),
                    line(-6, "new-0"),
                    line(-7, "new-1"),
                ),
                screenLines = listOf(line(0, "new-2"), line(1, "new-3"), line(2, "new-4")),
                seq = 3,
            ),
        )
        assertEquals(5, state.scrollbackPosition)
        assertEquals("kept-0", state.getVisibleLine(0).text.trimEnd())
    }

    @Test
    fun `full bounded scrollback freezes at bottom and while scrolled up`() {
        // Counterexample check: if scrollbackTotalPushed stayed flat while size stayed at
        // the 4-line bound, delta would be 0 and bottom freeze would fail. Real
        // ScrollbackHistory increments totalPushed on every append even after eviction.
        val history = ScrollbackHistory(limit = 4)
        for (i in 1..4) history.append(line(-i, "hist-$i"))
        assertEquals(4, history.snapshot().size)
        assertEquals(4L, history.totalPushed)

        val state = TerminalScreenState(
            snapshot(
                scrollback = history.snapshot(),
                screenLines = listOf(line(0, "lock-0"), line(1, "lock-1"), line(2, "lock-2")),
                scrollbackTotalPushed = history.totalPushed,
            ),
        ) { true }

        // Append 2 more lines: oldest 2 lines are evicted so size remains 4,
        // while totalPushed advances from 4 to 6.
        history.append(line(-5, "lock-0"))
        history.append(line(-6, "lock-1"))
        assertEquals(4, history.snapshot().size)
        assertEquals(6L, history.totalPushed)

        state.updateSnapshot(
            snapshot(
                scrollback = history.snapshot(),
                screenLines = listOf(line(0, "lock-2"), line(1, "after-1"), line(2, "after-2")),
                seq = 1,
                scrollbackTotalPushed = history.totalPushed,
            ),
        )
        assertEquals(2, state.scrollbackPosition)
        assertEquals("lock-0", state.getVisibleLine(0).text.trimEnd())

        // Another 3 lines appended to full history: 2 + 3 = 5, clamped to limit 4.
        history.append(line(-7, "lock-2"))
        history.append(line(-8, "after-1"))
        history.append(line(-9, "after-2"))
        state.updateSnapshot(
            snapshot(
                scrollback = history.snapshot(),
                screenLines = listOf(line(0, "after-3"), line(1, "after-4"), line(2, "after-5")),
                seq = 2,
                scrollbackTotalPushed = history.totalPushed,
            ),
        )
        assertEquals(4, state.scrollbackPosition)
    }

    @Test
    fun `toggling freeze off returns to bottom and restores default behavior`() {
        var freeze = true
        val state = TerminalScreenState(snapshot(emptyLines(3))) { freeze }

        state.updateSnapshot(snapshot(emptyLines(6), seq = 1))
        assertEquals(3, state.scrollbackPosition)

        // Turning autoScrollDisabled from true -> false jumps back to the bottom.
        freeze = false
        state.scrollToBottom()
        assertTrue(state.isAtBottom())

        // Subsequent output at the bottom stays at the bottom.
        state.updateSnapshot(snapshot(emptyLines(8), seq = 2))
        assertEquals(0, state.scrollbackPosition)

        // Manual scroll-up afterwards is preserved.
        state.scrollBy(2)
        state.updateSnapshot(snapshot(emptyLines(10), seq = 3))
        assertEquals(4, state.scrollbackPosition)
    }

    @Test
    fun `shrinking scrollback clamps preserved position and clear resets to zero`() {
        val history = ScrollbackHistory(limit = 5)
        for (i in 1..5) history.append(line(-i, "hist-$i"))

        val state = TerminalScreenState(
            snapshot(
                scrollback = history.snapshot(),
                scrollbackTotalPushed = history.totalPushed,
            ),
        ) { true }
        state.scrollToTop()
        assertEquals(5, state.scrollbackPosition)

        // Pop 3 lines back to screen (e.g. resize taller): position follows delta -3 -> 2.
        repeat(3) { history.removeLast() }
        state.updateSnapshot(
            snapshot(
                scrollback = history.snapshot(),
                seq = 1,
                scrollbackTotalPushed = history.totalPushed,
            ),
        )
        assertEquals(2, state.scrollbackPosition)

        // Clearing history resets position to 0.
        history.clear()
        state.updateSnapshot(
            snapshot(
                scrollback = history.snapshot(),
                seq = 2,
                scrollbackTotalPushed = history.totalPushed,
            ),
        )
        assertEquals(0, state.scrollbackPosition)
    }
}
