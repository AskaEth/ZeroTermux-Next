package dev.zerotermux.terminal

import android.os.HandlerThread
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory
import org.connectbot.terminal.TerminalMouseMode
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Check for the termlib mouse JNI added by
 * upstream/patches/termlib/01-mouse-and-modes-jni.patch: libvterm mouse
 * reporting for every tracking mode and the terminal mode state getters,
 * run by [NativeChecksInstrumentation].
 */
object TermlibMouseCheck {

    fun run() {
        // The emulator posts onKeyboardInput chunks to the looper it is given; a private
        // HandlerThread keeps that deterministic without needing an Activity.
        val thread = HandlerThread("termlib-mouse-check").apply { start() }
        val received = CopyOnWriteArrayList<String>()
        val emulator = TerminalEmulatorFactory.create(
            looper = thread.looper,
            initialRows = ROWS,
            initialCols = COLS,
            onKeyboardInput = { data -> received.add(String(data, Charsets.ISO_8859_1)) },
        )
        try {
            checkMouseReporting(emulator, received)
            checkAlternateScreen(emulator)
        } finally {
            emulator.close()
            thread.quitSafely()
        }
    }

    private fun checkMouseReporting(emulator: TerminalEmulator, received: CopyOnWriteArrayList<String>) {
        fun output(): String = received.joinToString("")
        fun awaitContains(expected: String) {
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                if (expected in output()) return
                Thread.sleep(POLL_MS)
            }
            throw AssertionError("timed out waiting for $expected in terminal output: ${output()}")
        }
        fun outputSize() = output().length

        check(emulator.mouseMode == TerminalMouseMode.NONE) {
            "mouseMode is ${emulator.mouseMode} before any DECSET"
        }

        // SGR mouse mode (1006) plus button-event tracking (1000).
        emulator.writeInput("\u001B[?1000h\u001B[?1006h".toByteArray())
        check(emulator.mouseMode == TerminalMouseMode.CLICK) {
            "mouseMode is ${emulator.mouseMode} after DECSET 1000"
        }

        // Motion alone is not reported in CLICK mode, but it still positions the pointer.
        check(!emulator.dispatchMouseMove(MOVE_ROW, MOVE_COL)) {
            "mouse move reported output while only button events are tracked"
        }
        Thread.sleep(POLL_MS * 2)

        // SGR coordinates are 1-based and sent column;row: move to (row 5, col 10) reports at 11;6.
        check(emulator.dispatchMouseButton(1, true)) { "left press produced no report" }
        awaitContains("\u001B[<0;11;6M")
        check(emulator.dispatchMouseButton(1, false)) { "left release produced no report" }
        awaitContains("\u001B[<0;11;6m")
        check(emulator.dispatchMouseButton(4, true)) { "wheel up produced no report" }
        awaitContains("\u001B[<64;11;6M")
        check(emulator.dispatchMouseButton(5, true)) { "wheel down produced no report" }
        awaitContains("\u001B[<65;11;6M")

        // DECSET 1002 reports drags: a press followed by motion emits a motion report.
        emulator.writeInput("\u001B[?1002h".toByteArray())
        check(emulator.mouseMode == TerminalMouseMode.DRAG) {
            "mouseMode is ${emulator.mouseMode} after DECSET 1002"
        }
        check(emulator.dispatchMouseButton(1, true)) { "drag press produced no report" }
        awaitContains("\u001B[<0;11;6M")
        check(emulator.dispatchMouseMove(DRAG_ROW, DRAG_COL)) { "drag motion produced no report" }
        awaitContains("\u001B[<32;13;7M")
        // The pointer did not move, so the repeat event is dropped by libvterm itself.
        check(!emulator.dispatchMouseMove(DRAG_ROW, DRAG_COL)) {
            "unchanged mouse position produced a report"
        }
        check(emulator.dispatchMouseButton(1, false)) { "drag release produced no report" }
        awaitContains("\u001B[<0;13;7m")

        // DECSET 1003 reports all motion, even without a pressed button.
        emulator.writeInput("\u001B[?1003h".toByteArray())
        check(emulator.mouseMode == TerminalMouseMode.MOVE) {
            "mouseMode is ${emulator.mouseMode} after DECSET 1003"
        }
        check(emulator.dispatchMouseMove(MOVE_ROW2, MOVE_COL2)) { "free motion produced no report" }
        awaitContains("\u001B[<35;15;8M")
        check(emulator.dispatchMouseButton(3, true)) { "right press produced no report" }
        awaitContains("\u001B[<2;15;8M")
        check(emulator.dispatchMouseButton(3, false)) { "right release produced no report" }
        awaitContains("\u001B[<2;15;8m")

        // DECRST drops reporting entirely: dispatches return false and emit nothing.
        emulator.writeInput("\u001B[?1003l".toByteArray())
        check(emulator.mouseMode == TerminalMouseMode.NONE) {
            "mouseMode is ${emulator.mouseMode} after DECRST 1003"
        }
        val quiet = outputSize()
        check(!emulator.dispatchMouseButton(1, true)) { "button press reported with mouse mode off" }
        check(!emulator.dispatchMouseMove(9, 18)) { "mouse move reported with mouse mode off" }
        Thread.sleep(POLL_MS * 2)
        check(outputSize() == quiet) { "mouse events emitted output with mouse mode off" }
    }

    private fun checkAlternateScreen(emulator: TerminalEmulator) {
        check(!emulator.isAlternateScreen) { "isAlternateScreen before DECSET 1049" }
        emulator.writeInput("\u001B[?1049h".toByteArray())
        check(emulator.isAlternateScreen) { "isAlternateScreen after DECSET 1049" }
        emulator.writeInput("\u001B[?1049l".toByteArray())
        check(!emulator.isAlternateScreen) { "isAlternateScreen after DECRST 1049" }
    }

    private const val ROWS = 24
    private const val COLS = 80
    private const val MOVE_ROW = 5
    private const val MOVE_COL = 10
    private const val DRAG_ROW = 6
    private const val DRAG_COL = 12
    private const val MOVE_ROW2 = 7
    private const val MOVE_COL2 = 14
    private const val TIMEOUT_MS = 5_000L
    private const val POLL_MS = 50L
}
