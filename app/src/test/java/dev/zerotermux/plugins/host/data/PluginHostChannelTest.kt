package dev.zerotermux.plugins.host.data

import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.awaitCancellation
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import dev.zerotermux.plugins.host.HostCalls
import dev.zerotermux.plugins.host.HostCapability
import dev.zerotermux.plugins.host.PickedFile
import dev.zerotermux.plugins.host.PluginCallForwarder
import dev.zerotermux.plugins.host.PluginHostChannelConfig
import dev.zerotermux.plugins.host.PluginHostUi
import dev.zerotermux.plugins.host.HostClipboard
import dev.zerotermux.plugins.host.HostNotifier
import dev.zerotermux.plugins.host.HostVibrator

/**
 * Channel-level tests: [PluginHostChannel] over a fake transport that plays the
 * guest. Covers framing, the capability gate on the wire, concurrency, oversized
 * requests, end of stream and teardown — the FIFO transport itself is thin POSIX
 * glue verified on device.
 */
class PluginHostChannelTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dataDir: File
    private lateinit var transport: FakeTransport
    private lateinit var channel: PluginHostChannel

    @Before
    fun setUp() {
        dataDir = folder.newFolder("plugin-data")
        transport = FakeTransport()
    }

    @After
    fun tearDown() {
        if (::channel.isInitialized) channel.close()
    }

    // -- fake transport ---------------------------------------------------------

    /**
     * The guest side of the wire: [offer] queues request lines, [endOfStream]
     * closes the guest end, and responses collect in [responses] as JSON objects.
     * [readLine] applies the transport contract — oversized lines come back cut
     * with [HostLine.overflowed] set.
     */
    private class FakeTransport : HostTransport {
        private val closed = AtomicBoolean(false)
        private val eof = AtomicBoolean(false)
        private val requests = LinkedBlockingQueue<String>()
        private val lock = ReentrantLock()
        private val condition = lock.newCondition()

        val responses = mutableListOf<JSONObject>()
        var writeAttemptsAfterClose = 0

        fun offer(line: String) {
            requests.add(line)
        }

        fun endOfStream() {
            eof.set(true)
            signal()
        }

        fun awaitResponseCount(count: Int, timeoutMs: Long = 10_000): List<JSONObject> {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            lock.withLock {
                while (responses.size < count && System.nanoTime() < deadline) {
                    condition.awaitNanos(
                        (deadline - System.nanoTime()).coerceAtLeast(0),
                    )
                }
            }
            return responses.toList()
        }

        private fun signal() {
            lock.withLock { condition.signalAll() }
        }

        override fun readLine(maxBytes: Int): HostLine? {
            while (true) {
                if (closed.get()) return null
                val line = requests.poll(50, TimeUnit.MILLISECONDS)
                if (line != null) {
                    val bytes = line.toByteArray(Charsets.UTF_8)
                    return if (bytes.size > maxBytes) {
                        HostLine(String(bytes.copyOf(maxBytes), Charsets.UTF_8), overflowed = true)
                    } else {
                        HostLine(line)
                    }
                }
                if (eof.get() && requests.isEmpty()) return null
            }
        }

        override fun writeLine(line: String) {
            lock.withLock {
                if (closed.get()) {
                    writeAttemptsAfterClose++
                    return
                }
                responses += JSONObject(line)
                condition.signalAll()
            }
        }

        override fun close() {
            closed.set(true)
            signal()
        }

        val isClosed: Boolean get() = closed.get()
    }

    // -- fakes -------------------------------------------------------------------

    private class FakeNotifier : HostNotifier {
        val posted = mutableListOf<Triple<String, String, String>>()
        override fun notify(title: String, body: String, tag: String): String {
            posted += Triple(title, body, tag)
            return tag
        }
    }

    private class FakeClipboard(var text: String? = null) : HostClipboard {
        override fun get(): String? = text
        override fun set(text: String) {
            this.text = text
        }
    }

    private class FakeVibrator : HostVibrator {
        val durations = mutableListOf<Long>()
        override fun vibrate(ms: Long) {
            durations += ms
        }
    }

    private class FakeUi(
        override val foreground: Boolean = true,
        private val pickResult: PickedFile? = null,
        private val pickGate: (() -> Unit)? = null,
    ) : PluginHostUi {
        override suspend fun shareText(text: String, title: String?) = Unit
        override suspend fun shareFile(file: File, title: String?) = Unit
        override suspend fun open(uri: String) = true
        override suspend fun pickFile(destDir: File): PickedFile? {
            pickGate?.invoke()
            return pickResult
        }
        override suspend fun saveFile(file: File, suggestedName: String?, mimeType: String?): Boolean = true
    }

    private fun newChannel(
        allowed: Set<HostCapability> = HostCapability.entries.toSet(),
        notify: HostNotifier? = FakeNotifier(),
        clipboard: HostClipboard? = FakeClipboard(),
        vibrator: HostVibrator? = FakeVibrator(),
        ui: PluginHostUi? = FakeUi(),
    ): PluginHostChannel {
        channel = PluginHostChannel(
            PluginHostChannelConfig(
                pluginId = "test.plugin",
                allowed = allowed,
                guestDataDir = "/guest/data",
                dataDir = dataDir,
                notify = notify,
                clipboard = clipboard,
                vibrator = vibrator,
                ui = ui,
            ),
            transport,
        )
        return channel
    }

    private fun requestLine(id: Any, call: String, args: Map<String, Any?> = emptyMap()): String {
        val argsJson = JSONObject()
        args.forEach { (k, v) -> argsJson.put(k, JSONObject.wrap(v)) }
        return JSONObject()
            .put("id", id)
            .put("call", call)
            .put("args", argsJson)
            .toString()
    }

    private fun responseFor(responses: List<JSONObject>, id: Any): JSONObject =
        responses.first { it.opt("id") == id }

    /** The response whose `id` is JSON null — errors for requests with no usable id. */
    private fun nullIdResponse(responses: List<JSONObject>): JSONObject =
        responses.first { it.isNull("id") }

    // -- tests ---------------------------------------------------------------------

    @Test
    fun servesRequestsAndEchoesIds() {
        newChannel()
        transport.offer(requestLine("a", HostCalls.VIBRATE, mapOf("ms" to 20)))
        transport.offer(requestLine(7, HostCalls.CLIPBOARD_GET))
        transport.offer(requestLine("c", HostCalls.NOTIFY, mapOf("title" to "t", "body" to "b", "id" to "n1")))

        val responses = transport.awaitResponseCount(3)
        assertEquals(3, responses.size)
        assertTrue(responseFor(responses, "a").getBoolean("ok"))
        assertEquals("", responseFor(responses, 7).getJSONObject("result").getString("text"))
        val notify = responseFor(responses, "c")
        assertTrue(notify.getBoolean("ok"))
        assertEquals("test.plugin:n1", notify.getJSONObject("result").getString("id"))
    }

    @Test
    fun concurrentRequestsAreAllAnswered() {
        // A barrier inside vibrate proves overlap: serialized serving would deadlock
        // the second request until the first finished, which never happens.
        val gate = java.util.concurrent.CountDownLatch(2)
        val vibrator = object : HostVibrator {
            override fun vibrate(ms: Long) {
                gate.countDown()
                assertTrue("vibrate calls did not overlap", gate.await(10, TimeUnit.SECONDS))
            }
        }
        newChannel(vibrator = vibrator)
        repeat(2) { i ->
            transport.offer(requestLine("v$i", HostCalls.VIBRATE, mapOf("ms" to 5)))
        }
        val responses = transport.awaitResponseCount(2)
        assertEquals(2, responses.size)
        responses.forEach { assertTrue(it.getBoolean("ok")) }
    }

    @Test
    fun oversizedRequestGetsAnErrorAndTheStreamStaysInSync() {
        newChannel()
        val huge = "x".repeat(PluginHostProtocol.MAX_LINE_BYTES + 100)
        transport.offer("""{"id":"big","call":"clipboard.set","args":{"text":"$huge"}}""")
        transport.offer(requestLine("after", HostCalls.CLIPBOARD_GET))

        val responses = transport.awaitResponseCount(2)
        val big = nullIdResponse(responses)
        assertFalse(big.getBoolean("ok"))
        assertEquals("request too large", big.getString("error"))
        // The valid request behind the oversized one is still answered.
        assertTrue(responseFor(responses, "after").getBoolean("ok"))
    }

    @Test
    fun malformedLinesGetErrors() {
        newChannel()
        transport.offer("this is not json")
        transport.offer("""{"id":"no-call"}""")
        transport.offer(requestLine("ok", HostCalls.VIBRATE, mapOf("ms" to 1)))

        val responses = transport.awaitResponseCount(3)
        assertEquals("malformed request", nullIdResponse(responses).getString("error"))
        // missing-call keeps its recoverable id.
        val noCall = responses.first { it.opt("id") == "no-call" }
        assertFalse(noCall.getBoolean("ok"))
        assertEquals("missing call", noCall.getString("error"))
        assertTrue(responseFor(responses, "ok").getBoolean("ok"))
    }

    @Test
    fun disallowedCapabilityIsRefusedOnTheWire() {
        newChannel(allowed = setOf(HostCapability.Vibrate))
        transport.offer(requestLine("n", HostCalls.NOTIFY, mapOf("title" to "t", "body" to "b")))
        transport.offer(requestLine("v", HostCalls.VIBRATE, mapOf("ms" to 5)))

        val responses = transport.awaitResponseCount(2)
        val denied = responseFor(responses, "n")
        assertFalse(denied.getBoolean("ok"))
        assertEquals("capability not allowed", denied.getString("error"))
        assertTrue(responseFor(responses, "v").getBoolean("ok"))
    }

    @Test
    fun unknownCallIsRefusedOnTheWire() {
        newChannel()
        transport.offer(requestLine("x", "teleport.self"))
        val responses = transport.awaitResponseCount(1)
        val denied = responseFor(responses, "x")
        assertFalse(denied.getBoolean("ok"))
        assertEquals("unknown call", denied.getString("error"))
    }

    @Test
    fun forwardedCallsReachTheirBridge() {
        var forwarded: Triple<String, String, Map<String, Any?>>? = null
        val forwarder = PluginCallForwarder { p, o, a ->
            forwarded = Triple(p, o, a)
            "forwarded-result"
        }
        channel = PluginHostChannel(
            PluginHostChannelConfig(
                pluginId = "test.plugin",
                allowed = emptySet(),
                guestDataDir = "/guest/data",
                dataDir = dataDir,
                forwarder = forwarder,
            ),
            transport,
        )
        transport.offer(
            requestLine("f", HostCalls.CALL, mapOf("plugin" to "dep.plugin", "operation" to "run", "args" to mapOf("k" to "v"))),
        )
        val responses = transport.awaitResponseCount(1)
        val ok = responseFor(responses, "f")
        assertTrue(ok.getBoolean("ok"))
        assertEquals("forwarded-result", ok.getString("result"))
        assertEquals(Triple("dep.plugin", "run", mapOf("k" to "v")), forwarded)
    }

    @Test
    fun endOfStreamEndsServingAndIsIdempotent() {
        val notifier = FakeNotifier()
        newChannel(notify = notifier)
        transport.offer(requestLine("a", HostCalls.VIBRATE, mapOf("ms" to 5)))
        transport.awaitResponseCount(1)
        transport.endOfStream()

        // The serve loop ends on EOF and marks the channel closed.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!channel.isClosed && System.nanoTime() < deadline) {
            Thread.sleep(20)
        }
        assertTrue(channel.isClosed)
        assertTrue(transport.isClosed)

        // close() is idempotent and a second close changes nothing.
        channel.close()
        channel.close()
        assertTrue(channel.isClosed)
    }

    @Test
    fun closeCancelsAnInFlightCallAndStopsResponses() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val neverReturns = object : PluginHostUi by FakeUi() {
            override suspend fun pickFile(destDir: File): PickedFile? {
                entered.countDown()
                awaitCancellation()
            }
        }
        newChannel(ui = neverReturns)
        transport.offer(requestLine("p", HostCalls.PICK_FILE))
        assertTrue("pick-file never started", entered.await(10, TimeUnit.SECONDS))

        channel.close()
        assertTrue(channel.isClosed)
        assertTrue(transport.isClosed)

        // A request arriving after close gets no response.
        transport.offer(requestLine("late", HostCalls.VIBRATE, mapOf("ms" to 1)))
        Thread.sleep(300)
        assertTrue(transport.responses.none { it.opt("id") == "late" })
        // close() twice stays closed.
        channel.close()
        assertTrue(channel.isClosed)
    }

    @Test
    fun oversizedResponseBecomesAnExplicitError() {
        val huge = "x".repeat(PluginHostProtocol.MAX_LINE_BYTES)
        newChannel(clipboard = FakeClipboard(huge))
        transport.offer(requestLine("big", HostCalls.CLIPBOARD_GET))
        val responses = transport.awaitResponseCount(1)
        val denied = responseFor(responses, "big")
        assertFalse(denied.getBoolean("ok"))
        assertEquals("response too large", denied.getString("error"))
    }
}
