package dev.zerotermux.plugins.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.plugins.PluginTerminalApply

/**
 * Asks before a plugin's script changes the terminal settings: one line per setting it would
 * change. Replacing the colors overwrites the person's custom scheme, so that line says so.
 */
@Composable
internal fun PluginApplyDialog(
    pluginName: String,
    change: PluginTerminalApply,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plugin_apply_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.plugin_apply_body, keepTogether(pluginName)))
                if (change.colorScheme != null) Text(stringResource(R.string.plugin_apply_colors))
                change.extraKeys?.let { rows ->
                    Text(pluralStringResource(R.plurals.plugin_apply_keys, rows.size, rows.size))
                }
                change.fontSize?.let { Text(stringResource(R.string.plugin_apply_font_size, it)) }
            }
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = { ActionTextButton(onClick = onConfirm) { Text(stringResource(R.string.plugin_apply_confirm)) } },
    )
}
