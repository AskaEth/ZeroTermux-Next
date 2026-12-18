package dev.zerotermux.environment.ui

import androidx.compose.runtime.Composable
import dev.zerotermux.R
import dev.zerotermux.common.BatchActionBar
import dev.zerotermux.common.BatchBarAction
import dev.zerotermux.common.stringResource

/** The home page's selection bar: start, stop, export, clone and delete the selected items. */
@Composable
internal fun EnvironmentBatchBar(
    canStart: Boolean,
    canStop: Boolean,
    canExport: Boolean,
    canClone: Boolean,
    canDelete: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onExport: () -> Unit,
    onClone: () -> Unit,
    onDelete: () -> Unit,
) {
    val actions = listOf(
        BatchBarAction(R.drawable.ic_play, stringResource(R.string.start), canStart, onStart),
        BatchBarAction(R.drawable.ic_stop, stringResource(R.string.stop), canStop, onStop),
        BatchBarAction(R.drawable.ic_export, stringResource(R.string.action_export), canExport, onExport),
        BatchBarAction(R.drawable.ic_copy, stringResource(R.string.action_clone), canClone, onClone),
        BatchBarAction(R.drawable.ic_delete, stringResource(R.string.action_delete), canDelete, onDelete, destructive = true),
    )
    BatchActionBar(actions)
}
