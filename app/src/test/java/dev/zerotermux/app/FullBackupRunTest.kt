package dev.zerotermux.app

import dev.zerotermux.environment.data.ExportGate
import dev.zerotermux.fullbackup.FullBackupError
import dev.zerotermux.fullbackup.FullBackupImportStage
import dev.zerotermux.fullbackup.FullBackupState
import dev.zerotermux.fullbackup.keepsRunHolds
import dev.zerotermux.sync.data.SyncBackupGate
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The full package run's cancel and restart edges that run without Android: the
 * writer drain's cancel-versus-timeout race, the relaunch refusal contract and the
 * states that keep the run's holds. The controller itself needs a device; these pin
 * the pieces it delegates to.
 */
class FullBackupRunTest {

    // -- awaitBackupWrites ----------------------------------------------------

    @Test
    fun `writers that outlive the drain bound fail the run`() = runBlocking {
        val id = 701L
        // Nobody ever closes this hold: the process it stands for could not be
        // confirmed dead, so the run must fail instead of reading the live tree.
        val hold = ExportGate.tryBeginWrite(id)!!
        ExportGate.begin(id)
        try {
            try {
                awaitBackupWrites(setOf(id), CompletableDeferred(), timeoutMs = 200) { false }
                fail("a writer that never leaves must fail the run")
            } catch (e: ExportGate.WritersBusyException) {
                assertTrue(e is IOException)
            }
            // The refusal released nothing: the writer still owns its hold.
            assertTrue(id in ExportGate.writingIds.value)
        } finally {
            ExportGate.end(id)
            hold.close()
        }
    }

    @Test
    fun `a cancel already asked wins over the drain bound`() = runBlocking {
        val id = 702L
        val hold = ExportGate.tryBeginWrite(id)!!
        ExportGate.begin(id)
        try {
            try {
                awaitBackupWrites(setOf(id), CompletableDeferred(), timeoutMs = 200) { true }
                fail("the cancel must win the timeout race")
            } catch (e: CancellationException) {
                // Expected: the run takes the ordinary cancel path, not a failure.
            }
        } finally {
            ExportGate.end(id)
            hold.close()
        }
    }

    @Test
    fun `cancelling the coroutine wakes the writer wait at once`() = runBlocking {
        val id = 703L
        val hold = ExportGate.tryBeginWrite(id)!!
        ExportGate.begin(id)
        try {
            val waiting = async { awaitBackupWrites(setOf(id), CompletableDeferred(), timeoutMs = 60_000) { false } }
            yield()
            assertFalse(waiting.isCompleted)
            waiting.cancel()
            waiting.join()
            assertTrue(waiting.isCancelled)
            // The writer still owns its hold; the cancelled wait released nothing.
            assertTrue(id in ExportGate.writingIds.value)
            hold.close()
        } finally {
            ExportGate.end(id)
            hold.close()
        }
    }

    @Test
    fun `a cancel asked during the drain wakes the wait`() = runBlocking {
        val id = 705L
        val hold = ExportGate.tryBeginWrite(id)!!
        ExportGate.begin(id)
        val asked = AtomicBoolean(false)
        val signal = CompletableDeferred<Unit>()
        try {
            val waiting = async { awaitBackupWrites(setOf(id), signal, timeoutMs = 60_000) { asked.get() } }
            yield()
            asked.set(true)
            signal.complete(Unit)
            withTimeout(5_000) { waiting.join() }
            assertTrue(waiting.isCancelled)
            // The writer still owns its hold; the woken wait released nothing.
            assertTrue(id in ExportGate.writingIds.value)
        } finally {
            ExportGate.end(id)
            hold.close()
        }
    }

    @Test
    fun `a drained writer set lets the run continue`() = runBlocking {
        val id = 704L
        val hold = ExportGate.tryBeginWrite(id)!!
        // A drain stands in for the program host stopping its instances: it closes
        // the writer hold the way a terminated process would.
        val removeDrain = ExportGate.addWriteDrain { ids ->
            if (id in ids) hold.close()
        }
        ExportGate.begin(id)
        try {
            awaitBackupWrites(setOf(id), CompletableDeferred(), timeoutMs = 5_000) { false }
        } finally {
            removeDrain()
            ExportGate.end(id)
            hold.close()
        }
    }

    // -- awaitOrCancel ---------------------------------------------------------

    @Test
    fun `a cancel asked during a never-ending wait wakes it`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val signal = CompletableDeferred<Unit>()
        val waiting = async { awaitOrCancel(signal) { gate.await() } }
        yield()
        signal.complete(Unit)
        withTimeout(5_000) { waiting.join() }
        assertTrue(waiting.isCancelled)
    }

    @Test
    fun `a cancel asked before the wait ends it without running`() = runBlocking {
        val signal = CompletableDeferred<Unit>().apply { complete(Unit) }
        try {
            awaitOrCancel(signal) { fail("the wait must not run once the cancel is asked") }
            fail("the cancel must end the wait")
        } catch (e: CancellationException) {
            // Expected: the run takes the ordinary cancel path.
        }
    }

    @Test
    fun `a wait that finished still reports its result`() = runBlocking {
        val result = awaitOrCancel(CompletableDeferred()) { 42 }
        assertEquals(42, result)
    }

    @Test
    fun `a cancel landing on a held gate wait still frees the mutex`() = runBlocking {
        // An automatic sync holds the gate; the package run queues behind it, takes the
        // mutex, and is cancelled before the take is reported. The mark inside the wait
        // must still reach the release, or every later run and sync waits forever.
        SyncBackupGate.holdForBackup()
        val signal = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var gateHeld = false
        val run = async {
            try {
                awaitOrCancel(signal) {
                    SyncBackupGate.holdForBackup()
                    gateHeld = true
                    started.complete(Unit)
                    awaitCancellation()
                }
            } finally {
                if (gateHeld) SyncBackupGate.releaseBackup()
            }
        }
        // The sync ends and the cancel lands while the queued wait holds the mutex.
        SyncBackupGate.releaseBackup()
        withTimeout(5_000) { started.await() }
        signal.complete(Unit)
        withTimeout(5_000) { run.join() }
        assertTrue(run.isCancelled)
        // The mutex is free again: the next gate wait succeeds at once.
        withTimeout(5_000) { SyncBackupGate.holdForBackup() }
        SyncBackupGate.releaseBackup()
    }

    // -- relaunch refusal -------------------------------------------------------

    @Test
    fun `an accepted launch reports no refusal`() {
        assertNull(launchRefusal { })
    }

    @Test
    fun `a security refusal is reported, not thrown`() {
        val refusal = launchRefusal { throw SecurityException("denied") }
        assertTrue(refusal is SecurityException)
    }

    @Test
    fun `an unexpected launch failure still propagates`() {
        try {
            launchRefusal { throw IllegalStateException("bug") }
            fail("only launch refusals are swallowed")
        } catch (e: IllegalStateException) {
            // Expected: a failure that is not a refusal is a bug, not a retry.
        }
    }

    // -- holds across the restart boundary --------------------------------------

    @Test
    fun `only the committed restart states keep the run's holds`() {
        assertTrue(FullBackupState.Restarting.keepsRunHolds)
        assertTrue(FullBackupState.RestartUnavailable.keepsRunHolds)
        assertFalse(FullBackupState.Idle.keepsRunHolds)
        assertFalse(FullBackupState.Exporting(progress = null, cancelling = false).keepsRunHolds)
        assertFalse(
            FullBackupState.Importing(FullBackupImportStage.Unpacking, progress = null, cancelling = false)
                .keepsRunHolds,
        )
        assertFalse(FullBackupState.ImportFailed(FullBackupError.Storage).keepsRunHolds)
    }
}
