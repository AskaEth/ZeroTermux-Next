package dev.zerotermux.terminal

import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.SessionStreamDirection
import dev.zerotermux.plugins.region.StreamBudgets
import dev.zerotermux.plugins.region.StreamRewrite
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The terminal's side of the stream links: the shared input queue and the output pipe. */
class SessionStreamsTest {

    private class Links(
        override val budgets: StreamBudgets = StreamBudgets(),
        var linkedNow: Boolean = true,
        val answer: suspend (SessionStreamDirection, ByteArray, RegionCallOrigin) -> StreamRewrite =
            { _, bytes, _ -> StreamRewrite.Bytes(bytes) },
    ) : SessionStreamLinks {
        val seen = CopyOnWriteArrayList<String>()
        val behind = CopyOnWriteArrayList<SessionStreamDirection>()

        override fun linked(direction: SessionStreamDirection) = linkedNow && direction !in behind

        override suspend fun rewrite(direction: SessionStreamDirection, bytes: ByteArray, origin: RegionCallOrigin): StreamRewrite {
            seen += "${origin.wireName}:${bytes.decodeToString()}"
            return answer(direction, bytes, origin)
        }

        override fun fellBehind(direction: SessionStreamDirection) {
            behind += direction
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun awaitUntil(condition: () -> Boolean) = runBlocking {
        withTimeout(5_000) { while (!condition()) delay(2) }
    }

    @Test
    fun `input from the app and the web page share one ordered queue`() {
        val gate = CompletableDeferred<Unit>()
        val links = Links(answer = { _, bytes, _ ->
            if (bytes.decodeToString() == "a") gate.await()
            StreamRewrite.Bytes(bytes.decodeToString().uppercase().toByteArray())
        })
        val streams = SessionStreams(links, scope)
        val written = CopyOnWriteArrayList<String>()
        assertTrue(streams.interceptsInput())
        streams.submitInput("a".toByteArray(), RegionCallOrigin.Person) { written += it.decodeToString() }
        awaitUntil { links.seen.size == 1 }
        streams.submitInput("b".toByteArray(), RegionCallOrigin.Remote) { written += "remote " + it.decodeToString() }
        // While a chunk waits, even with no link left, later input queues behind it.
        links.linkedNow = false
        assertTrue(streams.interceptsInput())
        gate.complete(Unit)
        awaitUntil { written.size == 2 }
        assertEquals(listOf("A", "remote b"), written)
        assertEquals(listOf("person:a"), links.seen)
        awaitUntil { !streams.interceptsInput() }
        streams.close()
    }

    @Test
    fun `a dropped chunk never reaches the session`() {
        val links = Links(answer = { _, bytes, _ ->
            if (bytes.decodeToString() == "x") StreamRewrite.Cancelled("p") else StreamRewrite.Bytes(bytes)
        })
        val streams = SessionStreams(links, scope)
        val written = CopyOnWriteArrayList<String>()
        for (key in listOf("x", "y")) streams.submitInput(key.toByteArray(), RegionCallOrigin.Person) { written += it.decodeToString() }
        awaitUntil { written.isNotEmpty() }
        assertEquals(listOf("y"), written)
        assertEquals(listOf("person:x", "person:y"), links.seen)
        streams.close()
    }

    @Test
    fun `input past the queue cap bypasses the links`() {
        val stuck = CompletableDeferred<Unit>()
        val links = Links(budgets = StreamBudgets(inputQueueBytes = 4), answer = { _, bytes, _ ->
            stuck.await()
            StreamRewrite.Bytes(bytes)
        })
        val streams = SessionStreams(links, scope)
        val written = CopyOnWriteArrayList<String>()
        streams.submitInput("abc".toByteArray(), RegionCallOrigin.Person) { written += it.decodeToString() }
        awaitUntil { links.seen.size == 1 }
        streams.submitInput("de".toByteArray(), RegionCallOrigin.Person) { written += it.decodeToString() }
        assertEquals(listOf(SessionStreamDirection.Input), links.behind)
        stuck.complete(Unit)
        awaitUntil { written.size == 2 }
        // The second chunk went through unchanged without meeting a link.
        assertEquals(listOf("person:abc"), links.seen)
        assertEquals(listOf("abc", "de"), written)
        streams.close()
    }

    @Test
    fun `output pieces end on clean boundaries and a cut tail waits for the rest`() {
        val links = Links(budgets = StreamBudgets(tailWaitMs = 2_000))
        val shown = CopyOnWriteArrayList<String>()
        val pipe = OutputRewritePipe(links, scope) { shown += it.decodeToString() }
        val euro = "€".toByteArray()
        // "a€" cut inside the euro sign, then an escape sequence cut after ESC [.
        pipe.offer(byteArrayOf('a'.code.toByte(), euro[0]))
        awaitUntil { shown.size == 1 }
        assertEquals(listOf("a"), shown)
        assertTrue(pipe.busy)
        pipe.offer(byteArrayOf(euro[1], euro[2], 0x1b, '['.code.toByte()))
        awaitUntil { shown.size == 2 }
        pipe.offer("1mX".toByteArray())
        awaitUntil { shown.size == 3 }
        assertEquals(listOf("a", "€", "\u001b[1mX"), shown)
        assertEquals(listOf("system:a", "system:€", "system:\u001b[1mX"), links.seen)
        awaitUntil { !pipe.busy }
        pipe.close()
    }

    @Test
    fun `a cut tail goes as it is once the wait runs out`() {
        val links = Links(budgets = StreamBudgets(tailWaitMs = 10))
        val shown = CopyOnWriteArrayList<String>()
        val pipe = OutputRewritePipe(links, scope) { shown += it.decodeToString(throwOnInvalidSequence = false) }
        pipe.offer(byteArrayOf(0x1b, ']'.code.toByte(), '0'.code.toByte()))
        awaitUntil { shown.size == 1 }
        assertEquals("\u001b]0", shown.single())
        pipe.close()
    }

    @Test
    fun `rewritten output replaces the piece and output past the cap flows unchanged`() {
        val stuck = CompletableDeferred<Unit>()
        val links = Links(budgets = StreamBudgets(outputQueueBytes = 8), answer = { _, bytes, _ ->
            stuck.await()
            StreamRewrite.Bytes("<${bytes.decodeToString()}>".toByteArray())
        })
        val shown = CopyOnWriteArrayList<String>()
        val pipe = OutputRewritePipe(links, scope) { shown += it.decodeToString() }
        pipe.offer("one".toByteArray())
        awaitUntil { links.seen.size == 1 }
        pipe.offer("twothree!".toByteArray())
        assertEquals(listOf(SessionStreamDirection.Output), links.behind)
        stuck.complete(Unit)
        awaitUntil { shown.size == 2 }
        assertEquals(listOf("<one>", "twothree!"), shown)
        assertFalse(links.linked(SessionStreamDirection.Output))
        pipe.close()
        scope.cancel()
    }

    @Test
    fun `finish drains the in-flight last chunk on normal eof while close aborts it`() = runBlocking {
        for (graceful in listOf(true, false)) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val aborted = CompletableDeferred<Unit>()
            val shown = CopyOnWriteArrayList<String>()
            val links = Links(answer = { _, bytes, _ ->
                entered.complete(Unit)
                try {
                    release.await()
                } catch (e: CancellationException) {
                    aborted.complete(Unit)
                    throw e
                }
                StreamRewrite.Bytes(bytes)
            })
            val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val pipe = OutputRewritePipe(links, testScope) { shown += it.decodeToString() }
                pipe.offer("LAST OUTPUT".toByteArray())
                withTimeout(2_000) { entered.await() }
                if (graceful) {
                    val finishJob = launch(start = CoroutineStart.UNDISPATCHED) { pipe.finish() }
                    assertFalse(finishJob.isCompleted)
                    release.complete(Unit)
                    withTimeout(2_000) { finishJob.join() }
                    assertEquals(listOf("LAST OUTPUT"), shown)
                    assertFalse(pipe.busy)
                } else {
                    pipe.close()
                    withTimeout(2_000) { aborted.await() }
                    assertTrue(shown.isEmpty())
                }
            } finally {
                testScope.cancel()
            }
        }
    }

    @Test
    fun `byte-by-byte utf8 fragments reassemble and finish flushes an incomplete tail immediately`() = runBlocking {
        val links = Links(budgets = StreamBudgets(tailWaitMs = 60_000))
        val shown = CopyOnWriteArrayList<String>()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pipe = OutputRewritePipe(links, testScope) { shown += it.decodeToString(throwOnInvalidSequence = false) }
            val euro = "€".toByteArray()
            pipe.offer(byteArrayOf(euro[0]))
            pipe.offer(byteArrayOf(euro[1]))
            pipe.offer(byteArrayOf(euro[2]))
            awaitUntil { shown.size == 1 }
            assertEquals(listOf("€"), shown)

            // Clean prefix followed by an unterminated OSC sequence: finish() must flush it
            // right away without waiting for the 60s tail timeout.
            pipe.offer("hi\u001b]0;tail".toByteArray())
            withTimeout(2_000) { pipe.finish() }
            assertEquals(listOf("€", "hi", "\u001b]0;tail"), shown)
            assertEquals(listOf("system:€", "system:hi", "system:\u001b]0;tail"), links.seen)
            assertFalse(pipe.busy)
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun `slow rewrite drains queued chunks in order on finish and ignores offers after finish`() = runBlocking {
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val shown = CopyOnWriteArrayList<String>()
        val links = Links(answer = { _, bytes, _ ->
            val text = bytes.decodeToString()
            if (text == "1") {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
            StreamRewrite.Bytes("[$text]".toByteArray())
        })
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pipe = OutputRewritePipe(links, testScope) { shown += it.decodeToString() }
            pipe.offer("1".toByteArray())
            withTimeout(2_000) { firstEntered.await() }
            pipe.offer("2".toByteArray())
            pipe.offer("3".toByteArray())
            val finishJob = launch(start = CoroutineStart.UNDISPATCHED) { pipe.finish() }
            // Offers arriving after finish() has started must not enter the finished stream.
            pipe.offer("4".toByteArray())
            assertFalse(finishJob.isCompleted)
            releaseFirst.complete(Unit)
            withTimeout(2_000) { finishJob.join() }
            assertEquals(listOf("[1]", "[23]"), shown)
            assertEquals("123", links.seen.joinToString("") { it.removePrefix("system:") })
            assertFalse(pipe.busy)
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun `empty pipe finish returns promptly and leaves no active worker`() = runBlocking {
        val links = Links()
        val job = SupervisorJob()
        val testScope = CoroutineScope(job + Dispatchers.Default)
        try {
            val pipe = OutputRewritePipe(links, testScope) {}
            withTimeout(2_000) { pipe.finish() }
            assertFalse(pipe.busy)
            assertTrue(job.children.all { it.isCompleted })
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun `close and caller cancellation end finish promptly when rewrite hangs`() = runBlocking {
        for (cancelCaller in listOf(false, true)) {
            val entered = CompletableDeferred<Unit>()
            val aborted = CompletableDeferred<Unit>()
            val links = Links(answer = { _, _, _ ->
                entered.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                } catch (e: CancellationException) {
                    aborted.complete(Unit)
                    throw e
                }
                error("unreachable")
            })
            val job = SupervisorJob()
            val testScope = CoroutineScope(job + Dispatchers.Default)
            try {
                val pipe = OutputRewritePipe(links, testScope) {}
                pipe.offer("stuck".toByteArray())
                withTimeout(2_000) { entered.await() }
                val finishJob = launch(start = CoroutineStart.UNDISPATCHED) { pipe.finish() }
                if (cancelCaller) {
                    finishJob.cancel()
                    pipe.close()
                } else {
                    pipe.close()
                }
                withTimeout(2_000) { finishJob.join() }
                withTimeout(2_000) { aborted.await() }
                withTimeout(2_000) { job.children.forEach { it.join() } }
                assertFalse(pipe.busy)
            } finally {
                testScope.cancel()
            }
        }
    }

    @Test
    fun `normal eof drains past a bounded coalescer without backpressure deadlock`() = runBlocking {
        val capacity = 16
        val coalescer = OutputCoalescer(capacity)
        val received = ByteArrayOutputStream()
        val links = Links(
            budgets = StreamBudgets(outputQueueBytes = 1024 * 1024),
            answer = { _, bytes, _ -> StreamRewrite.Bytes(bytes) },
        )
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val ticker: Job = testScope.launch {
                while (true) {
                    coalescer.drain()?.let { synchronized(received) { received.write(it) } }
                    delay(2)
                }
            }
            val pipe = OutputRewritePipe(links, testScope) { bytes ->
                var offset = 0
                while (offset < bytes.size) {
                    val length = minOf(bytes.size - offset, coalescer.capacity)
                    while (!coalescer.append(bytes, offset, length)) delay(1)
                    offset += length
                }
            }
            val payload = ByteArray(257) { ('a'.code + (it % 26)).toByte() }
            pipe.offer(payload.copyOfRange(0, 120))
            pipe.offer(payload.copyOfRange(120, 257))
            withTimeout(5_000) {
                pipe.finish()
                ticker.cancelAndJoin()
            }
            coalescer.drain()?.let { synchronized(received) { received.write(it) } }
            assertEquals(payload.decodeToString(), received.toByteArray().decodeToString())
            assertFalse(pipe.busy)
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun `pipe output matches a direct coalesced stream byte for byte`() = runBlocking {
        val fragments = listOf(
            "head-".toByteArray(),
            byteArrayOf(0xE2.toByte(), 0x82.toByte()), // first two bytes of "€"
            byteArrayOf(0xAC.toByte(), 0x1B, '['.code.toByte()),
            "31mred\u001b[0m".toByteArray(),
            "-tail\u001b[2".toByteArray(), // incomplete tail at EOF
        )
        val directCoalescer = OutputCoalescer(64)
        val directOut = ByteArrayOutputStream()
        for (fragment in fragments) {
            if (!directCoalescer.append(fragment, 0, fragment.size)) {
                directCoalescer.drain()?.let { directOut.write(it) }
                assertTrue(directCoalescer.append(fragment, 0, fragment.size))
            }
        }
        directCoalescer.drain()?.let { directOut.write(it) }

        val pipeOut = ByteArrayOutputStream()
        val links = Links(budgets = StreamBudgets(tailWaitMs = 60_000))
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pipe = OutputRewritePipe(links, testScope) { bytes ->
                synchronized(pipeOut) { pipeOut.write(bytes) }
            }
            for (fragment in fragments) pipe.offer(fragment)
            withTimeout(2_000) { pipe.finish() }
            assertTrue(directOut.toByteArray().contentEquals(pipeOut.toByteArray()))
            assertFalse(pipe.busy)
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun `pipe stays busy through rewrite and emit even after links unlink`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val shown = CopyOnWriteArrayList<String>()
        val links = Links(answer = { _, bytes, _ ->
            entered.complete(Unit)
            release.await()
            StreamRewrite.Bytes(bytes)
        })
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pipe = OutputRewritePipe(links, testScope) { shown += it.decodeToString() }
            pipe.offer("chunk".toByteArray())
            withTimeout(2_000) { entered.await() }
            links.linkedNow = false
            assertTrue(pipe.busy)
            release.complete(Unit)
            withTimeout(2_000) { pipe.finish() }
            assertEquals(listOf("chunk"), shown)
            assertFalse(pipe.busy)
        } finally {
            testScope.cancel()
        }
    }
}
