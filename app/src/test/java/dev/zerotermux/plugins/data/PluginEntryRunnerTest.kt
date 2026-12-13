package dev.zerotermux.plugins.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.data.ExportGate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class PluginEntryRunnerTest {

    private fun env(id: Long, status: EnvironmentStatus) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.PRoot,
        storage = "0 MB",
        status = status,
    )

    private fun snapshotOf(vararg environments: LinuxEnvironment) =
        MutableStateFlow(EnvironmentSnapshot(environments.toList()))

    private suspend fun await(
        snapshot: MutableStateFlow<EnvironmentSnapshot>,
        start: suspend (Long) -> Unit,
        id: Long = 10L,
    ) = PluginEntryRunner.awaitRunning(
        snapshot, start, id,
        settleTimeoutMs = 500, pollMs = 10,
    )

    @Test
    fun `running environment returns without starting`() = runBlocking {
        val snapshot = snapshotOf(env(10L, EnvironmentStatus.Running))
        var started = false
        val result = await(snapshot, start = { started = true })
        assertEquals(EnvironmentStatus.Running, result?.status)
        assertFalse(started)
    }

    @Test
    fun `stopped environment is started then awaited`() = runBlocking {
        val stopped = env(10L, EnvironmentStatus.Stopped)
        val snapshot = snapshotOf(stopped)
        val result = await(snapshot, start = { id ->
            assertEquals(10L, id)
            snapshot.value = snapshot.value.copy(
                environments = listOf(stopped.copy(status = EnvironmentStatus.Running)),
            )
        })
        assertEquals(EnvironmentStatus.Running, result?.status)
    }

    @Test
    fun `failed environment gets a start retry`() = runBlocking {
        val failed = env(10L, EnvironmentStatus.Failed)
        val snapshot = snapshotOf(failed)
        var calls = 0
        val result = await(snapshot, start = {
            calls++
            snapshot.value = snapshot.value.copy(
                environments = listOf(failed.copy(status = EnvironmentStatus.Running)),
            )
        })
        assertEquals(1, calls)
        assertEquals(EnvironmentStatus.Running, result?.status)
    }

    @Test
    fun `already starting environment is not started again`() = runBlocking {
        val starting = env(10L, EnvironmentStatus.Starting)
        val snapshot = snapshotOf(starting)
        var calls = 0
        val result = await(snapshot, start = { calls++ })
        // Nobody flips it to Running, so the settle timeout ends the wait.
        assertNull(result)
        assertEquals(0, calls)
    }

    @Test
    fun `environment deleted mid-wait yields null`() = runBlocking {
        val stopped = env(10L, EnvironmentStatus.Stopped)
        val snapshot = snapshotOf(stopped)
        val result = await(snapshot, start = {
            snapshot.value = snapshot.value.copy(environments = emptyList())
        })
        assertNull(result)
    }

    @Test
    fun `start throwing yields null`() = runBlocking {
        val snapshot = snapshotOf(env(10L, EnvironmentStatus.Stopped))
        val result = await(snapshot, start = { error("spawn failed") })
        assertNull(result)
    }

    @Test
    fun `export in flight refuses before starting`() = runBlocking {
        val snapshot = snapshotOf(env(10L, EnvironmentStatus.Stopped))
        ExportGate.begin(10L)
        try {
            var calls = 0
            val result = await(snapshot, start = { calls++ })
            assertNull(result)
            assertEquals(0, calls)
        } finally {
            ExportGate.end(10L)
        }
    }

    @Test
    fun `environment that never reaches running times out`() = runBlocking {
        val snapshot = snapshotOf(env(10L, EnvironmentStatus.Stopped))
        val result = PluginEntryRunner.awaitRunning(
            snapshot, startEnvironment = {}, environmentId = 10L,
            settleTimeoutMs = 60, pollMs = 10,
        )
        assertNull(result)
    }
}
