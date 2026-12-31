package dev.zerotermux.terminal

import android.app.Instrumentation
import android.graphics.Rect
import android.os.HandlerThread
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.SessionStreamDirection
import dev.zerotermux.plugins.region.StreamBudgets
import dev.zerotermux.plugins.region.StreamRewrite
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import org.connectbot.terminal.ImageAsset
import org.connectbot.terminal.ImageBytes
import org.connectbot.terminal.ImageFrame
import org.connectbot.terminal.ImagePlacement
import org.connectbot.terminal.ImageSource
import org.connectbot.terminal.InlineImageStore
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory
import org.connectbot.terminal.TerminalEmulatorImpl
import org.connectbot.terminal.TerminalSnapshot
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Instrumented check for termlib scrollback limits across text and inline-image
 * history, run by [NativeChecksInstrumentation] with `-e check history`.
 *
 * Covers both [TerminalEmulatorFactory.create] (default 1000 and custom limits
 * 5000, 500, 0) and [TerminalRuntime]'s display emulator and `realEmulator`
 * (instantiated through the real `session.output@1` rewrite path).
 */
internal object TermlibHistoryCheck {

    private const val DEFAULT_LIMIT = 1000
    private val CUSTOM_LIMITS = listOf(5000, 500, 0)
    private val ALL_LIMITS = listOf(DEFAULT_LIMIT) + CUSTOM_LIMITS
    private const val IMAGE_ASSET_ID = 1L
    private const val ZERO_LIMIT_LINES = 50
    private const val EXTRA_LINES = 200
    private const val WAIT_REAL_EMULATOR_MS = 10_000L
    private const val WAIT_SNAPSHOT_MS = 20_000L
    private const val POLL_MS = 25L
    private var nextMarkerId = 0

    // Monotonic unique marker: termlib emits the first real snapshot with sequenceNumber 0
    // (post-increment from 0), matching the initial empty snapshot, so waiting for seq > seqBefore
    // times out when all damage coalesces into the first snapshot.
    private fun nextMarker(prefix: String): String = "$prefix-${++nextMarkerId}"

    private class ScriptedTransport : TerminalTransport {
        private val outputChannel = Channel<ByteArray>(Channel.UNLIMITED)
        override val output: Flow<ByteArray> = outputChannel.receiveAsFlow()
        override val exitStatus: StateFlow<Int?> = MutableStateFlow(null)

        override suspend fun write(bytes: ByteArray) = Unit
        override fun resize(size: TerminalSize) = Unit
        override fun close() {
            outputChannel.close()
        }

        fun emit(bytes: ByteArray) {
            check(outputChannel.trySend(bytes).isSuccess) {
                "Failed to emit test bytes to ScriptedTransport"
            }
        }
    }

    private val passthroughOutputLinks = object : SessionStreamLinks {
        override val budgets: StreamBudgets = StreamBudgets()

        override fun linked(direction: SessionStreamDirection): Boolean =
            direction == SessionStreamDirection.Output

        override suspend fun rewrite(
            direction: SessionStreamDirection,
            bytes: ByteArray,
            origin: RegionCallOrigin,
        ): StreamRewrite = StreamRewrite.Bytes(bytes)

        override fun fellBehind(direction: SessionStreamDirection) = Unit
    }

    fun run(instrumentation: Instrumentation) {
        checkFactoryScrollback()
        for (limit in ALL_LIMITS) {
            checkRuntimeScrollback(instrumentation, limit)
        }
    }

    private fun checkFactoryScrollback() {
        val thread = HandlerThread("termlib-history-check").apply { start() }
        try {
            val looper = checkNotNull(thread.looper) { "HandlerThread looper was null" }
            val defaultEmulator = TerminalEmulatorFactory.create(looper = looper)
            try {
                checkEmulatorHistory(defaultEmulator, DEFAULT_LIMIT, "factory(default)")
            } finally {
                defaultEmulator.close()
            }
            for (limit in CUSTOM_LIMITS) {
                val emulator = TerminalEmulatorFactory.create(
                    looper = looper,
                    maxScrollbackLines = limit,
                )
                try {
                    checkEmulatorHistory(emulator, limit, "factory($limit)")
                } finally {
                    emulator.close()
                }
            }
        } finally {
            thread.quitSafely()
        }
    }

    private fun checkRuntimeScrollback(instrumentation: Instrumentation, limit: Int) {
        // Run TerminalRuntime's ticker and main-thread state on Dispatchers.Main,
        // matching production, while polling from the instrumentation thread.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val rawTransport = ScriptedTransport()
        val transport = OrderedTransport(rawTransport, scope)
        val streams = SessionStreams(passthroughOutputLinks, scope)
        val runtime = TerminalRuntime(
            transport = transport,
            scope = scope,
            screenTextEnabled = { false },
            cursorBlinkEnabled = { false },
            scrollbackLines = limit,
            streams = streams,
        )
        try {
            instrumentation.runOnMainSync { runtime.start() }
            val display = runtime.emulator as TerminalEmulatorImpl
            val startupMarker = nextMarker("READY")
            display.processPendingUpdates()
            check(display.snapshot.value.lines.none { it.text.trimEnd() == startupMarker }) {
                "runtime.emulator($limit): startup marker '$startupMarker' already present before write"
            }
            rawTransport.emit("$startupMarker\r\n".toByteArray(Charsets.UTF_8))
            val real = awaitRealEmulator(instrumentation, runtime, limit)
            // Wait until both emulators have drained the startup chunk through the output pipe.
            awaitMarker(display, startupMarker, "runtime.emulator($limit).startup")
            awaitMarker(real as TerminalEmulatorImpl, startupMarker, "runtime.realEmulator($limit).startup")
            checkEmulatorHistory(display, limit, "runtime.emulator($limit)")
            checkEmulatorHistory(real, limit, "runtime.realEmulator($limit)")
        } finally {
            instrumentation.runOnMainSync { runtime.release() }
            streams.close()
            transport.close()
            scope.cancel()
        }
    }

    private fun awaitRealEmulator(
        instrumentation: Instrumentation,
        runtime: TerminalRuntime,
        limit: Int,
    ): TerminalEmulator {
        val ref = AtomicReference<TerminalEmulator?>()
        val start = System.nanoTime()
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(WAIT_REAL_EMULATOR_MS)
        while (System.nanoTime() - start < timeoutNanos) {
            instrumentation.runOnMainSync { ref.set(runtime.realEmulator) }
            ref.get()?.let { return it }
            Thread.sleep(POLL_MS)
        }
        error("Timed out waiting for TerminalRuntime.realEmulator (limit=$limit)")
    }

    private fun checkEmulatorHistory(
        emulator: TerminalEmulator,
        expectedLimit: Int,
        label: String,
    ) {
        val impl = emulator as TerminalEmulatorImpl
        checkTextHistory(impl, expectedLimit, label)
        checkImageHistory(impl, expectedLimit, label)
    }

    private fun checkTextHistory(
        impl: TerminalEmulatorImpl,
        expectedLimit: Int,
        label: String,
    ) {
        val totalLines = if (expectedLimit == 0) ZERO_LIMIT_LINES else expectedLimit + EXTRA_LINES
        val marker = nextMarker("H$expectedLimit-END-$totalLines")
        val payload = buildString {
            for (i in 0 until totalLines - 1) {
                append("H")
                append(expectedLimit)
                append("-L")
                append(i)
                append("\r\n")
            }
            append(marker)
        }.toByteArray(Charsets.UTF_8)

        impl.processPendingUpdates()
        val before = impl.snapshot.value
        check(marker.length <= before.cols) {
            "$label: marker '$marker' exceeds terminal width ${before.cols}"
        }
        check(before.lines.none { it.text.trimEnd() == marker }) {
            "$label: marker '$marker' already present before write"
        }

        impl.writeInput(payload)
        val snapshot = awaitMarker(impl, marker, label)

        check(snapshot.scrollback.size == expectedLimit) {
            "$label: expected scrollback size $expectedLimit, got ${snapshot.scrollback.size}"
        }
        val evictedLine = "H$expectedLimit-L0"
        if (expectedLimit == 0) {
            check(snapshot.lines.none { it.text.trimEnd() == evictedLine }) {
                "$label: oldest line $evictedLine should have scrolled off screen"
            }
        } else {
            val retainedLine = "H$expectedLimit-L${totalLines - 30}"
            check(snapshot.scrollback.none { it.text.trimEnd() == evictedLine }) {
                "$label: oldest line $evictedLine should have been evicted"
            }
            check(snapshot.scrollback.any { it.text.trimEnd() == retainedLine }) {
                "$label: recent history line $retainedLine missing from scrollback"
            }
            if (expectedLimit == 5000) {
                // Regression check: must retain lines past the old hardcoded 1000-line cap.
                val pastOldCap = "H5000-L${totalLines - 1500}"
                check(snapshot.scrollback.any { it.text.trimEnd() == pastOldCap }) {
                    "$label: line $pastOldCap past old 1000-line cap missing from scrollback"
                }
            } else if (expectedLimit == 500) {
                // Regression check: lines outside 500 but inside the old 1000-line cap must drop.
                val beyondCustomCap = "H500-L100"
                check(snapshot.scrollback.none { it.text.trimEnd() == beyondCustomCap }) {
                    "$label: line $beyondCustomCap should have been evicted under limit 500"
                }
            }
        }
    }

    private fun awaitMarker(
        impl: TerminalEmulatorImpl,
        marker: String,
        label: String,
    ): TerminalSnapshot {
        val start = System.nanoTime()
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(WAIT_SNAPSHOT_MS)
        while (System.nanoTime() - start < timeoutNanos) {
            impl.processPendingUpdates()
            val snap = impl.snapshot.value
            if (snap.lines.any { it.text.trimEnd() == marker }) {
                return snap
            }
            Thread.sleep(POLL_MS)
        }
        val latest = impl.snapshot.value
        error(
            "$label: timed out waiting for marker '$marker' " +
                "(latestSeq=${latest.sequenceNumber}, scrollback=${latest.scrollback.size}, " +
                "rows=${latest.rows}, cols=${latest.cols})",
        )
    }

    /**
     * Checks inline image history trimming directly via [InlineImageStore] and
     * [TerminalEmulatorImpl.onImageEdit] so both the display emulator and
     * `realEmulator` (which keeps `InlineImages.Off`) verify their configured
     * `maxScrollbackLines` boundary to the exact row.
     */
    private fun checkImageHistory(
        impl: TerminalEmulatorImpl,
        expectedLimit: Int,
        label: String,
    ) {
        val store = impl.imageStore
        val source = ImageSource(ImageBytes(emptyList(), 0), width = 1, height = 1)
        val frame = ImageFrame(source = source, width = 1, height = 1)
        val asset = ImageAsset(id = IMAGE_ASSET_ID, number = null, store = store, frame = frame)
        var nextPlacementId = 1L

        fun placement(top: Int, height: Int): ImagePlacement = ImagePlacement(
            asset = asset,
            id = nextPlacementId++,
            top = top,
            left = 0,
            width = 1,
            height = height,
            crop = Rect(0, 0, 1, 1),
            z = -1,
            iterm = false,
            alternate = false,
        )

        try {
            val (rows, cols, alternate) = synchronized(store) {
                Triple(store.rows, store.cols, store.alternate)
            }
            check(!alternate) { "$label: expected primary screen for image history check" }

            if (expectedLimit == 0) {
                val history = placement(top = -1, height = 1)
                val leavingScreen = placement(top = 0, height = 1)
                val onScreen = placement(top = 1, height = 1)
                synchronized(store) {
                    store.placements.clear()
                    store.placements.addAll(listOf(history, leavingScreen, onScreen))
                }
                // Scroll outside synchronized(store) to preserve damageLock -> imageStore order.
                impl.onImageEdit(1, 0, rows, 0, cols, 1, 0)
                synchronized(store) {
                    check(!store.placements.contains(history)) {
                        "$label: limit 0 should trim history image"
                    }
                    check(!store.placements.contains(leavingScreen)) {
                        "$label: limit 0 should trim image leaving screen"
                    }
                    check(store.placements.contains(onScreen)) {
                        "$label: limit 0 should keep on-screen image"
                    }
                    store.placements.clear()
                }
            } else {
                // After scrolling down 1 row: within ends at -(limit - 2) > -limit (kept),
                // atEdge ends at -limit <= -limit (trimmed).
                val within = placement(top = -(expectedLimit - 1), height = 2)
                val atEdge = placement(top = -(expectedLimit + 1), height = 2)
                val extraKept = when (expectedLimit) {
                    5000 -> placement(top = -1500, height = 2)
                    500 -> placement(top = -400, height = 2)
                    else -> null
                }
                val extraTrimmed = when (expectedLimit) {
                    5000 -> placement(top = -6000, height = 2)
                    500 -> placement(top = -600, height = 2)
                    else -> placement(top = -1500, height = 2)
                }
                synchronized(store) {
                    store.placements.clear()
                    store.placements.add(within)
                    store.placements.add(atEdge)
                    if (extraKept != null) store.placements.add(extraKept)
                    store.placements.add(extraTrimmed)
                }
                impl.onImageEdit(1, 0, rows, 0, cols, 1, 0)
                synchronized(store) {
                    check(store.placements.contains(within)) {
                        "$label: image within limit $expectedLimit should be kept"
                    }
                    check(!store.placements.contains(atEdge)) {
                        "$label: image at limit edge -$expectedLimit should be trimmed"
                    }
                    if (extraKept != null) {
                        check(store.placements.contains(extraKept)) {
                            "$label: extra image within limit $expectedLimit should be kept"
                        }
                    }
                    check(!store.placements.contains(extraTrimmed)) {
                        "$label: extra image beyond limit $expectedLimit should be trimmed"
                    }
                    store.placements.clear()
                }
            }
        } finally {
            asset.presentation.close()
        }
    }
}
