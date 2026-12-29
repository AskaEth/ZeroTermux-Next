package dev.zerotermux.terminal.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.terminal.TerminalSize
import dev.zerotermux.terminal.TerminalTransport
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The session host's reaping rule, driven by scripted transports instead of a pty: a close
 * request ends the shell but the environment stays protected — in [SessionHost.liveEnvironmentIds]
 * and the running count — until the transport's own `exitStatus` reports the exit. These are
 * the cases a backup, clone, delete or restart races: the old code dropped the protection the
 * moment close was requested, so file work could start while the child was still writing. A
 * same-id respawn is refused until the old child is reaped — overwriting its bookkeeping
 * would let a fast-exiting new process free the environment while the old one still lives.
 */
class SessionHostTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val spawned = ConcurrentLinkedQueue<SpawnedProcess>()
    private lateinit var host: SessionHost
    private var nextPid = 100

    private val spec = LaunchSpec(
        executable = "/fake/engine",
        arguments = emptyList(),
        environment = emptyMap(),
        workingDirectory = "/",
    )

    private fun newHost(exitWaitMs: Long = 5_000) {
        host = SessionHost(
            filesDir = temporaryFolder.root,
            filesPresent = { true },
            specFor = { _, _, _, _ -> spec },
            defaultsFor = { _, _ -> null },
            spawnProcess = { _, _ -> spawned.remove() },
            startService = {},
            exitWaitMs = exitWaitMs,
        )
    }

    private fun queue(vararg transports: FakeTransport) {
        transports.forEach { spawned.add(SpawnedProcess(it, nextPid++)) }
    }

    private fun environment(id: Long = 1) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Termux,
        runtime = RuntimeKind.Termux,
        storageBytes = null,
        status = EnvironmentStatus.Stopped,
    )

    private fun session(id: Long, environmentId: Long) = TerminalSession(
        id = id,
        environmentId = environmentId,
        number = id.toInt(),
        directory = "/",
        lastCommand = null,
        lastActiveAt = 0,
    )

    private fun awaitWhat(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 2_000L * 1_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for $description")
            Thread.sleep(5)
        }
    }

    @Test
    fun `close keeps the environment protected until the process is reaped`() {
        newHost()
        val fake = FakeTransport()
        queue(fake)
        val env = environment()
        val s = session(10, env.id)
        host.transport(s, env, null)
        assertEquals(setOf(env.id), host.liveEnvironmentIds())

        host.close(s.id)
        assertTrue(fake.closed.get())
        // The child has not been reaped yet: the environment must still count as live.
        assertEquals(setOf(env.id), host.liveEnvironmentIds())

        fake.exit(0)
        awaitWhat("the environment to be released") { host.liveEnvironmentIds().isEmpty() }
    }

    @Test
    fun `stop keeps the environment protected until the shell is reaped`() {
        newHost()
        val fake = FakeTransport()
        queue(fake)
        val env = environment()
        val s = session(10, env.id)
        host.transport(s, env, null)

        host.stop(s.id)
        assertTrue(fake.closed.get())
        assertTrue(host.isStopped(s.id))
        assertEquals(setOf(env.id), host.liveEnvironmentIds())

        fake.exit(0)
        awaitWhat("the environment to be released") { host.liveEnvironmentIds().isEmpty() }
        // The stopped transport stays so reopening the tab cannot spawn a shell.
        assertTrue(host.isStopped(s.id))
    }

    @Test
    fun `retain closes stale sessions but keeps their environments until reaped`() {
        newHost()
        val keep = FakeTransport()
        val stale = FakeTransport()
        queue(keep, stale)
        val env = environment()
        val kept = session(10, env.id)
        val dropped = session(11, env.id)
        host.transport(kept, env, null)
        host.transport(dropped, env, null)

        host.retain(setOf(kept.id))
        assertTrue(stale.closed.get())
        assertEquals(setOf(env.id), host.liveEnvironmentIds())

        stale.exit(0)
        awaitWhat("the stale session to be reaped") { host.runningCount.value == 1 }
        assertEquals(setOf(env.id), host.liveEnvironmentIds())

        keep.exit(0)
        awaitWhat("the environment to be released") { host.liveEnvironmentIds().isEmpty() }
    }

    @Test
    fun `two sessions share the environment protection until each is reaped`() {
        newHost()
        val first = FakeTransport()
        val second = FakeTransport()
        queue(first, second)
        val env = environment()
        val s1 = session(10, env.id)
        val s2 = session(11, env.id)
        host.transport(s1, env, null)
        host.transport(s2, env, null)

        host.close(s1.id)
        assertEquals(setOf(env.id), host.liveEnvironmentIds())

        first.exit(0)
        awaitWhat("the first session to be reaped") { host.runningCount.value == 1 }
        assertEquals(setOf(env.id), host.liveEnvironmentIds())

        second.exit(0)
        awaitWhat("the environment to be released") { host.liveEnvironmentIds().isEmpty() }
    }

    @Test
    fun `closeAndWait timeout does not release the environment early`() {
        newHost(exitWaitMs = 50)
        val fake = FakeTransport()
        queue(fake)
        val env = environment()
        val s = session(10, env.id)
        host.transport(s, env, null)

        assertFalse(runBlocking { host.closeAndWait(s.id) })
        assertTrue(fake.closed.get())
        assertEquals(setOf(env.id), host.liveEnvironmentIds())

        // A retry while the child is still dying waits on the same reap and times out too.
        assertFalse(runBlocking { host.closeAndWait(s.id) })
        assertEquals(setOf(env.id), host.liveEnvironmentIds())

        // The natural exit still releases it, and a later call finds nothing to wait for.
        fake.exit(0)
        awaitWhat("the environment to be released") { host.liveEnvironmentIds().isEmpty() }
        assertTrue(runBlocking { host.closeAndWait(s.id) })
    }

    @Test
    fun `concurrent closeAndWait calls both wait for the reap`() {
        newHost()
        val fake = FakeTransport()
        queue(fake)
        val env = environment()
        val s = session(10, env.id)
        host.transport(s, env, null)

        runBlocking {
            val first = async { host.closeAndWait(s.id) }
            val second = async { host.closeAndWait(s.id) }
            delay(50)
            // Both wait on the same reap; the environment stays protected until it lands.
            assertEquals(setOf(env.id), host.liveEnvironmentIds())
            fake.exit(0)
            assertTrue(first.await())
            assertTrue(second.await())
        }
        awaitWhat("the environment to be released") { host.liveEnvironmentIds().isEmpty() }
    }

    @Test
    fun `a late exit watcher cannot clear the session's new process`() {
        newHost()
        val first = FakeTransport()
        val second = FakeTransport()
        queue(first, second)
        val env = environment()
        val s = session(10, env.id)
        host.transport(s, env, null)

        // The exit is reported but the watcher may not have run yet; stop() releases the
        // bookkeeping itself, and ensure() then books the fresh process. The old
        // watcher's late markStopped must not clear the new process's protection.
        first.exit(0)
        host.stop(s.id)
        assertTrue(host.ensure(s, env, null) { _, _ -> })

        // Let the old process's exit watcher run; the new process must keep everything.
        Thread.sleep(100)
        assertEquals(setOf(env.id), host.liveEnvironmentIds())
        assertEquals(setOf(s.id), host.pids().keys)
        assertEquals(1, host.runningCount.value)
        assertFalse(host.isStopped(s.id))

        second.exit(0)
        awaitWhat("the environment to be released") { host.liveEnvironmentIds().isEmpty() }
    }

    @Test
    fun `ensure refuses a same-id restart until the old process is reaped`() {
        newHost()
        val first = FakeTransport()
        val second = FakeTransport()
        queue(first, second)
        val env = environment()
        val s = session(10, env.id)
        host.transport(s, env, null)
        host.stop(s.id)

        // The old child's exit has not arrived: ensure must refuse the same-id restart
        // rather than overwrite live bookkeeping — a fast-exiting new process would
        // otherwise free the environment while the old one is still alive.
        assertFalse(host.ensure(s, env, null) { _, _ -> })
        assertEquals(1, spawned.size)
        assertEquals(setOf(env.id), host.liveEnvironmentIds())
        assertEquals(1, host.runningCount.value)

        first.exit(0)
        awaitWhat("the old process to be reaped") { host.liveEnvironmentIds().isEmpty() }

        assertTrue(host.ensure(s, env, null) { _, _ -> })
        assertFalse(host.isStopped(s.id))
        assertEquals(setOf(env.id), host.liveEnvironmentIds())

        second.exit(0)
        awaitWhat("the environment to be released") { host.liveEnvironmentIds().isEmpty() }
    }

    @Test
    fun `attaching a closed session waits for the old child's reap`() {
        newHost()
        val first = FakeTransport()
        val second = FakeTransport()
        queue(first, second)
        val env = environment()
        val s = session(10, env.id)
        host.transport(s, env, null)
        host.close(s.id)

        // sessions is detached but the child is still dying: the attach gets an ended
        // transport and no same-id process is booked over the old one's bookkeeping.
        val refused = host.transport(s, env, null)
        assertEquals(1, refused?.exitStatus?.value)
        assertEquals(1, spawned.size)
        assertEquals(setOf(env.id), host.liveEnvironmentIds())
        assertEquals(1, host.runningCount.value)

        first.exit(0)
        awaitWhat("the old process to be reaped") { host.liveEnvironmentIds().isEmpty() }

        assertTrue(host.transport(s, env, null) === second)
        assertEquals(0, spawned.size)
        assertEquals(setOf(env.id), host.liveEnvironmentIds())

        second.exit(0)
        awaitWhat("the environment to be released") { host.liveEnvironmentIds().isEmpty() }
    }

    @Test
    fun `stop on a detached session keeps the environment protected until the reap`() {
        newHost(exitWaitMs = 50)
        val fake = FakeTransport()
        queue(fake)
        val env = environment()
        val s = session(10, env.id)
        host.transport(s, env, null)
        host.close(s.id)

        // sessions is detached; stop() then plants the already-ended FailedTransport.
        // That record is not the child: it must neither free the environment nor let
        // closeAndWait succeed while the real process is still dying.
        host.stop(s.id)
        assertEquals(setOf(env.id), host.liveEnvironmentIds())
        assertEquals(1, host.runningCount.value)
        assertTrue(host.isStopped(s.id))
        assertFalse(runBlocking { host.closeAndWait(s.id) })
        assertEquals(setOf(env.id), host.liveEnvironmentIds())

        fake.exit(0)
        awaitWhat("the environment to be released") { host.liveEnvironmentIds().isEmpty() }
        assertTrue(runBlocking { host.closeAndWait(s.id) })
    }

    @Test
    fun `override onEnd fires exactly once across close and reap`() {
        newHost()
        val fake = FakeTransport()
        queue(fake)
        var ends = 0
        val env = environment()
        val s = session(10, env.id)
        host.setOverride(s.id, SessionOverride(spec) { ends++ })
        host.transport(s, env, null)

        host.close(s.id)
        assertEquals(1, ends)
        fake.exit(0)
        awaitWhat("the environment to be released") { host.liveEnvironmentIds().isEmpty() }
        assertEquals(1, ends)
    }

    @Test
    fun `override onEnd fires when the process exits on its own`() {
        newHost()
        val fake = FakeTransport()
        queue(fake)
        var ends = 0
        val env = environment()
        val s = session(10, env.id)
        host.setOverride(s.id, SessionOverride(spec) { ends++ })
        host.transport(s, env, null)

        fake.exit(0)
        awaitWhat("the environment to be released") { host.liveEnvironmentIds().isEmpty() }
        assertEquals(1, ends)
    }

    @Test
    fun `a session without a process never waits`() {
        newHost(exitWaitMs = 50)
        val env = environment()
        val s = session(10, env.id)
        // stop() on a never-attached session plants the already-ended transport.
        host.stop(s.id)
        assertTrue(host.isStopped(s.id))
        assertTrue(runBlocking { host.closeAndWait(s.id) })
        assertTrue(host.liveEnvironmentIds().isEmpty())
    }

    /** A transport whose exit the test scripts; close() only records that it was asked. */
    private class FakeTransport : TerminalTransport {
        private val status = MutableStateFlow<Int?>(null)
        override val output: Flow<ByteArray> = emptyFlow()
        override val exitStatus: StateFlow<Int?> = status
        val closed = AtomicBoolean(false)

        override suspend fun write(bytes: ByteArray) = Unit
        override fun resize(size: TerminalSize) = Unit
        override fun close() {
            closed.set(true)
        }

        fun exit(code: Int = 0) {
            status.value = code
        }
    }
}
