package dev.zerotermux.terminal

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The fan-out contract every session transport shares: observers see the same bytes the
 * session produced, a late joiner replays the retained journal and continues live with no
 * gap or overlap, a slow observer is dropped alone, and every observer learns the session
 * ended. [FakeObservable] wires a [SessionFanout] exactly the way the real transports do.
 */
class SessionFanoutTest {

    /** A transport whose output the test drives. */
    private class FakeObservable : ObservableTransport {
        private val fanout = SessionFanout(this)
        private val outputChannel = Channel<ByteArray>(Channel.UNLIMITED)
        override val output: Flow<ByteArray> = outputChannel.receiveAsFlow()
        override val exitStatus = MutableStateFlow<Int?>(null)
        val written = CopyOnWriteArrayList<ByteArray>()
        val resizes = CopyOnWriteArrayList<TerminalSize>()

        override suspend fun write(bytes: ByteArray) {
            written += bytes
        }

        override val viewports = TerminalViewports { size ->
            resizes += size
            fanout.resize(size)
        }

        override fun resize(size: TerminalSize) = viewports.measured(size)

        override fun close() {
            outputChannel.close()
            fanout.end()
        }

        /** Publishes [bytes] to the journal, observers and the transport's own stream. */
        fun emit(bytes: ByteArray) {
            fanout.publish(bytes)
            outputChannel.trySend(bytes)
        }

        fun emit(text: String) = emit(text.toByteArray(Charsets.UTF_8))

        override fun attachObserver(): SessionObserver = fanout.attach()
        override val observers: List<SessionObserver> get() = fanout.observers
        override var orderedWriter: (suspend (ByteArray) -> Unit)?
            get() = fanout.orderedWriter
            set(value) {
                fanout.orderedWriter = value
            }
    }

    private fun bytes(text: String) = text.toByteArray(Charsets.UTF_8)

    /** Collects [flow] into [sink] until it completes or the test ends it. */
    private fun collect(scope: CoroutineScope, flow: Flow<ByteArray>, sink: MutableList<ByteArray>) =
        scope.launch { flow.collect { sink += it } }

    private suspend fun awaitTrue(timeoutMs: Long = 10_000, ready: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!ready()) kotlinx.coroutines.delay(10)
        }
    }

    @Test(timeout = 15_000)
    fun twoObserversReceiveIdenticalBytes() = runBlocking {
        val transport = FakeObservable()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val first = transport.attachObserver()
            val second = transport.attachObserver()
            val a = CopyOnWriteArrayList<ByteArray>()
            val b = CopyOnWriteArrayList<ByteArray>()
            val ja = collect(scope, first.output, a)
            val jb = collect(scope, second.output, b)

            repeat(20) { transport.emit("chunk$it\r\n") }
            awaitTrue { a.size == 20 && b.size == 20 }
            assertEquals(a.map { String(it, Charsets.UTF_8) }, b.map { String(it, Charsets.UTF_8) })
            ja.cancel()
            jb.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun snapshotPlusLiveReconstructsTheStreamForALateJoiner() = runBlocking {
        val transport = FakeObservable()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // History before the attach, then live output after it.
            transport.emit("first\r\n")
            transport.emit("\u001b[31mred\u001b[0m\r\n")
            val observer = transport.attachObserver()
            transport.emit("second\r\n")
            val live = CopyOnWriteArrayList<ByteArray>()
            val job = collect(scope, observer.output, live)
            awaitTrue { live.isNotEmpty() }
            job.cancel()

            // Every emitted byte, in order: snapshot covers the past, output the rest.
            val whole = String(observer.snapshot, Charsets.UTF_8) +
                live.joinToString("") { String(it, Charsets.UTF_8) }
            assertEquals("first\r\n\u001b[31mred\u001b[0m\r\nsecond\r\n", whole)
            assertTrue(observer.snapshotComplete)
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun aSnapshotTakenInsideTheAlternateScreenReplaysIt() = runBlocking {
        val transport = FakeObservable()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            transport.emit("main screen\r\n")
            transport.emit("\u001b[?1049h")
            transport.emit("\u001b[2J\u001b[H\u001b[32malt body\u001b[0m")
            // The session sits in the alternate screen right now: the late joiner's
            // snapshot must carry the mode switch and the alt content so replaying
            // it lands the new emulator on the same screen.
            val observer = transport.attachObserver()

            val snapshot = String(observer.snapshot, Charsets.UTF_8)
            assertTrue(snapshot.contains("?1049h"))
            assertTrue(snapshot.indexOf("?1049h") < snapshot.indexOf("alt body"))
            assertTrue(observer.snapshotComplete)
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun aLaterObserverSeesMoreHistoryThanAnEarlierOne() = runBlocking {
        val transport = FakeObservable()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            transport.emit("one\r\n")
            val early = transport.attachObserver()
            transport.emit("two\r\n")
            val late = transport.attachObserver()

            assertEquals("one\r\n", String(early.snapshot, Charsets.UTF_8))
            assertEquals("one\r\ntwo\r\n", String(late.snapshot, Charsets.UTF_8))
            assertTrue(early.snapshot.size < late.snapshot.size)
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun snapshotAndLiveNeverOverlapOrGap() = runBlocking {
        val transport = FakeObservable()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            transport.emit("prefix\r\n")
            val observer = transport.attachObserver()
            // Bytes published while the observer exists must arrive live, exactly once.
            transport.emit("middle\r\n")
            transport.emit("tail\r\n")
            val live = CopyOnWriteArrayList<ByteArray>()
            val job = collect(scope, observer.output, live)
            awaitTrue { live.size == 2 }
            job.cancel()

            val replayed = String(observer.snapshot, Charsets.UTF_8) +
                live.joinToString("") { String(it, Charsets.UTF_8) }
            assertEquals("prefix\r\nmiddle\r\ntail\r\n", replayed)
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun historyOlderThanTheLastResetIsNotReplayed() = runBlocking {
        val transport = FakeObservable()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            transport.emit("dead history\r\n")
            transport.emit("\u001bc") // RIS: everything before it cannot affect the screen
            transport.emit("live\r\n")
            val observer = transport.attachObserver()

            val replayed = String(observer.snapshot, Charsets.UTF_8)
            assertFalse(replayed.contains("dead history"))
            assertTrue(replayed.contains("live"))
            assertTrue(observer.snapshotComplete)
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun aTrimmedJournalMarksItsSnapshotIncomplete() = runBlocking {
        val transport = FakeObservable()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // More than the 1 MiB journal, in many small entries so the cap evicts the head.
            val chunk = ByteArray(4 * 1024) { 'x'.code.toByte() }
            repeat(300) { transport.emit(chunk) }
            val observer = transport.attachObserver()

            assertFalse(observer.snapshotComplete)
            assertTrue(observer.snapshot.isNotEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun anOverflowedObserverIsDroppedWhileOthersContinue() = runBlocking {
        val transport = FakeObservable()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val slow = transport.attachObserver()
            val fast = transport.attachObserver()
            val kept = CopyOnWriteArrayList<ByteArray>()
            val job = collect(scope, fast.output, kept)

            // 320 KiB in 8 KiB chunks: the observer that never collects overflows, the one
            // keeping up does not. Waiting for each chunk to land keeps the fast observer
            // drained, so only the slow one's buffer can cross the cap.
            val chunk = ByteArray(8 * 1024)
            repeat(40) { index ->
                transport.emit(chunk)
                awaitTrue { kept.size >= index + 1 }
            }
            awaitTrue { slow.endReason.value == SessionObserverEnd.Overflowed }

            transport.emit("still here\r\n")
            awaitTrue { kept.any { String(it, Charsets.UTF_8) == "still here\r\n" } }

            // The session stream itself is untouched: the transport still emits, and only
            // the slow observer left the observer list — the fast one is still attached.
            val app = CopyOnWriteArrayList<ByteArray>()
            val appJob = collect(scope, transport.output, app)
            transport.emit("app sees this\r\n")
            awaitTrue { app.isNotEmpty() }
            appJob.cancel()
            assertEquals(listOf(fast), transport.observers)
            job.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun sessionEndReachesEveryObserver() = runBlocking {
        val transport = FakeObservable()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val first = transport.attachObserver()
            val second = transport.attachObserver()
            val a = CopyOnWriteArrayList<ByteArray>()
            val b = CopyOnWriteArrayList<ByteArray>()
            val ja = collect(scope, first.output, a)
            val jb = collect(scope, second.output, b)

            transport.emit("output\r\n")
            transport.close()
            awaitTrue {
                first.endReason.value == SessionObserverEnd.SessionEnded &&
                    second.endReason.value == SessionObserverEnd.SessionEnded
            }
            ja.join()
            jb.join()
            assertTrue(a.isNotEmpty() && b.isNotEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun attachingToAnEndedSessionYieldsItsFinalSnapshot() = runBlocking {
        val transport = FakeObservable()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            transport.emit("final screen\r\n")
            transport.close()
            val observer = transport.attachObserver()

            assertEquals("final screen\r\n", String(observer.snapshot, Charsets.UTF_8))
            assertEquals(SessionObserverEnd.SessionEnded, observer.endReason.value)
            // The live stream completes at once; the snapshot is still there to read.
            val live = CopyOnWriteArrayList<ByteArray>()
            observer.output.collect { live += it }
            assertTrue(live.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun observerWritesShareTheOrderedQueues() = runBlocking {
        val delegate = FakeObservable()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val ordered = OrderedTransport(delegate, scope)
        try {
            val observer = delegate.attachObserver()
            assertTrue(delegate.orderedWriter != null)

            // Surface typing and observer input land in one queue, in submission order.
            ordered.offer(bytes("surface-1"))
            observer.write(bytes("observer-1"))
            ordered.offer(bytes("surface-2"))
            observer.write(bytes("observer-2"))
            awaitTrue { delegate.written.size == 4 }
            assertEquals(
                listOf("surface-1", "observer-1", "surface-2", "observer-2"),
                delegate.written.map { String(it, Charsets.UTF_8) },
            )
        } finally {
            ordered.close()
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun discardingTheOrderedWrapperReleasesTheBinding() = runBlocking {
        val delegate = FakeObservable()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val ordered = OrderedTransport(delegate, scope)
        try {
            assertTrue(delegate.orderedWriter != null)
            ordered.discard()
            assertNull(delegate.orderedWriter)
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun observerWriteFallsBackToTheTransportWhenUnwrapped() = runBlocking {
        val delegate = FakeObservable()
        val observer = delegate.attachObserver()
        observer.write(bytes("direct"))
        awaitTrue { delegate.written.isNotEmpty() }
        assertEquals("direct", String(delegate.written.single(), Charsets.UTF_8))
    }

    @Test(timeout = 15_000)
    fun resizeReportsTheSessionSizeAndKeepsEachObserversOwn() = runBlocking {
        val transport = FakeObservable()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val observer = transport.attachObserver()
            val size = TerminalSize(columns = 100, rows = 40, widthPixels = 800, heightPixels = 600)
            transport.resize(size)
            assertEquals(size, observer.sessionSize.value)

            val own = TerminalSize(columns = 90, rows = 30)
            observer.resize(own)
            assertEquals(own, observer.reportedSize.value)
            // Readers without an active web viewport cannot change the session.
            assertEquals(size, observer.sessionSize.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun phoneReturnsWithItsPixelsAndEachHandoffRequiresAClick() = runBlocking {
        val transport = FakeObservable()
        val phone = TerminalSize(40, 26, 720, 936)
        val web = TerminalSize(120, 42)
        val screen = transport.viewports.showLocal()
        transport.resize(phone)
        val tab = transport.attachObserver()
        assertEquals(FitAvailability.Unavailable, tab.fitAvailability.first())
        tab.resize(web, fit = true, fitGeneration = 0L)
        screen.close()
        val firstGen = (tab.fitAvailability.first() as FitAvailability.Available).generation
        tab.resize(web)
        assertEquals(phone, tab.sessionSize.value)

        tab.resize(web, fit = true, fitGeneration = firstGen)
        assertEquals(FitAvailability.Unavailable, tab.fitAvailability.first())
        tab.resize(web)
        transport.viewports.showLocal().use {
            assertEquals(FitAvailability.Unavailable, tab.fitAvailability.first())
            assertEquals(phone, tab.sessionSize.value)
            tab.resize(TerminalSize(92, 44), fit = true, fitGeneration = firstGen)
        }
        val nextGen = (tab.fitAvailability.first() as FitAvailability.Available).generation
        assertTrue(nextGen > firstGen)
        // A click issued before the phone returned must be rejected even after it leaves again.
        tab.resize(TerminalSize(127, 43), fit = true, fitGeneration = firstGen)
        tab.resize(web)
        assertEquals(phone, tab.sessionSize.value)
        tab.resize(web, fit = true, fitGeneration = nextGen)
        assertEquals(web, tab.sessionSize.value)
        assertEquals(listOf(phone, web, phone, web), transport.resizes)
    }

    @Test
    fun onlyTheLastTabToRequestFitCanResizeUntilItDisconnects() = runBlocking {
        val transport = FakeObservable()
        val first = transport.attachObserver()
        val second = transport.attachObserver()
        val phone = TerminalSize(44, 38, 720, 1400)
        val wide = TerminalSize(180, 20)
        val narrow = TerminalSize(12, 90)
        transport.resize(phone)
        val generation = (first.fitAvailability.first() as FitAvailability.Available).generation
        assertEquals(0L, generation)
        first.resize(wide, fit = true, fitGeneration = generation)
        second.resize(narrow)
        assertEquals(FitAvailability.Available(generation), second.fitAvailability.first())
        assertEquals(wide, second.sessionSize.value)
        // Handoff between web tabs works on the same generation.
        second.resize(narrow, fit = true, fitGeneration = generation)
        assertEquals(FitAvailability.Available(generation), first.fitAvailability.first())
        first.resize(wide)
        first.close()
        assertEquals(narrow, second.sessionSize.value)
        second.close()
        second.resize(narrow, fit = true, fitGeneration = generation)
        val reconnected = transport.attachObserver()
        reconnected.resize(narrow)
        assertEquals(FitAvailability.Available(generation), reconnected.fitAvailability.first())
        assertEquals(listOf(phone, wide, narrow, phone), transport.resizes)
    }

    @Test
    fun screenOverlapAndLateMeasurementsDoNotStealControl() = runBlocking {
        val transport = FakeObservable()
        val first = transport.viewports.showLocal()
        val genAfterFirst = 1L
        val next = transport.viewports.showLocal()
        val phone = TerminalSize(40, 30)
        val rotated = TerminalSize(75, 12)
        val web = TerminalSize(120, 45)
        val tab = transport.attachObserver()
        transport.resize(phone)
        first.close()
        first.close()
        assertEquals(FitAvailability.Unavailable, tab.fitAvailability.first())
        tab.resize(web, fit = true, fitGeneration = genAfterFirst)
        assertEquals(phone, tab.sessionSize.value)
        next.close()
        assertEquals(FitAvailability.Available(genAfterFirst), tab.fitAvailability.first())
        tab.resize(web, fit = true, fitGeneration = genAfterFirst)
        // A duplicate close after the last surface left must not release the browser or change generation.
        next.close()
        assertEquals(FitAvailability.Unavailable, tab.fitAvailability.first())
        transport.resize(rotated)
        assertEquals(web, tab.sessionSize.value)
        transport.viewports.showLocal().use { assertEquals(rotated, tab.sessionSize.value) }
        val genAfterReturn = (tab.fitAvailability.first() as FitAvailability.Available).generation
        assertEquals(genAfterFirst + 1L, genAfterReturn)
        tab.resize(web, fit = true, fitGeneration = genAfterFirst)
        assertEquals(rotated, tab.sessionSize.value)
    }

    @Test
    fun rapidPhoneRoundTripAdvancesGenerationEvenUnderConflation() = runBlocking {
        val transport = FakeObservable()
        val phone = TerminalSize(44, 34, 720, 960)
        val web = TerminalSize(127, 43)
        transport.resize(phone)
        val tab = transport.attachObserver()
        assertEquals(FitAvailability.Available(0L), tab.fitAvailability.first())

        // Without a collector running during the phone round trips, intermediate Unavailable states
        // are conflated away. The new Available generation still differs from the initial 0L.
        transport.viewports.showLocal().close()
        transport.viewports.showLocal().close()
        val updated = tab.fitAvailability.first()
        assertEquals(FitAvailability.Available(2L), updated)

        tab.resize(web, fit = true, fitGeneration = 0L)
        tab.resize(web, fit = true, fitGeneration = 1L)
        assertEquals(phone, tab.sessionSize.value)
        tab.resize(web, fit = true, fitGeneration = 2L)
        assertEquals(web, tab.sessionSize.value)
    }

    @Test
    fun missingOrInvalidGenerationNeverTakesOverOrAppliesAsPassive() = runBlocking {
        val transport = FakeObservable()
        val phone = TerminalSize(44, 34)
        val web = TerminalSize(120, 40)
        transport.resize(phone)
        val tab = transport.attachObserver()

        // Missing generation on a fit request must neither take over nor apply.
        tab.resize(web, fit = true)
        assertEquals(phone, tab.sessionSize.value)
        assertEquals(FitAvailability.Available(0L), tab.fitAvailability.first())

        // A passive report carrying a generation is rejected.
        tab.resize(web, fit = false, fitGeneration = 0L)
        assertEquals(phone, tab.sessionSize.value)

        // Valid fit takes over; a stale fit or tagged passive report from the controller is ignored.
        tab.resize(web, fit = true, fitGeneration = 0L)
        assertEquals(web, tab.sessionSize.value)
        tab.resize(TerminalSize(100, 30), fit = false, fitGeneration = 0L)
        tab.resize(TerminalSize(100, 30), fit = true, fitGeneration = 1L)
        assertEquals(web, tab.sessionSize.value)

        // After the phone returns and leaves, releasing the old controller never rewinds the generation.
        transport.viewports.showLocal().close()
        val afterPhone = (tab.fitAvailability.first() as FitAvailability.Available).generation
        assertEquals(1L, afterPhone)
        val other = transport.attachObserver()
        other.resize(TerminalSize(90, 28), fit = true, fitGeneration = afterPhone)
        other.close()
        assertEquals(phone, tab.sessionSize.value)
        tab.resize(web, fit = true, fitGeneration = 0L)
        assertEquals(phone, tab.sessionSize.value)
        assertEquals(FitAvailability.Available(afterPhone), tab.fitAvailability.first())
    }

    @Test
    fun aDifferentSessionAndPassiveReadersDoNotCompete() = runBlocking {
        val left = FakeObservable()
        val right = FakeObservable()
        val web = TerminalSize(160, 48)
        val tab = left.attachObserver()
        val reader = left.attachObserver()
        val generation = (tab.fitAvailability.first() as FitAvailability.Available).generation
        right.viewports.showLocal().use {
            tab.resize(web, fit = true, fitGeneration = generation)
            reader.resize(TerminalSize(5, 5))
            assertEquals(web, tab.sessionSize.value)
            assertTrue(right.resizes.isEmpty())
            tab.resize(TerminalSize(80, 32))
            assertEquals(TerminalSize(80, 32), reader.sessionSize.value)
        }
    }

    @Test(timeout = 15_000)
    fun closeDetachesWithoutLosingTheBufferedTail() = runBlocking {
        val transport = FakeObservable()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val observer = transport.attachObserver()
            transport.emit("buffered\r\n")
            val collected = CopyOnWriteArrayList<ByteArray>()
            val job = collect(scope, observer.output, collected)
            awaitTrue { collected.isNotEmpty() }
            observer.close()
            awaitTrue { observer.endReason.value == SessionObserverEnd.Detached }
            job.join()
            // Bytes already queued still drain before the flow completes.
            assertTrue(collected.isNotEmpty())
            assertTrue(transport.observers.isEmpty())
        } finally {
            scope.cancel()
        }
    }
}
