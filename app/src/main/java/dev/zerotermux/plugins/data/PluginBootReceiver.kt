package dev.zerotermux.plugins.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Schedules the plugin boot pass after the device finishes booting. Only the system can
 * send `BOOT_COMPLETED` (it is a protected broadcast), so the receiver is exported; the
 * job it schedules re-checks repair mode and every target's state before running
 * anything.
 */
internal class PluginBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        PluginBoot.schedule(context.applicationContext)
    }
}
