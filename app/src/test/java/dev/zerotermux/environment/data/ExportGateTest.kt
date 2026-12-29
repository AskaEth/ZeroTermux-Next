package dev.zerotermux.environment.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Overlapping packs on one environment each hold the id; only the last release frees the gate. */
class ExportGateTest {
    @Test
    fun `an export finishing while a clone still packs keeps the id registered`() {
        // EnvironmentExporter.export and EnvironmentCloner.pipeClone both hold the
        // source id; whichever finishes first must not release the other's hold.
        val id = 101L
        ExportGate.begin(id)
        ExportGate.begin(id)
        try {
            ExportGate.end(id)
            assertTrue(ExportGate.exporting(id))
            assertTrue(id in ExportGate.exportingIds.value)
        } finally {
            ExportGate.end(id)
            ExportGate.end(id)
        }
        assertFalse(ExportGate.exporting(id))
        assertFalse(id in ExportGate.exportingIds.value)
    }

    @Test
    fun `holds on different ids release independently`() {
        ExportGate.begin(201L)
        ExportGate.begin(202L)
        try {
            ExportGate.end(201L)
            assertFalse(ExportGate.exporting(201L))
            assertFalse(201L in ExportGate.exportingIds.value)
            assertTrue(ExportGate.exporting(202L))
            assertTrue(202L in ExportGate.exportingIds.value)
        } finally {
            ExportGate.end(201L)
            ExportGate.end(202L)
        }
        assertFalse(ExportGate.exporting(202L))
    }

    @Test
    fun `concurrent holds on one id keep it registered until every holder ends`() {
        val id = 301L
        val holders = 8
        val start = CountDownLatch(1)
        val allBegun = CountDownLatch(holders)
        val release = CountDownLatch(1)
        val allEnded = CountDownLatch(holders)
        val threads = (1..holders).map {
            Thread {
                var held = false
                try {
                    start.await()
                    ExportGate.begin(id)
                    held = true
                    allBegun.countDown()
                    release.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } finally {
                    if (held) ExportGate.end(id)
                    allEnded.countDown()
                }
            }.also { it.start() }
        }
        try {
            start.countDown()
            assertTrue(allBegun.await(10, TimeUnit.SECONDS))
            // One holder finishes while the others still pack: the id must stay registered.
            ExportGate.end(id)
            assertTrue(ExportGate.exporting(id))
            release.countDown()
            assertTrue(allEnded.await(10, TimeUnit.SECONDS))
            threads.forEach { it.join(10_000) }
            assertFalse(ExportGate.exporting(id))
            assertFalse(id in ExportGate.exportingIds.value)
        } finally {
            start.countDown()
            release.countDown()
            threads.forEach { it.join(10_000) }
            repeat(holders + 1) { ExportGate.end(id) }
        }
    }

    @Test
    fun `an unmatched end is ignored`() {
        ExportGate.end(999L)
        assertFalse(ExportGate.exporting(999L))
        ExportGate.begin(999L)
        try {
            assertTrue(ExportGate.exporting(999L))
        } finally {
            ExportGate.end(999L)
        }
        assertFalse(ExportGate.exporting(999L))
    }
}
