package dev.zerotermux.plugins.data

import android.app.job.JobParameters
import android.app.job.JobService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The [JobScheduler] entry point for the plugin boot pass: [PluginBootReceiver]
 * schedules it once per boot and [PluginBoot.runAll] re-checks repair mode, enabled
 * state and the `background` capability before any script executes.
 */
internal class PluginBootJobService : JobService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters): Boolean {
        scope.launch {
            try {
                PluginBoot.runAll(applicationContext)
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    /** A stopped pass does not resume; the next boot schedules a fresh job anyway. */
    override fun onStopJob(params: JobParameters): Boolean = false
}
