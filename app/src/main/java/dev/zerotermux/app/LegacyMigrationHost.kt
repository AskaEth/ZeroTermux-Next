package dev.zerotermux.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PatternMatcher
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppDialog
import dev.zerotermux.common.CheckRow
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.rememberCopyConfirmation
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.environment.formatBytes
import dev.zerotermux.environment.label
import kotlinx.coroutines.delay

/** One action for all three entry points, including when the source changes in split screen. */
@Composable
internal fun rememberLegacyImport(controller: LegacyMigrationController): (() -> Boolean)? {
    val context = LocalContext.current
    var available by remember(controller) { mutableStateOf(controller.sourceAvailable()) }
    LifecycleResumeEffect(context, controller) {
        fun refresh() {
            available = controller.sourceAvailable()
            // Once receiving has begun, the archive can finish independently of the sender.
            if (!available) controller.dismissIfWaiting()
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_PACKAGE_REMOVED &&
                    intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                ) return
                refresh()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
            addDataSchemeSpecificPart(LegacyMigrationController.LEGACY_PACKAGE, PatternMatcher.PATTERN_LITERAL)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        // Suspension broadcasts carry a package list instead of a package URI.
        val suspension = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGES_SUSPENDED)
            addAction(Intent.ACTION_PACKAGES_UNSUSPENDED)
        }
        ContextCompat.registerReceiver(context, receiver, suspension, ContextCompat.RECEIVER_NOT_EXPORTED)
        refresh()
        onPauseOrDispose { context.unregisterReceiver(receiver) }
    }
    if (!available) return null
    return {
        val started = controller.start()
        if (!started) available = controller.sourceAvailable()
        started
    }
}

@Composable
internal fun LegacyMigrationHost(
    controller: LegacyMigrationController,
    onRetry: (() -> Boolean)?,
    showLocal: Boolean,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    if (state == LegacyMigrationState.Idle) return
    val waiting = state as? LegacyMigrationState.Waiting
    val remaining = key(waiting) {
        val initial = waiting?.let(controller::remainingSeconds) ?: 0
        val seconds by produceState(initial, waiting) {
            if (waiting == null || waiting.command.isEmpty()) return@produceState
            while (value > 0) {
                delay(1_000)
                value = controller.remainingSeconds(waiting)
            }
        }
        seconds
    }
    val title = stringResource(R.string.import_legacy_title)
    val context = LocalContext.current
    val copy = key(waiting?.deadlineNanos) { rememberCopyConfirmation(context) }
    val importing = state == LegacyMigrationState.Importing
    AppDialog(
        dismissOnClickOutside = false,
        dismissOnBackPress = !importing,
        onDismissRequest = { if (!importing) controller.dismiss() },
        title = { Text(title) },
        text = {
            StateSwap(state, contentKey = { it::class }) { page ->
                Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when (page) {
                        LegacyMigrationState.Idle -> Unit
                        is LegacyMigrationState.Waiting -> {
                            Text(stringResource(R.string.import_legacy_steps))
                            TransferWaitingStatus(
                                ready = page.command.isNotEmpty(),
                                remaining = remaining,
                            )
                        }
                        is LegacyMigrationState.Receiving -> {
                            Text(stringResource(R.string.import_legacy_receiving, formatBytes(page.bytes)))
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                        LegacyMigrationState.Reading, LegacyMigrationState.Importing -> {
                            Text(stringResource(if (page == LegacyMigrationState.Reading) {
                                R.string.import_legacy_scanning
                            } else R.string.import_legacy_starting))
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                        is LegacyMigrationState.Review -> {
                            Text(stringResource(R.string.import_legacy_review))
                            page.items.forEachIndexed { index, item ->
                                val info = item.inspection
                                val distro = info as? BackupInspection.Distro
                                val name = when (info) {
                                    is BackupInspection.Distro -> info.name ?: stringResource(info.distribution.label)
                                    is BackupInspection.TermuxEnv -> info.name ?: stringResource(R.string.termux_default_environment)
                                    else -> item.displayName
                                }
                                val kind = if (distro != null) stringResource(R.string.runtime_proot_short)
                                    else stringResource(R.string.termux_default_environment)
                                CheckRow(
                                    label = keepTogether(name),
                                    checked = index in page.checked,
                                    supporting = facts(kind.takeIf { it != name }, formatBytes(item.file.length())),
                                ) { selected ->
                                    controller.setChecked(page, index, selected)
                                }
                            }
                            page.incompatible.forEach { item ->
                                val reason = item.inspection as BackupInspection.ArchMismatch
                                CheckRow(
                                    label = keepTogether(item.displayName),
                                    checked = false,
                                    enabled = false,
                                    supporting = stringResource(
                                        R.string.import_arch_mismatch, reason.packageArch.name.lowercase(),
                                        reason.deviceArch.name.lowercase(),
                                    ),
                                    onChecked = {},
                                )
                            }
                        }
                        LegacyMigrationState.Expired -> Text(stringResource(R.string.import_legacy_expired))
                        is LegacyMigrationState.Failed -> Text(migrationFailureText(page))
                        is LegacyMigrationState.Submitted -> {
                            Text(
                                if (showLocal) {
                                    stringResource(R.string.import_legacy_submitted, page.count)
                                } else {
                                    stringResource(
                                        R.string.import_legacy_submitted_hidden,
                                        page.count,
                                        keepTogether(stringResource(R.string.show_local_environments)),
                                        keepTogether(stringResource(R.string.home_display)),
                                    )
                                },
                                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                            if (page.failed > 0) Text(stringResource(R.string.import_legacy_skipped, page.failed))
                        }
                    }
                }
            }
        },
        confirmButton = {
            StateSwap(state, contentKey = { it::class }) { page ->
                when (page) {
                    is LegacyMigrationState.Waiting -> {
                        val ready = page.command.isNotEmpty() && remaining > 0
                        val opacity by animateFloatAsState(
                            if (ready) 1f else 0f,
                            tween(SHORT_UI_TRANSITION_MS),
                            label = "copy readiness",
                        )
                        ActionTextButton(
                            enabled = ready,
                            modifier = Modifier.alpha(opacity).then(
                                if (ready) Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                                else Modifier.clearAndSetSemantics {},
                            ),
                            onClick = {
                                if (controller.state.value === page && controller.remainingSeconds(page) > 0) {
                                    copy.copy(title, page.command, item = "migration", sensitive = true)
                                }
                            },
                        ) {
                            val copyLabel = stringResource(R.string.import_legacy_copy)
                            val copiedLabel = stringResource(R.string.copied)
                            Box {
                                // Preserve the button's contribution to the wrapping action row.
                                Text(copyLabel, Modifier.alpha(0f).clearAndSetSemantics {})
                                Text(copiedLabel, Modifier.alpha(0f).clearAndSetSemantics {})
                                val copied = copy.copied != null
                                Crossfade(copied, animationSpec = tween(SHORT_UI_TRANSITION_MS), label = "copy confirmation") { shown ->
                                    Text(
                                        if (shown) copiedLabel else copyLabel,
                                        if (shown == copied) Modifier else Modifier.clearAndSetSemantics {},
                                    )
                                }
                            }
                        }
                    }
                    is LegacyMigrationState.Review -> Reveal(visible = page.checked.isNotEmpty()) {
                        ActionTextButton(onClick = { controller.importSelected(page) }) {
                            Text(stringResource(R.string.start_import))
                        }
                    }
                    is LegacyMigrationState.Failed, LegacyMigrationState.Expired ->
                        Reveal(visible = onRetry != null && page.canRetryTransfer()) {
                            ActionTextButton(onClick = { onRetry?.invoke() }) { Text(stringResource(R.string.retry)) }
                        }
                    is LegacyMigrationState.Submitted ->
                        ActionTextButton(onClick = controller::dismiss) { Text(stringResource(R.string.close)) }
                    else -> Unit
                }
            }
        },
        dismissButton = {
            Reveal(visible = !importing && state !is LegacyMigrationState.Submitted) {
                ActionTextButton(onClick = controller::dismiss) {
                    StateSwap(state is LegacyMigrationState.Failed || state == LegacyMigrationState.Expired) { ended ->
                        Text(stringResource(if (ended) R.string.close else R.string.cancel))
                    }
                }
            }
        },
    )
}

@Composable
private fun TransferWaitingStatus(ready: Boolean, remaining: Int) {
    val preparing = stringResource(R.string.import_legacy_preparing)
    val clock = "${remaining / 60}:${(remaining % 60).toString().padStart(2, '0')}"
    val countdown = stringResource(R.string.import_legacy_remaining, keepTogether(clock))
    Box {
        // Measure both labels at the current width and font scale; neither changes the panel height.
        val measureOnly = Modifier.alpha(0f).clearAndSetSemantics {}
        Text(preparing, measureOnly)
        Text(countdown, measureOnly)
        Crossfade(ready, animationSpec = tween(SHORT_UI_TRANSITION_MS), label = "transfer readiness") { shown ->
            Text(
                if (shown) countdown else preparing,
                if (shown == ready) Modifier else Modifier.clearAndSetSemantics {},
            )
        }
    }
}

internal fun LegacyMigrationState.canRetryTransfer(): Boolean = when (this) {
    LegacyMigrationState.Expired -> true
    is LegacyMigrationState.Failed -> stage != LegacyFailureStage.Records &&
        stage != LegacyFailureStage.Submission &&
        reason !is BackupInspection.ArchMismatch && reason != BackupInspection.Unsupported
    else -> false
}

@Composable
private fun migrationFailureText(failure: LegacyMigrationState.Failed): String = when (val reason = failure.reason) {
    BackupInspection.NoSpace -> stringResource(R.string.import_legacy_no_space)
    is BackupInspection.ArchMismatch -> stringResource(
        R.string.import_arch_mismatch, reason.packageArch.name.lowercase(), reason.deviceArch.name.lowercase(),
    )
    else -> stringResource(
        when (failure.stage) {
            LegacyFailureStage.Preparation -> R.string.import_legacy_prepare_failed
            LegacyFailureStage.Transfer -> R.string.import_legacy_failed
            LegacyFailureStage.Inspection -> if (reason == BackupInspection.Unsupported) {
                R.string.import_legacy_unrecognized
            } else R.string.import_legacy_inspection_failed
            LegacyFailureStage.Submission -> R.string.import_legacy_not_queued
            LegacyFailureStage.Records -> R.string.import_legacy_records_failed
        },
    )
}
