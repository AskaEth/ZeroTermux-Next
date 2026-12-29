package dev.zerotermux.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PatternMatcher
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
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
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.rememberCopyConfirmation
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.environment.formatBytes
import dev.zerotermux.environment.label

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
internal fun LegacyMigrationHost(controller: LegacyMigrationController, onRetry: (() -> Boolean)?) {
    val state by controller.state.collectAsStateWithLifecycle()
    if (state == LegacyMigrationState.Idle) return
    val review = state as? LegacyMigrationState.Review
    var checked by remember(review) { mutableStateOf(review?.items?.indices?.toSet().orEmpty()) }
    val title = stringResource(R.string.import_legacy_title)
    val copy = rememberCopyConfirmation(LocalContext.current)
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
                        is LegacyMigrationState.Waiting -> Text(stringResource(R.string.import_legacy_steps))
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
                                    checked = index in checked,
                                    supporting = facts(kind.takeIf { it != name }, formatBytes(item.file.length())),
                                ) { selected ->
                                    checked = if (selected) checked + index else checked - index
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
                        is LegacyMigrationState.Failed -> Text(when (val reason = page.reason) {
                            BackupInspection.NoSpace -> stringResource(R.string.import_no_space)
                            is BackupInspection.ArchMismatch -> stringResource(
                                R.string.import_arch_mismatch, reason.packageArch.name.lowercase(),
                                reason.deviceArch.name.lowercase(),
                            )
                            BackupInspection.Unsupported -> stringResource(R.string.unsupported_import)
                            else -> stringResource(R.string.import_legacy_failed)
                        })
                        is LegacyMigrationState.Submitted -> {
                            Text(
                                stringResource(R.string.import_legacy_submitted, page.count),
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
                    is LegacyMigrationState.Waiting -> ActionTextButton(
                        enabled = page.command.isNotEmpty(),
                        onClick = { copy.copy(title, page.command, item = "migration", sensitive = true) },
                    ) {
                        StateSwap(copy.copied != null) { copied ->
                            Text(stringResource(if (copied) R.string.copied else R.string.import_legacy_copy))
                        }
                    }
                    is LegacyMigrationState.Review -> Reveal(visible = checked.isNotEmpty()) {
                        ActionTextButton(onClick = { controller.importSelected(checked) }) {
                            Text(stringResource(R.string.start_import))
                        }
                    }
                    is LegacyMigrationState.Failed, LegacyMigrationState.Expired ->
                        Reveal(visible = onRetry != null) {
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
                ActionTextButton(onClick = controller::dismiss) { Text(stringResource(R.string.cancel)) }
            }
        },
    )
}
