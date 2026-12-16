package dev.zerotermux.plugins.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.data.ExportGate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginEntryRunnerTest {

    private fun env(id: Long, status: EnvironmentStatus) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.PRoot,
        storageBytes = null,
        status = status,
    )

    private fun snapshotOf(vararg environments: LinuxEnvironment) =
        MutableStateFlow(EnvironmentSnapshot(environments.toList()))

    private suspend fun await(
        snapshot: MutableStateFlow<EnvironmentSnapshot>,
        start: suspend (Long) -> Unit,
        id: Long = 10L,
        onStartFailure: (Long, Exception) -> Unit = { _, _ -> },
    ) = PluginEntryRunner.awaitRunning(
        snapshot, start, id,
        settleTimeoutMs = 500, pollMs = 10,
        onStartFailure = onStartFailure,
    )

    @Test
    fun `running environment returns without starting`() = runBlocking {
        val running = env(10L, EnvironmentStatus.Running)
        val snapshot = snapshotOf(running)
        var started = false
        val result = await(snapshot, start = { started = true })
        assertEquals(PluginEntryRunner.AwaitResult.Running(running), result)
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
        val running = result as PluginEntryRunner.AwaitResult.Running
        assertEquals(EnvironmentStatus.Running, running.environment.status)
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
        assertTrue(result is PluginEntryRunner.AwaitResult.Running)
    }

    @Test
    fun `already starting environment is not started again`() = runBlocking {
        val starting = env(10L, EnvironmentStatus.Starting)
        val snapshot = snapshotOf(starting)
        var calls = 0
        val result = await(snapshot, start = { calls++ })
        // Nobody flips it to Running, so the settle timeout ends the wait.
        assertEquals(PluginEntryRunner.AwaitResult.TimedOut, result)
        assertEquals(0, calls)
    }

    @Test
    fun `environment deleted mid-wait yields missing`() = runBlocking {
        val stopped = env(10L, EnvironmentStatus.Stopped)
        val snapshot = snapshotOf(stopped)
        val result = await(snapshot, start = {
            snapshot.value = snapshot.value.copy(environments = emptyList())
        })
        assertEquals(PluginEntryRunner.AwaitResult.Missing, result)
    }

    @Test
    fun `environment absent from the snapshot yields missing`() = runBlocking {
        var calls = 0
        val result = await(snapshotOf(), start = { calls++ })
        assertEquals(PluginEntryRunner.AwaitResult.Missing, result)
        assertEquals(0, calls)
    }

    @Test
    fun `start throwing yields the exception and reports it`() = runBlocking {
        val snapshot = snapshotOf(env(10L, EnvironmentStatus.Stopped))
        val failure = IllegalStateException("spawn failed")
        val logged = mutableListOf<Pair<Long, Exception>>()
        val result = await(
            snapshot,
            start = { throw failure },
            onStartFailure = { id, error -> logged += id to error },
        )
        val threw = result as PluginEntryRunner.AwaitResult.StartThrew
        assertSame(failure, threw.error)
        assertEquals(10L, threw.environment.id)
        assertEquals(listOf(10L to failure), logged)
    }

    @Test
    fun `environment that fails after start reports start failed`() = runBlocking {
        val stopped = env(10L, EnvironmentStatus.Stopped)
        val failed = stopped.copy(status = EnvironmentStatus.Failed, failure = EnvironmentFailure.Storage)
        val snapshot = snapshotOf(stopped)
        val result = await(snapshot, start = {
            snapshot.value = snapshot.value.copy(environments = listOf(failed))
        })
        assertEquals(PluginEntryRunner.AwaitResult.StartFailed(failed), result)
    }

    @Test
    fun `export in flight refuses before starting`() = runBlocking {
        val snapshot = snapshotOf(env(10L, EnvironmentStatus.Stopped))
        ExportGate.begin(10L)
        try {
            var calls = 0
            val result = await(snapshot, start = { calls++ })
            assertEquals(PluginEntryRunner.AwaitResult.Exporting, result)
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
            onStartFailure = { _, _ -> },
        )
        assertEquals(PluginEntryRunner.AwaitResult.TimedOut, result)
    }
}
