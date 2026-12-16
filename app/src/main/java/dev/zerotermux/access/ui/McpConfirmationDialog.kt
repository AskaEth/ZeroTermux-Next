package dev.zerotermux.access.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.stringResource

/**
 * A command an MCP client asked to run in a session, waiting for the person: which service
 * asks, where it would run and the exact command, with the same deny-or-run choice as the
 * assistant's own commands. Only an answer closes it; an unanswered request is denied when it
 * expires.
 */
@Composable
internal fun McpConfirmationDialog(
    serviceName: String,
    /** The environment and session the command would run in, as one line. */
    target: String?,
    command: String,
    onAnswer: (run: Boolean) -> Unit,
) {
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.mcp_confirm_title, keepTogether(serviceName))) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                target?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    "$ $command",
                    modifier = Modifier.fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        dismissButton = { ActionTextButton(onClick = { onAnswer(false) }) { Text(stringResource(R.string.mcp_confirm_deny)) } },
        confirmButton = { ActionTextButton(onClick = { onAnswer(true) }) { Text(stringResource(R.string.ai_run)) } },
    )
}
