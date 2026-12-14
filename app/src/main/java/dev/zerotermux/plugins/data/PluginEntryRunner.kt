package dev.zerotermux.plugins.data

import android.util.Log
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

    private const val TAG = "PluginEntryRunner"

    /**
     * How [awaitRunning] ended. [Running] carries the environment to run the entry
     * against; every other outcome says why it never got there, so callers do not
     * collapse a thrown start, a reported start failure, a busy export, a deleted
     * environment and a settle timeout into the same null.
     */
    sealed interface AwaitResult {
        /** The environment is running, either already or after the wait. */
        data class Running(val environment: LinuxEnvironment) : AwaitResult

        /** [startEnvironment] threw before it could report a state; [error] keeps the cause. */
        data class StartThrew(val environment: LinuxEnvironment, val error: Exception) : AwaitResult

        /** The environment reported [EnvironmentStatus.Failed] while the runner waited. */
        data class StartFailed(val environment: LinuxEnvironment) : AwaitResult

        /** The settle timeout passed without Running, Failed or a missing environment. */
        data object TimedOut : AwaitResult

        /** The environment is mid-export, so launching into it is refused. */
        data object Exporting : AwaitResult

        /** The environment was absent from the snapshot, initially or during the wait. */
        data object Missing : AwaitResult
    }

    /**
     * Starts the environment when needed and waits for it to run. [onStartFailure]
     * receives the environment id and the thrown exception; the default logs the
     * exception with its stack so a failed launch is never silent.
     */
    suspend fun awaitRunning(
        snapshot: StateFlow<EnvironmentSnapshot>,
        startEnvironment: suspend (Long) -> Unit,
        environmentId: Long,
        settleTimeoutMs: Long = DEFAULT_SETTLE_TIMEOUT_MS,
        pollMs: Long = DEFAULT_POLL_MS,
        onStartFailure: (Long, Exception) -> Unit = { id, error ->
            Log.w(TAG, "startEnvironment failed for environment $id", error)
        },
    ): AwaitResult {
        fun find(): LinuxEnvironment? =
            snapshot.value.environments.firstOrNull { it.id == environmentId }

        val environment = find() ?: return AwaitResult.Missing
        when (environment.status) {
            EnvironmentStatus.Running -> return AwaitResult.Running(environment)
            EnvironmentStatus.Starting -> Unit // already on its way; just wait below
            EnvironmentStatus.Stopped,
            EnvironmentStatus.Ready,
            EnvironmentStatus.Failed,
            -> {
                if (ExportGate.exporting(environmentId)) return AwaitResult.Exporting
                try {
                    startEnvironment(environmentId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onStartFailure(environmentId, e)
                    return AwaitResult.StartThrew(environment, e)
                }
            }
        }
        val polled = withTimeoutOrNull(settleTimeoutMs) {
            var result: AwaitResult? = null
            while (result == null) {
                delay(pollMs)
                val current = find()
                result = when {
                    current == null -> AwaitResult.Missing
                    current.status == EnvironmentStatus.Running -> AwaitResult.Running(current)
                    // A failed start is terminal for this attempt; Stopped/Ready mean
                    // the start never registered and the settle timeout bounds the wait.
                    current.status == EnvironmentStatus.Failed -> AwaitResult.StartFailed(current)
                    else -> null
                }
            }
            result
        }
        return polled ?: AwaitResult.TimedOut
    }

    private const val DEFAULT_SETTLE_TIMEOUT_MS = 60_000L
    private const val DEFAULT_POLL_MS = 250L
}
