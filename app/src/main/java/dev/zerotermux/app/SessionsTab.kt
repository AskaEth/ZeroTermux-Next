package dev.zerotermux.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.BOTTOM_BAR_HEIGHT
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.HomeGroupHeading
import dev.zerotermux.common.SelectionMark
import dev.zerotermux.common.actionCheckbox
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.hiddenWhile
import dev.zerotermux.common.facts
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.rememberNow
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.ui.DistributionIcon
import dev.zerotermux.environment.ui.EmptyContent
import dev.zerotermux.environment.ui.displayName
import dev.zerotermux.ssh.SshPreviewState
import dev.zerotermux.ssh.ui.SshHostIcon
import dev.zerotermux.ssh.ui.endpoint
import dev.zerotermux.terminal.CloseSessionButton
import dev.zerotermux.terminal.rememberSessionCloser
import dev.zerotermux.terminal.TerminalTextStyle

/** The selection key of a local session; local and SSH sessions share one selection. */
internal fun localSessionKey(session: TerminalSession): String = "local:${session.id}"

/** The selection key of an SSH session. */
internal fun sshSessionKey(id: String): String = "ssh:$id"

/**
 * The sessions tab: local sessions by last use, then remote SSH sessions. Each row closes its
 * session in place, asking first, as the terminal page does, when a program still runs in it or
 * the AI operates it. A long press starts a selection the way the home page's does: the row's
 * close button turns invisible but keeps its width, and the circle fades in over it, so no row
 * moves under the finger.
 */
@Composable
internal fun SessionList(
    snapshot: EnvironmentSnapshot,
    ssh: SshPreviewState,
    onOpen: (TerminalSession) -> Unit,
    onOpenSsh: (String) -> Unit,
    onClose: (TerminalSession) -> Unit,
    onCloseSsh: (String) -> Unit,
    /** Whether the AI is operating the session with this terminal key. */
    aiActive: (String) -> Boolean,
    onEnvironmentTab: () -> Unit,
    /** Keys ([localSessionKey], [sshSessionKey]) of the selected sessions; null while not selecting. */
    selectedKeys: Set<String>?,
    onToggle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val requestClose = rememberSessionCloser(aiActive)
    val sessions = snapshot.terminals.sortedByDescending { it.lastActiveAt }
    if (sessions.isEmpty() && ssh.sessions.isEmpty()) {
        EmptyContent(
            icon = R.drawable.ic_terminal,
            title = stringResource(R.string.no_sessions),
            message = stringResource(R.string.no_sessions_body),
            modifier = modifier,
            action = {
                ActionTextButton(onClick = onEnvironmentTab) {
                    Text(stringResource(R.string.back_to_environments))
                }
            },
        )
        return
    }
    val now = rememberNow()
    CenteredList(modifier) {
        if (sessions.isNotEmpty()) item { HomeGroupHeading(stringResource(R.string.local_sessions)) }
        items(sessions, key = { it.id }) { session ->
            val environment = snapshot.environments.find { it.id == session.environmentId } ?: return@items
            val key = localSessionKey(session)
            val name = facts(environment.displayName(), stringResource(R.string.session_number, session.number))
            ListItem(
                modifier = Modifier.animateItem().clip(MaterialTheme.shapes.large)
                    .sessionRowAction(name, selectedKeys?.contains(key), { onToggle(key) }) { onOpen(session) },
                leadingContent = { DistributionIcon(environment.distribution) },
                headlineContent = { Text(name) },
                supportingContent = {
                    Column {
                        Text(session.directory, style = TerminalTextStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        session.lastCommand?.let { Text("$ $it", style = TerminalTextStyle, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        Text(relativeTime(session.lastActiveAt, now), style = MaterialTheme.typography.bodySmall)
                    }
                },
                trailingContent = {
                    SessionRowEnd(selectedKeys?.contains(key)) {
                        CloseSessionButton {
                            requestClose(session.number, session.id.toString(), session.runningProgram) { onClose(session) }
                        }
                    }
                },
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            )
        }
        if (ssh.sessions.isNotEmpty()) item { HomeGroupHeading(stringResource(R.string.my_ssh_sessions)) }
        items(ssh.sessions, key = { it.id }) { session ->
            val host = ssh.hosts.find { it.id == session.hostId }
            if (host != null) {
                val key = sshSessionKey(session.id)
                val name = facts(host.name, stringResource(R.string.session_number, session.number))
                ListItem(
                    modifier = Modifier.animateItem().clip(MaterialTheme.shapes.large)
                        .sessionRowAction(name, selectedKeys?.contains(key), { onToggle(key) }) { onOpenSsh(session.id) },
                    leadingContent = { SshHostIcon(host) },
                    headlineContent = { Text(name) },
                    supportingContent = { Text(host.endpoint()) },
                    trailingContent = {
                        SessionRowEnd(selectedKeys?.contains(key)) {
                            CloseSessionButton { requestClose(session.number, session.id, null) { onCloseSsh(session.id) } }
                        }
                    },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                )
            }
        }
    }
}

/** Opens the session on a tap and starts a selection on a long press; toggles it while selecting. */
@Composable
private fun Modifier.sessionRowAction(
    name: String,
    selected: Boolean?,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
): Modifier = if (selected == null) {
    actionRow(
        onLongClickLabel = stringResource(R.string.select_item_for, name),
        onLongClick = onToggle,
        onClick = onOpen,
    )
} else {
    actionCheckbox(checked = selected, onToggle = onToggle)
}

/** The row's close button, hidden but keeping its width while selecting, with the circle over it. */
@Composable
private fun SessionRowEnd(selected: Boolean?, closeButton: @Composable () -> Unit) {
    Box(contentAlignment = Alignment.Center) {
        Box(Modifier.hiddenWhile(selected != null)) { closeButton() }
        SelectionMark(visible = selected != null, checked = selected == true)
    }
}

/** The sessions tab's selection bar: its one action closes every selected session. */
@Composable
internal fun SessionBatchBar(canClose: Boolean, onClose: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            Modifier.fillMaxWidth().windowInsetsPadding(NavigationBarDefaults.windowInsets)
                .heightIn(min = BOTTOM_BAR_HEIGHT).padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ActionTextButton(
                onClick = onClose,
                enabled = canClose,
                contentColor = MaterialTheme.colorScheme.error,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                AppIcon(R.drawable.ic_close, modifier = Modifier.padding(end = 8.dp))
                Text(stringResource(R.string.close))
            }
        }
    }
}
