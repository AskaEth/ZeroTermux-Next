package dev.zerotermux.environment.ui

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentActivity
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The activity card shows only what the backend sampled: missing readings stay "—" and no
 * trend is drawn — never invented numbers.
 */
class EnvironmentActivityTest {

    private fun environment(
        activity: EnvironmentActivity?,
        status: EnvironmentStatus = EnvironmentStatus.Running,
    ) = LinuxEnvironment(
        id = 5,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.PRoot,
        storageBytes = 1_000_000_000L,
        status = status,
        activity = activity,
    )

    @Test
    fun `real readings are used whenever the backend sampled them`() {
        val activity = EnvironmentActivity(1024, 4096, 37.6f, listOf(0.1f, 0.9f))
        val readings = activityReadings(environment(activity))
        assertEquals("1 KB / 4 KB", readings.memory)
        assertEquals("37%", readings.cpu)
        assertEquals(listOf(0.1f, 0.9f), readings.trend)
    }

    @Test
    fun `missing readings stay empty`() {
        val readings = activityReadings(environment(null))
        assertEquals("—", readings.memory)
        assertEquals("—", readings.cpu)
        assertTrue(readings.trend.isEmpty())
    }

    @Test
    fun `a too-short real trend is not used`() {
        val activity = EnvironmentActivity(2048, 8192, 12f, listOf(0.5f))
        val readings = activityReadings(environment(activity))
        assertEquals("2 KB / 8 KB", readings.memory)
        assertEquals("12%", readings.cpu)
        assertTrue(readings.trend.isEmpty())
    }

    @Test
    fun `the section stays away when a running environment has no readings`() {
        // Regression: the card used to render uptime plus dashes for memory and CPU.
        assertFalse(activitySectionVisible(environment(null)))
        assertTrue(activitySectionVisible(
            environment(EnvironmentActivity(1, 2, 3f, listOf(0.1f, 0.2f))),
        ))
        assertFalse(activitySectionVisible(
            environment(EnvironmentActivity(1, 2, 3f, listOf(0.1f, 0.2f)), EnvironmentStatus.Stopped),
        ))
    }
}
