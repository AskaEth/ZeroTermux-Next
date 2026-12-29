package dev.zerotermux.environment.data

import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Plugin writers (resident programs, one-shot and background scripts) hold an id while
 * they may write into its tree. An export hold refuses new writers atomically and
 * [ExportGate.awaitWrites] waits out the ones already in flight, so a pack never reads
 * a tree a plugin process is still writing.
 */
class ExportGateWritesTest {

    @Test
    fun `a writer cannot start while its environment is held for export`() {
        val id = 601L
        val hold = ExportGate.tryBeginWrite(id)
        assertNotNull(hold)
        ExportGate.begin(id)
        try {
            assertNull(ExportGate.tryBeginWrite(id))
            assertTrue(id in ExportGate.writingIds.value)
        } finally {
            ExportGate.end(id)
        }
        // The export hold is the only refusal: writers may overlap each other, and
        // once the hold lifts a new writer starts even while an older hold lingers —
        // the pack is over, so nothing is being read any more.
        val again = ExportGate.tryBeginWrite(id)
        assertNotNull(again)
        again!!.close()
        hold!!.close()
        assertFalse(id in ExportGate.writingIds.value)
    }

    @Test
    fun `each writer hold releases independently`() {
        val id = 602L
        val first = ExportGate.tryBeginWrite(id)!!
        val second = ExportGate.tryBeginWrite(id)!!
        first.close()
        assertTrue(id in ExportGate.writingIds.value)
        second.close()
        assertFalse(id in ExportGate.writingIds.value)
    }

    @Test
    fun `a writer hold closes idempotently`() {
        val id = 603L
        val hold = ExportGate.tryBeginWrite(id)!!
        hold.close()
        hold.close()
        assertFalse(id in ExportGate.writingIds.value)
        ExportGate.tryBeginWrite(id)!!.close()
        assertFalse(id in ExportGate.writingIds.value)
    }

    @Test
    fun `an exclusive package hold refuses writers like an export does`() {
        val id = 604L
        ExportGate.beginExclusive()
        try {
            assertNull(ExportGate.tryBeginWrite(id))
        } finally {
            ExportGate.endExclusive()
        }
        val hold = ExportGate.tryBeginWrite(id)
        assertNotNull(hold)
        hold!!.close()
    }

    @Test
    fun `awaitWrites runs the drains then returns once they released the writers`() = runBlocking {
        val id = 605L
        val hold = ExportGate.tryBeginWrite(id)!!
        var drainedWith: Set<Long>? = null
        // A drain stands in for the program host stopping its instances: it closes
        // the writer hold the way a terminated process would. The remover keeps the
        // drain from leaking into the other tests sharing this gate.
        val removeDrain = ExportGate.addWriteDrain { ids ->
            if (id in ids) {
                drainedWith = ids
                hold.close()
            }
        }
        ExportGate.begin(id)
        try {
            withTimeout(5_000) { ExportGate.awaitWrites(setOf(id)) }
            assertTrue(drainedWith == setOf(id))
        } finally {
            removeDrain()
            ExportGate.end(id)
            hold.close()
        }
    }

    @Test
    fun `awaitWrites suspends until every writer of the id is gone`() = runBlocking {
        val id = 606L
        val first = ExportGate.tryBeginWrite(id)!!
        val second = ExportGate.tryBeginWrite(id)!!
        ExportGate.begin(id)
        try {
            val waiting = async { ExportGate.awaitWrites(setOf(id)) }
            yield()
            assertFalse(waiting.isCompleted)
            first.close()
            yield()
            assertFalse(waiting.isCompleted)
            second.close()
            withTimeout(5_000) { waiting.await() }
        } finally {
            ExportGate.end(id)
            first.close()
            second.close()
        }
        assertFalse(id in ExportGate.writingIds.value)
    }

    @Test
    fun `writers of other environments do not hold the wait`() = runBlocking {
        val id = 607L
        val other = 608L
        val foreign = ExportGate.tryBeginWrite(other)!!
        ExportGate.begin(id)
        try {
            withTimeout(5_000) { ExportGate.awaitWrites(setOf(id)) }
            assertTrue(other in ExportGate.writingIds.value)
        } finally {
            ExportGate.end(id)
            foreign.close()
        }
    }

    @Test
    fun `awaitWrites with nothing writing returns at once`() = runBlocking {
        val id = 609L
        ExportGate.begin(id)
        try {
            withTimeout(5_000) { ExportGate.awaitWrites(setOf(id)) }
        } finally {
            ExportGate.end(id)
        }
    }

    @Test
    fun `a cancelled wait leaves the writer holds alone`() = runBlocking {
        val id = 610L
        val hold = ExportGate.tryBeginWrite(id)!!
        ExportGate.begin(id)
        try {
            val waiting = async { ExportGate.awaitWrites(setOf(id)) }
            yield()
            waiting.cancel()
            waiting.join()
            assertTrue(waiting.isCancelled)
            // The export was cancelled; the writer still owns its hold and must close it.
            assertTrue(id in ExportGate.writingIds.value)
            hold.close()
            assertFalse(id in ExportGate.writingIds.value)
        } finally {
            ExportGate.end(id)
            hold.close()
        }
    }

    @Test
    fun `awaitWrites refuses the pack when a writer outlives the drain bound`() = runBlocking {
        val id = 611L
        // Nobody ever closes this hold: the process it stands for could not be
        // confirmed dead, so the pack must fail instead of reading the live tree.
        val hold = ExportGate.tryBeginWrite(id)!!
        ExportGate.begin(id)
        try {
            try {
                ExportGate.awaitWrites(setOf(id), timeoutMs = 200)
                fail("awaitWrites must refuse while a writer is still alive")
            } catch (e: ExportGate.WritersBusyException) {
                assertTrue(e is IOException)
                assertTrue(id.toString() in (e.message ?: ""))
            }
            // The refusal released nothing: the writer still owns its hold.
            assertTrue(id in ExportGate.writingIds.value)
        } finally {
            ExportGate.end(id)
            hold.close()
        }
    }

    @Test
    fun `a wait cancelled mid-drain can be retried once the writers are gone`() = runBlocking {
        val id = 612L
        val hold = ExportGate.tryBeginWrite(id)!!
        // A drain that only finishes when the test lets it: cancelling the wait must
        // not leave it half-stopped or swallow the cancellation.
        val removeDrain = ExportGate.addWriteDrain { ids ->
            if (id in ids) delay(60_000)
        }
        ExportGate.begin(id)
        try {
            val waiting = async { ExportGate.awaitWrites(setOf(id), timeoutMs = 5_000) }
            yield()
            waiting.cancel()
            waiting.join()
            assertTrue(waiting.isCancelled)
            assertTrue(id in ExportGate.writingIds.value)
            // Once the writer is gone a fresh wait drains at once — the cancelled
            // one released no hold and blocked nothing behind it.
            removeDrain()
            hold.close()
            withTimeout(5_000) { ExportGate.awaitWrites(setOf(id), timeoutMs = 5_000) }
        } finally {
            removeDrain()
            ExportGate.end(id)
            hold.close()
        }
    }

    @Test
    fun `a drain's own failure reaches the caller`() = runBlocking {
        val id = 613L
        val failure = IllegalStateException("drain broke")
        val removeDrain = ExportGate.addWriteDrain { throw failure }
        try {
            try {
                ExportGate.awaitWrites(setOf(id), timeoutMs = 5_000)
                fail("the drain's failure must propagate")
            } catch (e: IllegalStateException) {
                // Coroutine stack-trace recovery may hand the caller a same-type
                // copy of the thrown exception; the original stays reachable as
                // the copy's cause, so identity cannot be relied on across it.
                assertEquals(failure.javaClass, e.javaClass)
                assertEquals(failure.message, e.message)
                assertTrue(generateSequence<Throwable>(e) { it.cause }.any { it === failure })
            }
        } finally {
            removeDrain()
        }
    }
}
