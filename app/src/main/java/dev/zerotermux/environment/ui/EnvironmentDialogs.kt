package dev.zerotermux.environment.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.CloneJob
import dev.zerotermux.environment.EnvironmentClone
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.formatBytes

/** Stopping ends the environment's sessions, so the body says how many are open. */
@Composable
internal fun StopEnvironmentDialog(
    environment: LinuxEnvironment,
    sessionCount: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.stop_confirmation, environment.displayName())) },
        text = {
            Text(
                if (sessionCount > 0) {
                    pluralStringResource(R.plurals.stop_confirmation_sessions, sessionCount, sessionCount)
                } else {
                    stringResource(R.string.stop_confirmation_idle)
                },
            )
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(onClick = onConfirm) { Text(stringResource(R.string.stop)) }
        },
    )
}

@Composable
internal fun BatchStopDialog(
    environments: List<LinuxEnvironment>,
    sessionCount: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (environments.size == 1) {
                    stringResource(R.string.stop_confirmation, environments.single().displayName())
                } else {
                    pluralStringResource(R.plurals.batch_stop_confirmation, environments.size, environments.size)
                },
            )
        },
        text = {
            Text(
                if (sessionCount > 0) {
                    pluralStringResource(R.plurals.stop_confirmation_sessions, sessionCount, sessionCount)
                } else {
                    stringResource(R.string.stop_confirmation_idle)
                },
            )
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(onClick = onConfirm) { Text(stringResource(R.string.stop)) }
        },
    )
}

@Composable
internal fun DeleteEnvironmentDialog(
    environment: LinuxEnvironment,
    hasSessions: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.delete_environment_confirmation, environment.displayName())) },
        text = {
            Text(
                stringResource(
                    if (hasSessions) R.string.delete_environment_active else R.string.delete_environment_idle,
                ),
            )
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(onClick = onConfirm, contentColor = MaterialTheme.colorScheme.error) {
                Text(stringResource(R.string.delete_environment))
            }
        },
    )
}

@Composable
internal fun BatchDeleteDialog(
    selected: List<LinuxEnvironment>,
    /** Names of the SSH hosts in the same selection. */
    hostNames: List<String>,
    affectedSessions: Int,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val count = selected.size + hostNames.size
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            // With one item selected the dialog names it, like the single delete does.
            Text(
                when {
                    count == 1 -> stringResource(
                        R.string.delete_environment_confirmation,
                        selected.singleOrNull()?.displayName() ?: hostNames.single(),
                    )
                    hostNames.isEmpty() -> pluralStringResource(R.plurals.batch_delete_confirmation, count, count)
                    else -> pluralStringResource(R.plurals.batch_delete_items_confirmation, count, count)
                },
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (selected.isNotEmpty()) {
                    Text(stringResource(R.string.batch_delete_configs_only))
                }
                if (affectedSessions > 0) {
                    Text(pluralStringResource(R.plurals.batch_delete_sessions, affectedSessions, affectedSessions))
                }
                if (hostNames.isNotEmpty()) {
                    Text(stringResource(R.string.batch_delete_ssh_hosts))
                }
            }
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(enabled = enabled, onClick = onConfirm, contentColor = MaterialTheme.colorScheme.error) {
                Text(stringResource(R.string.action_delete))
            }
        },
    )
}

@Composable
internal fun BatchExportResultDialog(exported: Int, requested: Int, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.action_export)) },
        text = {
            Text(
                if (exported == requested) {
                    pluralStringResource(R.plurals.batch_export_success, exported, exported)
                } else {
                    pluralStringResource(R.plurals.batch_export_result, requested, exported, requested)
                },
            )
        },
        confirmButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}

/**
 * A batch clone, one row per selected environment: waiting, the copy's progress while it runs,
 * then how it ended. [results] is null while the batch runs; [onCancel] stops it, and the
 * sources already cloned keep their clone. [onHide] lets the batch go on behind the page, like
 * a batch export: the rows being written say so, and the results come back when it ends.
 */
@Composable
internal fun BatchCloneDialog(
    sources: List<LinuxEnvironment>,
    jobs: Map<Long, CloneJob>,
    results: List<EnvironmentClone>?,
    /** The name each new environment got, by its id; read from the environment list. */
    cloneNames: Map<Long, String>,
    onCancel: () -> Unit,
    onHide: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = if (results == null) onHide else onDismiss,
        title = { Text(stringResource(R.string.action_clone)) },
        text = {
            // Full width in every state, so the dialog keeps its size when the progress ends.
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                sources.forEach { source ->
                    val result = results?.firstOrNull { it.sourceId == source.id }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(source.displayName(), style = MaterialTheme.typography.bodyLarge)
                        val job = jobs[source.id]
                        val clonePhase = when {
                            result != null -> 2
                            job is CloneJob.Running -> 1
                            else -> 0
                        }
                        StateSwap(targetState = clonePhase, label = "clone phase") { phase ->
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                when (phase) {
                                    2 -> result?.let { CloneOutcomeLine(it, cloneNames) }
                                    1 -> {
                                        val runningJob = job as? CloneJob.Running
                                        if (runningJob != null) {
                                            val fraction = if (runningJob.totalBytes > 0) {
                                                (runningJob.copiedBytes.toFloat() / runningJob.totalBytes).coerceIn(0f, 1f)
                                            } else {
                                                null
                                            }
                                            if (fraction == null) {
                                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                            } else {
                                                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                                            }
                                            Text(
                                                stringResource(R.string.clone_copied, formatBytes(runningJob.copiedBytes), formatBytes(runningJob.totalBytes)),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    else -> Text(
                                        stringResource(R.string.clone_waiting),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            StateSwap(targetState = results == null, label = "clone confirm") { active ->
                if (active) {
                    ActionTextButton(onClick = onCancel) { Text(stringResource(R.string.clone_cancel)) }
                } else {
                    ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
                }
            }
        },
        dismissButton = {
            StateSwap(targetState = results == null, label = "clone dismiss") { active ->
                if (active) {
                    ActionTextButton(onClick = onHide) { Text(stringResource(R.string.clone_hide)) }
                }
            }
        },
    )
}

@Composable
private fun CloneOutcomeLine(result: EnvironmentClone, cloneNames: Map<Long, String>) {
    val colors = MaterialTheme.colorScheme
    val (text, color) = when (result.outcome) {
        EnvironmentClone.Outcome.Cloned -> {
            val name = result.environmentId?.let(cloneNames::get)
            (name?.let { stringResource(R.string.clone_done, it) } ?: stringResource(R.string.clone_done_plain)) to colors.onSurfaceVariant
        }
        EnvironmentClone.Outcome.NeedsStop -> stringResource(R.string.clone_needs_stop) to colors.error
        EnvironmentClone.Outcome.Unsupported -> stringResource(R.string.clone_unsupported) to colors.error
        EnvironmentClone.Outcome.NoSpace -> stringResource(R.string.clone_no_space) to colors.error
        EnvironmentClone.Outcome.IoFailed -> stringResource(R.string.clone_failed) to colors.error
        EnvironmentClone.Outcome.Cancelled -> stringResource(R.string.clone_cancelled) to colors.onSurfaceVariant
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = color)
}
