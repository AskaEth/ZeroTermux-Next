package dev.zerotermux.plugins.data

import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.data.ExportGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The shared "get the environment running first" step every headless entry run needs —
 * boot targets today, shortcut-launched script runs once the interface dispatches them.
 * It starts a stopped, ready or previously failed environment through the backend's own
 * [startEnvironment] (which owns install checks, export/import gates and lifecycle),
 * then polls the snapshot until the environment reports Running, fails, disappears or
 * the settle timeout passes. An export in flight refuses up front: launching into a
 * tree tar is packing would corrupt both.
 */
internal object PluginEntryRunner {

    /**
     * The environment once it reaches [EnvironmentStatus.Running], or null when it is
     * gone, fails, is busy exporting, or does not settle within [settleTimeoutMs] of
     * [startEnvironment] returning. Already-running environments return immediately.
     */
    suspend fun awaitRunning(
        snapshot: StateFlow<EnvironmentSnapshot>,
        startEnvironment: suspend (Long) -> Unit,
        environmentId: Long,
        settleTimeoutMs: Long = DEFAULT_SETTLE_TIMEOUT_MS,
        pollMs: Long = DEFAULT_POLL_MS,
    ): LinuxEnvironment? {
        fun find(): LinuxEnvironment? =
            snapshot.value.environments.firstOrNull { it.id == environmentId }

        val environment = find() ?: return null
        when (environment.status) {
            EnvironmentStatus.Running -> return environment
            EnvironmentStatus.Starting -> Unit // already on its way; just wait below
            EnvironmentStatus.Stopped,
            EnvironmentStatus.Ready,
            EnvironmentStatus.Failed,
            -> {
                if (ExportGate.exporting(environmentId)) return null
                try {
                    startEnvironment(environmentId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return null
                }
            }
        }
        return withTimeoutOrNull(settleTimeoutMs) {
            var running: LinuxEnvironment? = null
            while (running == null) {
                delay(pollMs)
                val current = find() ?: break
                when (current.status) {
                    EnvironmentStatus.Running -> running = current
                    // A failed start is terminal for this attempt; Stopped/Ready mean
                    // the start never registered and the settle timeout bounds the wait.
                    EnvironmentStatus.Failed -> break
                    else -> Unit
                }
            }
            running
        }
    }

    private const val DEFAULT_SETTLE_TIMEOUT_MS = 60_000L
    private const val DEFAULT_POLL_MS = 250L
}
