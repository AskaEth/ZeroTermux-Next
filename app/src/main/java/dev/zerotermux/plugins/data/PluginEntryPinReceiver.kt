package dev.zerotermux.plugins.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.zerotermux.plugins.entry.PluginEntryContract
import dev.zerotermux.plugins.entry.PluginEntryPin
import dev.zerotermux.plugins.entry.PluginEntryTarget

/**
 * Receives the launcher's pin confirmation for a plugin entry shortcut. The
 * [PendingIntent][android.app.PendingIntent] the pin request carried names the
 * shortcut id and the target key; this records the pair so the reconciler can keep it
 * honest. Not exported — only our own PendingIntent can reach it.
 */
internal class PluginEntryPinReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val shortcutId = intent.getStringExtra(PluginEntryContract.EXTRA_PIN_SHORTCUT_ID)
            ?.takeIf { it.isNotEmpty() } ?: return
        val target = PluginEntryTarget.parse(
            intent.getStringExtra(PluginEntryContract.EXTRA_PIN_TARGET),
        ) ?: return
        PluginEntryStore.addPin(
            context,
            PluginEntryPin(shortcutId, target, System.currentTimeMillis()),
        )
    }
}
