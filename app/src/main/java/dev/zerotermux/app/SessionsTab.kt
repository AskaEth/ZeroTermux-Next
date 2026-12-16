package dev.zerotermux.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zerotermux.R
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiChatState
import dev.zerotermux.ai.AiChatStatus
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.INLINE_ICON_SIZE
import dev.zerotermux.common.BOTTOM_BAR_HEIGHT
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.EmptyState
import dev.zerotermux.common.RowGroup
import dev.zerotermux.common.SelectionMark
import dev.zerotermux.common.actionCheckbox
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.facts
import dev.zerotermux.common.hiddenWhile
import dev.zerotermux.common.inPlaceFade
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.rememberNow
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.ui.DistributionIcon
import dev.zerotermux.environment.ui.displayName
import dev.zerotermux.ssh.SshPreviewState
import dev.zerotermux.ssh.ui.SshHostIcon
import dev.zerotermux.ssh.ui.endpoint
import dev.zerotermux.terminal.CloseSessionButton
import dev.zerotermux.terminal.TerminalTextStyle
import dev.zerotermux.terminal.rememberSessionCloser
import kotlinx.coroutines.flow.StateFlow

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
    /** The AI conversation of the session with this terminal key; null when it never had one. */
    aiChat: (String) -> StateFlow<AiChatState>? = { null },
    /** Opens a session with its AI conversation showing. */
    onOpenAi: (TerminalSession) -> Unit = onOpen,
    onEnvironmentTab: () -> Unit,
    /** Keys ([localSessionKey], [sshSessionKey]) of the selected sessions; null while not selecting. */
    selectedKeys: Set<String>?,
    onToggle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val requestClose = rememberSessionCloser(aiActive)
    val sessions = snapshot.terminals.sortedByDescending { it.lastActiveAt }
    val isEmpty = sessions.isEmpty() && ssh.sessions.isEmpty()
    AnimatedContent(
        targetState = isEmpty,
        transitionSpec = { inPlaceFade() },
        modifier = modifier,
        label = "sessions content",
    ) { empty ->
        if (empty) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 32.dp, end = 32.dp, top = 88.dp, bottom = 24.dp),
            ) {
                item(key = "empty") {
                    EmptyState(
                        icon = R.drawable.ic_terminal,
                        title = stringResource(R.string.no_sessions),
                        body = stringResource(R.string.no_sessions_body),
                        action = {
                            ActionTextButton(onClick = onEnvironmentTab) {
                                Text(stringResource(R.string.back_to_environments))
                            }
                        },
                    )
                }
            }
        } else {
            val now = rememberNow()
            CenteredList(Modifier.fillMaxSize()) {
                // A session the AI has talked in is listed apart: it is the way back to that conversation,
                // which lives only as long as its terminal session.
                val (aiSessions, plainSessions) = sessions.partition { session ->
                    aiChat(session.id.toString())?.value?.entries?.isNotEmpty() == true
                }
                listOf(
                    R.string.ai_sessions to aiSessions,
                    R.string.local_sessions to plainSessions,
                ).forEach { (heading, group) ->
                    if (group.isNotEmpty()) {
                        item(key = "group-$heading") {
                            RowGroup(
                                title = stringResource(heading),
                                modifier = Modifier.animateItem(),
                            ) {
                                group.forEach { session ->
                                    val environment = snapshot.environments.find { it.id == session.environmentId }
                                    if (environment != null) {
                                        val chat = if (heading == R.string.ai_sessions) aiChat(session.id.toString()) else null
                                        LocalSessionRow(
                                            session = session,
                                            environment = environment,
                                            now = now,
                                            chat = chat,
                                            selected = selectedKeys?.contains(localSessionKey(session)),
                                            onToggle = { onToggle(localSessionKey(session)) },
                                            onOpen = { if (chat != null) onOpenAi(session) else onOpen(session) },
                                            onClose = {
                                                requestClose(session.number, session.id.toString(), session.runningProgram) {
                                                    onClose(session)
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (ssh.sessions.isNotEmpty()) {
                    item(key = "ssh-sessions") {
                        RowGroup(
                            title = stringResource(R.string.my_ssh_sessions),
                            modifier = Modifier.animateItem(),
                        ) {
                            ssh.sessions.forEach { session ->
                                val host = ssh.hosts.find { it.id == session.hostId }
                                if (host != null) {
                                    val key = sshSessionKey(session.id)
                                    val name = facts(host.name, stringResource(R.string.session_number, session.number))
                                    ListItem(
                                        modifier = Modifier.sessionRowAction(name, selectedKeys?.contains(key), { onToggle(key) }) {
                                            onOpenSsh(session.id)
                                        },
                                        leadingContent = { SshHostIcon(host) },
                                        headlineContent = { Text(name) },
                                        supportingContent = { Text(host.endpoint()) },
                                        trailingContent = {
                                            SessionRowEnd(selectedKeys?.contains(key)) {
                                                CloseSessionButton {
                                                    requestClose(session.number, session.id, null) { onCloseSsh(session.id) }
                                                }
                                            }
                                        },
                                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    )
                                }
                            }
                        }
                    }
                }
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
                AppIcon(R.drawable.ic_close, modifier = Modifier.padding(end = 8.dp).size(INLINE_ICON_SIZE))
                Text(stringResource(R.string.close))
            }
        }
    }
}

@Composable
private fun LocalSessionRow(
    session: TerminalSession,
    environment: LinuxEnvironment,
    now: Long,
    /** The session's AI conversation when it is listed as an AI session. */
    chat: StateFlow<AiChatState>?,
    selected: Boolean?,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val name = facts(environment.displayName(), stringResource(R.string.session_number, session.number))
    val state = chat?.collectAsStateWithLifecycle()?.value
    ListItem(
        modifier = modifier.sessionRowAction(name, selected, onToggle, onOpen),
        leadingContent = { DistributionIcon(environment.distribution) },
        headlineContent = { Text(name) },
        supportingContent = {
            Column {
                state?.let { AiSessionLine(it) }
                Text(session.directory, style = TerminalTextStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                session.lastCommand?.let { Text("$ $it", style = TerminalTextStyle, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                Text(relativeTime(session.lastActiveAt, now), style = MaterialTheme.typography.bodySmall)
            }
        },
        trailingContent = { SessionRowEnd(selected) { CloseSessionButton(onClose) } },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/** What the AI is doing in the session, or the last thing the person asked it when it is idle. */
@Composable
private fun AiSessionLine(state: AiChatState) {
    val colors = MaterialTheme.colorScheme
    val (text, color) = when (state.status) {
        AiChatStatus.AwaitingConfirmation -> stringResource(R.string.ai_session_waiting) to colors.error
        AiChatStatus.Idle -> {
            val asked = state.entries.filterIsInstance<AgentTurn.Human>().lastOrNull()?.text?.lineSequence()?.firstOrNull()
            (asked?.let { stringResource(R.string.ai_session_last_question, it) } ?: stringResource(R.string.ai_session_idle)) to colors.onSurfaceVariant
        }
        else -> stringResource(R.string.ai_session_working) to colors.primary
    }
    Text(text, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
}
