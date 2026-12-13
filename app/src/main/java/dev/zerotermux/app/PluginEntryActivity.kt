package dev.zerotermux.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.zerotermux.MainActivity
import dev.zerotermux.plugins.entry.PluginEntryContract
import dev.zerotermux.plugins.entry.PluginEntryHandoff
import dev.zerotermux.plugins.entry.PluginEntryTarget

/**
 * The launcher invokes this private activity through pinned plugin-entry shortcuts. It
 * resolves the target key here and forwards only the single-use handoff token to the
 * exported MainActivity — the same split ShortcutActivity uses, kept in a separate
 * activity because the payload is a plugin target, not a ShortcutRequest.
 */
internal class PluginEntryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = parseEntry(intent)
        if (target == null) {
            finish()
            return
        }
        val forward = Intent(this, MainActivity::class.java).apply {
            putExtra(PluginEntryHandoff.EXTRA_TOKEN, PluginEntryHandoff.issue(target))
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(forward)
        finish()
    }

    private fun parseEntry(intent: Intent): PluginEntryTarget? {
        if (intent.action != PluginEntryContract.ACTION) return null
        return PluginEntryTarget.parse(intent.getStringExtra(PluginEntryContract.EXTRA_TARGET))
    }
}
