package dev.zerotermux.sync.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gate [SyncBackupGate] serializes the automatic sync's run against a full data
 * package's export or import: the backup waits out a run in flight, the automatic check
 * is skipped while a package holds the gate, and every exit path — finish, failure,
 * cancellation — frees it again.
 */
class SyncBackupGateTest {

    @Test(timeout = 30_000)
    fun `an automatic check is skipped while a backup holds the gate`() = runBlocking {
        SyncBackupGate.holdForBackup()
        try {
            var ran = false
            SyncBackupGate.tryAutoSync { ran = true }
            assertFalse(ran)
        } finally {
            SyncBackupGate.releaseBackup()
        }

        var ran = false
        SyncBackupGate.tryAutoSync { ran = true }
        assertTrue(ran)
    }

    @Test(timeout = 30_000)
    fun `a backup waits for an in-flight automatic sync`() = runBlocking {
        val events = mutableListOf<String>()
        val entered = CompletableDeferred<Unit>()
        val finishAuto = CompletableDeferred<Unit>()
        val auto = async {
            SyncBackupGate.tryAutoSync {
                events += "auto-start"
                entered.complete(Unit)
                finishAuto.await()
                events += "auto-end"
            }
        }
        entered.await()

        val backup = launch {
            SyncBackupGate.holdForBackup()
            try {
                events += "backup"
            } finally {
                SyncBackupGate.releaseBackup()
            }
        }

        // The automatic run is still in flight: the backup cannot be inside the gate.
        kotlinx.coroutines.yield()
        assertEquals(listOf("auto-start"), events)

        finishAuto.complete(Unit)
        withTimeout(5_000) { backup.join() }
        auto.await()
        assertEquals(listOf("auto-start", "auto-end", "backup"), events)
    }

    @Test(timeout = 30_000)
    fun `a second automatic check does not queue behind a running one`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finishAuto = CompletableDeferred<Unit>()
        val auto = async {
            SyncBackupGate.tryAutoSync {
                entered.complete(Unit)
                finishAuto.await()
            }
        }
        entered.await()

        var secondRan = false
        SyncBackupGate.tryAutoSync { secondRan = true }
        assertFalse(secondRan)

        finishAuto.complete(Unit)
        auto.await()
    }

    @Test(timeout = 30_000)
    fun `a failed automatic sync releases the gate`() = runBlocking {
        var failure: IllegalStateException? = null
        try {
            SyncBackupGate.tryAutoSync { throw IllegalStateException("the run failed") }
        } catch (e: IllegalStateException) {
            failure = e
        }
        assertNotNull(failure)

        withTimeout(5_000) {
            SyncBackupGate.holdForBackup()
            SyncBackupGate.releaseBackup()
        }
    }

    @Test(timeout = 30_000)
    fun `a cancelled automatic sync releases the gate`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val auto = async {
            SyncBackupGate.tryAutoSync {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()

        auto.cancelAndJoin()
        assertTrue(auto.isCancelled)

        withTimeout(5_000) {
            SyncBackupGate.holdForBackup()
            SyncBackupGate.releaseBackup()
        }
    }

    @Test(timeout = 30_000)
    fun `a backup wait cancelled while queued leaves the gate free`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finishAuto = CompletableDeferred<Unit>()
        val auto = async {
            SyncBackupGate.tryAutoSync {
                entered.complete(Unit)
                finishAuto.await()
            }
        }
        entered.await()

        val backup = launch {
            SyncBackupGate.holdForBackup()
            SyncBackupGate.releaseBackup()
        }
        kotlinx.coroutines.yield()
        backup.cancelAndJoin()

        finishAuto.complete(Unit)
        auto.await()

        var ran = false
        SyncBackupGate.tryAutoSync { ran = true }
        assertTrue(ran)
    }
}
