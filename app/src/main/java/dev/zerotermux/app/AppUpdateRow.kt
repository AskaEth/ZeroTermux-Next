package dev.zerotermux.app

import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zerotermux.R
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.formatBytes
import dev.zerotermux.update.AppUpdate
import dev.zerotermux.update.AppUpdateFailure

/**
 * The About page's update row: a tap checks by hand; a found version offers Download, a finished
 * download Install. The automatic check at launch stays silent unless it finds a version, so
 * "up to date" and "could not check" only ever answer a tap here.
 */
@Composable
internal fun AppUpdateRow(model: PrototypeViewModel) {
    val update by model.appUpdate.collectAsStateWithLifecycle()
    when (val state = update) {
        is AppUpdate.Available -> AppActionRow(
            stringResource(R.string.update_available, state.release.versionName),
            onClick = model::downloadUpdate,
            icon = R.drawable.ic_cloud_download,
            trailing = { Button(onClick = model::downloadUpdate) { Text(stringResource(R.string.update_download)) } },
        )
        is AppUpdate.Downloading -> AppActionRow(
            stringResource(R.string.update_downloading),
            onClick = {},
            icon = R.drawable.ic_cloud_download,
            supporting = if (state.total > 0) {
                stringResource(R.string.files_job_bytes, formatBytes(state.done), formatBytes(state.total))
            } else {
                null
            },
        )
        is AppUpdate.Ready -> AppActionRow(
            stringResource(R.string.update_ready),
            onClick = model::installUpdate,
            icon = R.drawable.ic_check,
            trailing = { Button(onClick = model::installUpdate) { Text(stringResource(R.string.update_install)) } },
        )
        is AppUpdate.Failed -> AppActionRow(
            stringResource(R.string.update_failed),
            onClick = model::downloadUpdate,
            icon = R.drawable.ic_warning,
            supporting = stringResource(failureText(state.reason)),
            trailing = { Button(onClick = model::downloadUpdate) { Text(stringResource(R.string.update_retry)) } },
        )
        else -> AppActionRow(
            stringResource(R.string.update_check),
            onClick = { if (state != AppUpdate.Checking) model.checkForUpdate() },
            icon = R.drawable.ic_history,
            supporting = when (state) {
                AppUpdate.Checking -> stringResource(R.string.update_checking)
                AppUpdate.UpToDate -> stringResource(R.string.update_up_to_date)
                AppUpdate.CheckFailed -> stringResource(R.string.update_check_failed)
                else -> null
            },
            valueColor = MaterialTheme.colorScheme.error.takeIf { state == AppUpdate.CheckFailed },
        )
    }
}

private fun failureText(reason: AppUpdateFailure): Int = when (reason) {
    AppUpdateFailure.Unreachable -> R.string.update_failure_unreachable
    AppUpdateFailure.NoProgress -> R.string.update_failure_no_progress
    AppUpdateFailure.Verify -> R.string.update_failure_verify
    AppUpdateFailure.Space -> R.string.update_failure_space
    AppUpdateFailure.Failed -> R.string.update_failure_failed
}
