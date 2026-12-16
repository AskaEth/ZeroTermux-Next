package dev.zerotermux.terminal

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import dev.zerotermux.R
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.TRAILING_ICON_SIZE
import dev.zerotermux.common.SelectionMark
import dev.zerotermux.common.hiddenWhile
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource

/** A session the person asked to close while something still runs in it. */
private data class PendingClose(val number: Int, val running: String?, val aiActive: Boolean, val close: () -> Unit)

/**
 * Closing a session from a list (the sessions tab, an environment's details): asks first, with
 * the terminal page's own dialog, when a program still runs in the session or the AI operates
 * it; otherwise [close] runs at once. Returns the request function; the dialog is part of the
 * caller's composition.
 */
@Composable
internal fun rememberSessionCloser(
    /** Whether the AI is operating the session with this terminal key. */
    aiActive: (String) -> Boolean,
): (number: Int, key: String, running: String?, close: () -> Unit) -> Unit {
    var pending by remember { mutableStateOf<PendingClose?>(null) }
    pending?.let { request ->
        CloseSessionDialog(
            number = request.number,
            running = request.running,
            aiActive = request.aiActive,
            onDismiss = { pending = null },
            onConfirm = {
                pending = null
                request.close()
            },
        )
    }
    return { number, key, running, close ->
        val ai = aiActive(key)
        if (ai || running != null) pending = PendingClose(number, running, ai, close) else close()
    }
}

/** The close button at the end of a session row. */
@Composable
internal fun CloseSessionButton(onClick: () -> Unit) {
    ActionIconButton(onClick = onClick) {
        AppIcon(R.drawable.ic_close, modifier = Modifier.size(TRAILING_ICON_SIZE), description = stringResource(R.string.close_session))
    }
}

/**
 * 会话列表行：统一会话页、环境详情与终端切换面板中的会话条目样式与行尾关闭按钮。
 */
@Composable
internal fun SessionRow(
    title: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    selected: Boolean? = null,
    directory: String? = null,
    lastCommand: String? = null,
    supportingBefore: (@Composable ColumnScope.() -> Unit)? = null,
    supportingAfter: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val hasSupporting = supportingBefore != null || directory != null || lastCommand != null || supportingAfter != null
    ListItem(
        modifier = modifier,
        leadingContent = leading,
        headlineContent = { Text(title) },
        supportingContent = if (hasSupporting) {
            {
                Column {
                    supportingBefore?.invoke(this)
                    directory?.let {
                        Text(it, style = TerminalTextStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    lastCommand?.let {
                        Text("$ $it", style = TerminalTextStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    supportingAfter?.invoke(this)
                }
            }
        } else {
            null
        },
        trailingContent = {
            Box(contentAlignment = Alignment.Center) {
                Box(Modifier.hiddenWhile(selected != null)) { CloseSessionButton(onClose) }
                SelectionMark(visible = selected != null, checked = selected == true)
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/**
 * Asks before closing several sessions at once when [busy] of them still run a program or are
 * operated by the AI; a selection with nothing running closes without asking, as one row does.
 */
@Composable
internal fun CloseSessionsDialog(count: Int, busy: Int, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(pluralStringResource(R.plurals.close_sessions_confirm, count, count)) },
        text = { Text(pluralStringResource(R.plurals.close_sessions_busy, busy, busy)) },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            ActionTextButton(onClick = onConfirm, contentColor = MaterialTheme.colorScheme.error) {
                Text(stringResource(R.string.close))
            }
        },
    )
}
