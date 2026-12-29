package dev.zerotermux.environment.data

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LegacyTransferActivityTest {

    @Before
    fun reset() {
        LegacyTransferActivity.end()
    }

    @After
    fun clean() {
        LegacyTransferActivity.end()
    }

    @Test
    fun beginShowsWaiting() {
        LegacyTransferActivity.activate {}
        assertEquals(LegacyTransferStage.Waiting, LegacyTransferActivity.stage.value)
    }

    @Test
    fun stagesAdvanceInOrder() {
        LegacyTransferActivity.activate {}
        LegacyTransferActivity.receiving()
        assertEquals(LegacyTransferStage.Receiving, LegacyTransferActivity.stage.value)
        LegacyTransferActivity.reading()
        assertEquals(LegacyTransferStage.Reading, LegacyTransferActivity.stage.value)
    }

    @Test
    fun progressCannotRegressOrRevive() {
        LegacyTransferActivity.activate {}
        LegacyTransferActivity.reading()
        LegacyTransferActivity.receiving()
        assertEquals(LegacyTransferStage.Reading, LegacyTransferActivity.stage.value)
        LegacyTransferActivity.end()
        LegacyTransferActivity.receiving()
        LegacyTransferActivity.reading()
        assertNull(LegacyTransferActivity.stage.value)
    }

    @Test
    fun endClearsStageAndTimeoutCallback() {
        var calls = 0
        LegacyTransferActivity.activate { calls++ }
        LegacyTransferActivity.end()
        assertNull(LegacyTransferActivity.stage.value)
        LegacyTransferActivity.onServiceTimeout()
        assertEquals(0, calls)
    }

    @Test
    fun serviceTimeoutEndsTransferAndInvokesCallbackOnce() {
        var calls = 0
        LegacyTransferActivity.activate { calls++ }
        LegacyTransferActivity.receiving()
        LegacyTransferActivity.onServiceTimeout()
        assertNull(LegacyTransferActivity.stage.value)
        assertEquals(1, calls)
        LegacyTransferActivity.onServiceTimeout()
        assertEquals(1, calls)
    }

    @Test
    fun newBeginReplacesPreviousCallback() {
        var first = 0
        var second = 0
        LegacyTransferActivity.activate { first++ }
        LegacyTransferActivity.activate { second++ }
        LegacyTransferActivity.onServiceTimeout()
        assertEquals(0, first)
        assertEquals(1, second)
    }

    @Test
    fun concurrentAdvancesSettleToNullAfterEnd() {
        val threads = 8
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        LegacyTransferActivity.activate {}
        val workers = (1..threads).map {
            Thread {
                ready.countDown()
                go.await(5, TimeUnit.SECONDS)
                repeat(500) {
                    LegacyTransferActivity.receiving()
                    LegacyTransferActivity.reading()
                }
            }
        }.onEach { it.start() }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        go.countDown()
        // end() races the in-flight advances; whichever wins the lock, the settled stage is null.
        LegacyTransferActivity.end()
        workers.forEach { it.join(10_000) }
        LegacyTransferActivity.receiving()
        assertNull(LegacyTransferActivity.stage.value)
    }

    @Test
    fun timeoutCallbackRunsOutsideTheLock() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = AtomicInteger(0)
        LegacyTransferActivity.activate {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            finished.incrementAndGet()
        }
        val caller = Thread { LegacyTransferActivity.onServiceTimeout() }
        caller.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        // While the callback is still blocked, a concurrent end() must not deadlock or revive.
        LegacyTransferActivity.end()
        LegacyTransferActivity.receiving()
        release.countDown()
        caller.join(10_000)
        assertEquals(1, finished.get())
        assertNull(LegacyTransferActivity.stage.value)
    }
}
