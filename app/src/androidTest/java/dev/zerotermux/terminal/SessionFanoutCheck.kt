package dev.zerotermux.terminal

import android.os.HandlerThread
import androidx.compose.ui.graphics.toArgb
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.terminal.data.PtyProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory
import org.connectbot.terminal.TerminalEmulatorImpl
import org.connectbot.terminal.TerminalSnapshot

/**
 * Instrumented check for the session fan-out, run by [NativeChecksInstrumentation]:
 *
 * 1. A byte stream published through a [SessionFanout] — split at hostile boundaries —
 *    must let a late observer rebuild a termlib screen identical to an emulator that saw
 *    the whole stream, colors, cursor and alternate screen included.
 * 2. A real [PtyProcess] must feed an observer's snapshot and live stream, take observer
 *    writes, report its size and end the observer with the session.
 */
object SessionFanoutCheck {

    fun run() {
        checkSnapshotRestore()
        checkPtySession()
        checkWebViewport()
    }

    // region snapshot + live through a real emulator -------------------------

    /** The fan-out under test, wired exactly like the real transports wire theirs. */
    private class ScriptedObservable : ObservableTransport {
        private val fanout = SessionFanout(this)
        private val outputChannel = Channel<ByteArray>(Channel.UNLIMITED)
        override val output: Flow<ByteArray> = outputChannel.receiveAsFlow()
        override val exitStatus = MutableStateFlow<Int?>(null)

        override suspend fun write(bytes: ByteArray) = Unit
        override fun resize(size: TerminalSize) {
            fanout.resize(size)
        }
        override fun close() {
            outputChannel.close()
            fanout.end()
        }

        fun emit(bytes: ByteArray) {
            fanout.publish(bytes)
            outputChannel.trySend(bytes)
        }

        override fun attachObserver(): SessionObserver = fanout.attach()
        override val observers: List<SessionObserver> get() = fanout.observers
        override var orderedWriter: (suspend (ByteArray) -> Unit)?
            get() = fanout.orderedWriter
            set(value) {
                fanout.orderedWriter = value
            }
    }

    private fun checkSnapshotRestore() = runBlocking {
        val stream = buildString {
            append("session fanout check\r\n")
            append("\u001b[31mred\u001b[0m and \u001b[1;34mbold blue\u001b[0m\r\n")
            append("\u001b[2J\u001b[H")
            repeat(40) { append("history line $it\r\n") }
            append("\u001b]2;observer title\u0007")
            append("\u001b[5;10Hcursor marker")
            append("\u001b[?1049h")
            append("\u001b[2J\u001b[H")
            append("\u001b[32malternate screen 界 body\u001b[0m\r\n")
            append("\u001b[?1049l")
            append("\u001bc") // RIS: the journal may now drop everything before this point
            append("after reset\r\n")
            append("\u001b[33mrecolored\u001b[0m\r\n")
        }.toByteArray(Charsets.UTF_8)

        // Publish in chunks that split escape sequences and the 界 character — the
        // journal entries then start mid-sequence and the snapshot must still line up.
        val transport = ScriptedObservable()
        var offset = 0
        val mid = stream.size / 2
        while (offset < mid) {
            val n = minOf(7, mid - offset)
            transport.emit(stream.copyOfRange(offset, offset + n))
            offset += n
        }
        val observer = transport.attachObserver()
        while (offset < stream.size) {
            val n = minOf(11, stream.size - offset)
            transport.emit(stream.copyOfRange(offset, offset + n))
            offset += n
        }
        transport.close()

        // Collect the observer's live tail; the channel already holds every byte.
        val live = mutableListOf<ByteArray>()
        runBlocking {
            withTimeout(10_000) {
                observer.output.collect { live += it }
            }
        }
        check(observer.endReason.value == SessionObserverEnd.SessionEnded) {
            "observer did not see the session end: ${observer.endReason.value}"
        }

        val thread = HandlerThread("fanout-check").apply { start() }
        try {
            // getLooper() is null until the thread's run() prepares it; an emulator
            // built on a null looper never sees damage callbacks and stays empty.
            while (thread.looper == null) Thread.sleep(5)
            val reference = newEmulator(thread)
            val replayed = newEmulator(thread)
            try {
                reference.writeInput(stream)
                replayed.writeInput(observer.snapshot)
                live.forEach { replayed.writeInput(it) }

                val expected = awaitStable(reference)
                val actual = awaitStable(replayed)
                // An emulator that never processed input keeps the empty(0,0)
                // snapshot; comparing two of those would pass vacuously.
                check(expected.lines.isNotEmpty() && actual.lines.isNotEmpty()) {
                    "emulator snapshots are empty — input never reached the emulators"
                }
                val want = signature(expected)
                val got = signature(actual)
                check(want == got) {
                    "observer screen diverged from the session's:\n--- reference ---\n$want\n--- observer ---\n$got"
                }
            } finally {
                reference.close()
                replayed.close()
            }
        } finally {
            thread.quitSafely()
        }
    }

    private fun newEmulator(thread: HandlerThread): TerminalEmulator =
        TerminalEmulatorFactory.create(
            looper = thread.looper,
            initialRows = ROWS,
            initialCols = COLS,
        )

    /** Waits until the emulator's snapshot stops changing — all posted input was processed. */
    private fun awaitStable(emulator: TerminalEmulator): TerminalSnapshot {
        val impl = emulator as TerminalEmulatorImpl
        val deadline = System.currentTimeMillis() + 10_000
        var last = -1L
        var stable = 0
        while (System.currentTimeMillis() < deadline) {
            val snap = impl.snapshot.value
            if (snap.sequenceNumber == last) {
                if (++stable >= 3) return snap
            } else {
                stable = 0
                last = snap.sequenceNumber
            }
            Thread.sleep(50)
        }
        return impl.snapshot.value
    }

    /**
     * A stable text of everything that must match: scrollback and screen cells with their
     * colors and attributes, plus cursor and mode state. Two emulators fed the same logical
     * stream — one direct, one through snapshot+live — must produce the same signature.
     */
    private fun signature(snapshot: TerminalSnapshot): String = buildString {
        append("rows=${snapshot.rows} cols=${snapshot.cols}")
        append(" cursor=${snapshot.cursorRow},${snapshot.cursorCol}")
        append(" visible=${snapshot.cursorVisible} shape=${snapshot.cursorShape}")
        append(" alt=${snapshot.alternateScreen} scrollback=${snapshot.scrollback.size}\n")
        for (line in snapshot.scrollback + snapshot.lines) {
            val cells = line.cells
            append("L")
            for (col in 0 until cells.size) {
                append(cells.charAt(col))
                append('/')
                append(cells.foreground(col).toArgb().toString(16))
                append(',')
                append(cells.background(col).toArgb().toString(16))
                append(',')
                append(cells.flags(col))
                append(';')
            }
            append('\n')
        }
    }

    // endregion

    // region a real pty session ----------------------------------------------

    private fun checkPtySession() = runBlocking {
        val spec = LaunchSpec(
            executable = "/system/bin/sh",
            arguments = listOf("-c", "cat"),
            environment = mapOf("TERM" to "xterm-256color"),
            workingDirectory = "/",
        )
        val transport = PtyProcess.start(spec, TerminalSize(columns = 80, rows = 24))
        val observer = transport.attachObserver()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val live = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val job = scope.launch { observer.output.collect { live += it } }
        try {
            // cat echoes whatever the observer types back — proof input reaches the pty.
            observer.write("FANOUT-PING\n".toByteArray(Charsets.UTF_8))
            withTimeout(10_000) {
                while (live.none { String(it, Charsets.UTF_8).contains("FANOUT-PING") }) delay(25)
            }

            val size = TerminalSize(columns = 100, rows = 40, widthPixels = 800, heightPixels = 600)
            transport.resize(size)
            awaitValue(10_000) { observer.sessionSize.value == size }

            // Close while still collecting: the session end must reach the observer
            // as SessionEnded — cancelling the collector first would detach it instead.
            transport.close()
            withTimeout(10_000) { transport.exitStatus.first { it != null } }
            withTimeout(10_000) { job.join() }
        } finally {
            job.cancel()
            scope.cancel()
        }
        check(observer.endReason.value == SessionObserverEnd.SessionEnded) {
            "pty observer missed the session end: ${observer.endReason.value}"
        }
    }

    /** Ask the program itself, so an updated size flow alone cannot make the check pass. */
    private fun checkWebViewport() = runBlocking {
        val spec = LaunchSpec(
            executable = "/system/bin/sh",
            arguments = listOf("-c", "while read tag; do echo \"\$tag \$(stty size)\"; done"),
            environment = mapOf("TERM" to "xterm-256color"),
            workingDirectory = "/",
        )
        val phone = TerminalSize(40, 26, 720, 936)
        val pty = PtyProcess.start(spec, phone)
        val client = pty.attachObserver()
        val other = pty.attachObserver()
        val live = StringBuffer()
        val job = launch { client.output.collect { live.append(it.toString(Charsets.US_ASCII)) } }
        suspend fun expect(tag: String, size: TerminalSize) {
            client.write("$tag\n".toByteArray())
            awaitValue(10_000) {
                live.toString().lineSequence().any { it == "$tag ${size.rows} ${size.columns}" }
            }
        }
        try {
            val initialGen = (client.fitAvailability.first() as FitAvailability.Available).generation
            val visible = pty.viewports.showLocal()
            pty.resize(phone)
            val wide = TerminalSize(120, 42)
            client.resize(wide, fit = true, fitGeneration = initialGen)
            expect("phone", phone)
            visible.close()
            val firstGen = (client.fitAvailability.first() as FitAvailability.Available).generation
            check(firstGen > initialGen) { "fit generation did not advance: $initialGen -> $firstGen" }
            client.resize(wide, fit = true, fitGeneration = initialGen)
            expect("stale_initial", phone)
            client.resize(wide)
            expect("waiting", phone)
            client.resize(wide, fit = true, fitGeneration = firstGen)
            expect("browser", wide)
            for ((i, size) in listOf(
                TerminalSize(1, 1), TerminalSize(1000, 1), TerminalSize(2, 1000), TerminalSize(82, 30),
            ).withIndex()) {
                client.resize(size)
                expect("window$i", size)
            }
            val narrow = TerminalSize(12, 88)
            other.resize(narrow, fit = true, fitGeneration = firstGen)
            client.resize(wide)
            expect("second", narrow)
            other.close()
            expect("disconnected", phone)
            client.resize(wide, fit = true, fitGeneration = firstGen)
            pty.viewports.showLocal().use { expect("back", phone) }
            val secondGen = (client.fitAvailability.first() as FitAvailability.Available).generation
            check(secondGen > firstGen) { "fit generation did not advance: $firstGen -> $secondGen" }
            client.resize(wide, fit = true, fitGeneration = firstGen)
            expect("stale_after_return", phone)
            client.resize(wide)
            expect("unclicked", phone)
            client.resize(wide, fit = true, fitGeneration = secondGen)
            expect("new_generation", wide)
        } finally {
            job.cancel()
            other.close()
            client.close()
            pty.close()
        }
    }

    private suspend fun awaitValue(timeoutMs: Long, ready: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!ready()) delay(25)
        }
    }

    // endregion

    private const val ROWS = 24
    private const val COLS = 80
}
