package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.terminal.TerminalSize
import dev.zerotermux.terminal.TerminalTransport
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Drives [SshSessionHost] with a scripted `connect` instead of a server: each call produces a
 * [FakeSession] whose drop and channel exits the test controls, so reconnects, service starts
 * and session numbers can be checked without a network.
 */
class SshSessionHostTest {

    private val keyStore = SshKeyStore(MemoryStorage(), MemorySealer())

    private val sshHost = SshHost(
        id = "h1",
        name = "host",
        address = "example.com",
        username = "user",
        port = 22,
        authentication = SshAuthentication(SshAuthMethod.Password),
    )

    private class MemoryStorage : KeyValueStorage {
        private val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    private class MemorySealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
        override fun open(sealed: ByteArray): ByteArray = sealed.copyOf()
    }

    /** A [SshClientSession] whose disconnects and drops the test counts and triggers. */
    private open class FakeSession : SshClientSession {
        // Replay keeps a drop that lands before the host's watcher subscribes.
        private val dropped = MutableSharedFlow<Throwable?>(replay = 1, extraBufferCapacity = 8)
        override val disconnected: Flow<Throwable?> = dropped
        val disconnects = AtomicInteger()
        val transports = CopyOnWriteArrayList<FakeTransport>()
        val openedSizes = CopyOnWriteArrayList<TerminalSize>()

        override suspend fun openTerminal(size: TerminalSize): TerminalTransport {
            openedSizes += size
            return FakeTransport().also(transports::add)
        }

        override suspend fun readOsRelease() = null

        override suspend fun openSftp(): SshFileStore = throw UnsupportedOperationException()

        override suspend fun disconnect() {
            disconnects.incrementAndGet()
        }

        /** The connection dropping, as the client reports it to its watchers. */
        fun drop() {
            dropped.tryEmit(IllegalStateException("connection lost"))
        }
    }

    /**
     * A session whose channel opens fail fast twice, then stall inside the last attempt
     * until [release] — and report the stall's end as a plain failure even when the job was
     * cancelled meanwhile, the way cbssh's swallowed CancellationException surfaces.
     */
    private class StallSession : FakeSession() {
        val gate = CompletableDeferred<Unit>()
        val openCalls = AtomicInteger()

        override suspend fun openTerminal(size: TerminalSize): TerminalTransport {
            if (openCalls.incrementAndGet() < 3) {
                throw SshConnectException(SshConnectException.Kind.Session, "refused")
            }
            try {
                gate.await()
            } catch (e: CancellationException) {
                withContext(NonCancellable) { gate.await() }
            }
            throw SshConnectException(SshConnectException.Kind.Session, "refused")
        }

        fun release() {
            gate.complete(Unit)
        }
    }

    /** One shell channel; [exit] reports the remote shell's exit status. */
    private class FakeTransport : TerminalTransport {
        private val _exitStatus = MutableStateFlow<Int?>(null)
        override val exitStatus: StateFlow<Int?> = _exitStatus
        private val _output = MutableSharedFlow<ByteArray>(extraBufferCapacity = 8)
        override val output: Flow<ByteArray> = _output
        val closes = AtomicInteger()

        override suspend fun write(bytes: ByteArray) = Unit
        override fun resize(size: TerminalSize) = Unit
        override fun close() {
            closes.incrementAndGet()
        }

        fun exit(code: Int) {
            _exitStatus.value = code
        }
    }

    /** The host under test plus the fakes its injected lambdas call. */
    private inner class Fixture {
        val serviceStarts = AtomicInteger()
        val authNeeded = CopyOnWriteArrayList<String>()
        val made = CopyOnWriteArrayList<FakeSession>()
        var connectImpl: suspend (SshHost, SshConnectCallbacks) -> SshClientSession =
            { _, _ -> FakeSession().also(made::add) }
        val host = SshSessionHost(
            startService = { serviceStarts.incrementAndGet() },
            connect = { h, callbacks -> connectImpl(h, callbacks) },
        ).also { it.resolveHost = { id -> sshHost.takeIf { host -> host.id == id } } }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 20_000, ready: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!ready()) delay(25)
        }
    }

    private fun connectionOf(host: SshSessionHost, id: String): SshConnection =
        host.records.value.single { it.id == id }.connection

    @Test(timeout = 30_000)
    fun `a successful reconnect drops the replaced client, not the new one`() = runBlocking {
        val f = Fixture()
        val id = f.host.open(sshHost, null, keyStore)!!
        awaitTrue { connectionOf(f.host, id) == SshConnection.Connected }
        val first = f.made.single()

        first.drop()
        // The loop sleeps before each attempt; the second client must serve the channel.
        awaitTrue { f.made.size >= 2 }
        awaitTrue { connectionOf(f.host, id) == SshConnection.Connected }

        val second = f.made[1]
        // The replaced client disconnects off the swap's lock; give a wrong target time to show.
        awaitTrue { first.disconnects.get() == 1 }
        delay(300)
        assertEquals(0, second.disconnects.get())
    }

    /**
     * The first channel opens at the placeholder size; a reconnect asks for the size the
     * surface last reported, so the remote pty is right before the first window-change.
     */
    @Test(timeout = 30_000)
    fun `a reconnect opens its channel at the size the surface last reported`() = runBlocking {
        val f = Fixture()
        val id = f.host.open(sshHost, null, keyStore)!!
        val first = f.made.single()
        // The entry reads Connected before its channel job runs; the open itself is the signal.
        awaitTrue { first.openedSizes.isNotEmpty() }
        assertEquals(TerminalSize(80, 24), first.openedSizes.single())

        val size = TerminalSize(columns = 100, rows = 40, widthPixels = 800, heightPixels = 600)
        f.host.transport(id)!!.resize(size)

        first.drop()
        awaitTrue { f.made.size >= 2 }
        awaitTrue { f.made[1].openedSizes.isNotEmpty() }
        assertEquals(size, f.made[1].openedSizes.single())
    }

    @Test(timeout = 30_000)
    fun `the foreground service starts again when sessions return after zero`() = runBlocking {
        val f = Fixture()
        val first = f.host.open(sshHost, null, keyStore)!!
        awaitTrue { f.host.runningCount.value == 1 }
        assertEquals(1, f.serviceStarts.get())

        f.host.close(first)
        awaitTrue { f.host.runningCount.value == 0 }

        val second = f.host.open(sshHost, null, keyStore)!!
        awaitTrue { f.host.runningCount.value == 1 }
        assertEquals(2, f.serviceStarts.get())
    }

    @Test(timeout = 30_000)
    fun `session numbers never repeat on the same host`() = runBlocking {
        val f = Fixture()
        val id1 = f.host.open(sshHost, null, keyStore)!!
        val id2 = f.host.open(sshHost, null, keyStore)!!
        f.host.close(id1)
        val id3 = f.host.open(sshHost, null, keyStore)!!

        val numbers = f.host.records.value.associate { it.id to it.number }
        assertEquals(3, numbers.getValue(id3))
        assertEquals(setOf(2, 3), numbers.values.toSet())
    }

    /** Closing the highest-numbered session must not let the next one reuse its number. */
    @Test(timeout = 30_000)
    fun `a session number is not reused after the highest one closes`() = runBlocking {
        val f = Fixture()
        val id1 = f.host.open(sshHost, null, keyStore)!!
        val id2 = f.host.open(sshHost, null, keyStore)!!
        f.host.close(id2)
        val id3 = f.host.open(sshHost, null, keyStore)!!

        val numbers = f.host.records.value.associate { it.id to it.number }
        assertEquals(1, numbers.getValue(id1))
        assertEquals(3, numbers.getValue(id3))
    }

    @Test(timeout = 60_000)
    fun `a channel exit racing its setup still ends the session`() = runBlocking {
        val f = Fixture()
        // The exit lands while the channel setup is still in flight; the session must end
        // all the same — a late setup completion may not resurrect it.
        repeat(200) {
            val id = f.host.open(sshHost, null, keyStore)!!
            val session = f.made.last()
            awaitTrue { session.transports.isNotEmpty() }
            session.transports.single().exit(0)
            awaitTrue { connectionOf(f.host, id) == SshConnection.Ended }
            f.host.close(id)
        }
    }

    /**
     * The old channel job, cancelled mid-open by a client swap, must not publish
     * Disconnected over the connection that replaced it.
     */
    @Test(timeout = 30_000)
    fun `a channel job cancelled mid-open cannot mark the new connection down`() = runBlocking {
        val f = Fixture()
        val stalled = StallSession()
        f.connectImpl = { _, _ -> stalled.also(f.made::add) }
        val id = f.host.open(sshHost, null, keyStore)!!
        awaitTrue { stalled.openCalls.get() == 3 }

        // The re-login swaps in a healthy client while the old channel job still waits.
        val healthy = FakeSession().also(f.made::add)
        assertTrue(f.host.adoptClient(id, healthy, null, keyStore))
        awaitTrue { connectionOf(f.host, id) == SshConnection.Connected }

        stalled.release()
        // The dead job's last failure lands after the swap; give it time to misbehave.
        delay(500)
        assertEquals(SshConnection.Connected, connectionOf(f.host, id))
    }

    @Test(timeout = 30_000)
    fun `reconnect clears the cached password when the host endpoint changed`() = runBlocking {
        val f = Fixture()
        val id = f.host.open(sshHost, "old-secret", keyStore)!!
        awaitTrue { connectionOf(f.host, id) == SshConnection.Connected }
        val first = f.made.single()

        val seenPasswords = CopyOnWriteArrayList<String?>()
        f.connectImpl = { _, callbacks ->
            seenPasswords += callbacks.password()
            FakeSession().also(f.made::add)
        }
        val movedHost = sshHost.copy(address = "new-host.example.com")
        f.host.resolveHost = { hostId -> movedHost.takeIf { it.id == hostId } }

        first.drop()
        awaitTrue { seenPasswords.isNotEmpty() }
        assertEquals(listOf<String?>(null), seenPasswords)
    }

    /**
     * [SshSessionHost.openOrThrow] is [open] without the null fold: the connect failure
     * reaches the caller as the [SshConnectException] it was, while [open] keeps answering
     * null for the same failure.
     */
    @Test(timeout = 30_000)
    fun `openOrThrow reports the connect failure open folds into null`() = runBlocking {
        val f = Fixture()
        f.connectImpl = { _, _ ->
            throw SshConnectException(SshConnectException.Kind.AuthFailed, "refused")
        }

        try {
            f.host.openOrThrow(sshHost, null, keyStore)
            fail("expected SshConnectException")
        } catch (e: SshConnectException) {
            assertEquals(SshConnectException.Kind.AuthFailed, e.kind)
        }
        assertNull(f.host.open(sshHost, null, keyStore))
    }

    /** The remembered-password slot feeds exactly what a silent connect's callback answers. */
    @Test(timeout = 30_000)
    fun `remembered passwords feed the silent handshake until forgotten`() = runBlocking {
        val f = Fixture()
        val seen = CopyOnWriteArrayList<String?>()
        f.connectImpl = { _, callbacks ->
            seen += callbacks.password()
            FakeSession().also(f.made::add)
        }

        assertNull(f.host.rememberedPassword("h1"))
        f.host.rememberPassword("h1", "s3cret")
        val id = f.host.open(sshHost, f.host.rememberedPassword("h1"), keyStore)!!
        awaitTrue { connectionOf(f.host, id) == SshConnection.Connected }
        assertEquals(listOf<String?>("s3cret"), seen)

        f.host.forgetPassword("h1")
        assertNull(f.host.rememberedPassword("h1"))
    }
}
