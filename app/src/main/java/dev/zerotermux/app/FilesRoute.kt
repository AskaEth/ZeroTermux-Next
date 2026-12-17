package dev.zerotermux.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zerotermux.R
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.stringResource
import dev.zerotermux.files.RootAnswer
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.ui.displayName
import dev.zerotermux.files.ConflictChoice
import dev.zerotermux.files.FileJob
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileLocation
import dev.zerotermux.files.FilePane
import dev.zerotermux.files.PaneSide
import dev.zerotermux.files.SharedFiles
import dev.zerotermux.files.ui.FileDeleteDialog
import dev.zerotermux.files.ui.FileJobDialog
import dev.zerotermux.files.ui.FileNameDialog
import dev.zerotermux.files.ui.FilesPage
import dev.zerotermux.files.ui.FilesPageActions
import dev.zerotermux.files.ui.SendToPage
import dev.zerotermux.ssh.SshHost

/** The pane's display name: the environment's or host's name, null (the phone) otherwise. */
@Composable
private fun FilePane.named(environments: List<LinuxEnvironment>, hosts: List<SshHost>): FilePane = copy(
    name = when (val at = location) {
        FileLocation.Phone -> null
        is FileLocation.Environment -> environments.find { it.id == at.environmentId }?.displayName()
        is FileLocation.SshHost -> hosts.find { it.id == at.hostId }?.name
    },
)

/** The actions every pane view shares, bound to one controller. */
private fun paneActions(controller: FilesController, onGrantStorage: () -> Unit, onNewFolder: () -> Unit,
    onRename: () -> Unit, onDelete: () -> Unit) = FilesPageActions(
    onOpen = controller::open,
    onToggle = controller::toggle,
    onGoTo = controller::goTo,
    onAskRoot = controller::climbWithRoot,
    onActivate = controller::activate,
    onRetry = controller::refresh,
    onGrantStorage = onGrantStorage,
    onConnect = { controller.reopen(PaneSide.Right) },
    onNewFolder = onNewFolder,
    onCopy = controller::copy,
    onMove = controller::move,
    onRename = onRename,
    onDelete = onDelete,
)

/** The Files page with its dialogs: name a folder, rename, confirm a delete, follow a transfer. */
@Composable
internal fun FilesRoute(
    controller: FilesController,
    environments: List<LinuxEnvironment>,
    hosts: List<SshHost>,
    onGrantStorage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val left by controller.pane(PaneSide.Left).collectAsStateWithLifecycle()
    val right by controller.pane(PaneSide.Right).collectAsStateWithLifecycle()
    val selection by controller.selection.collectAsStateWithLifecycle()
    val active by controller.active.collectAsStateWithLifecycle()
    var newFolderSide by rememberSaveable { mutableStateOf<PaneSide?>(null) }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    FilesPage(
        left = left.named(environments, hosts),
        right = right.named(environments, hosts),
        active = active,
        selection = selection,
        actions = paneActions(controller, onGrantStorage, onNewFolder = { newFolderSide = active },
            onRename = { renaming = true }, onDelete = { confirmDelete = true }),
        modifier = modifier,
    )
    newFolderSide?.let { side ->
        FileNameDialog(
            title = stringResource(R.string.files_new_folder),
            label = stringResource(R.string.files_folder_name),
            confirm = stringResource(R.string.files_create),
            initial = "",
            onConfirm = { name ->
                newFolderSide = null
                controller.makeDirectory(side, name)
            },
            onDismiss = { newFolderSide = null },
        )
    }
    val renamed = if (renaming) controller.selectedEntries().singleOrNull() else null
    if (renaming && renamed == null) renaming = false
    renamed?.let { entry ->
        FileNameDialog(
            title = stringResource(R.string.files_rename),
            label = stringResource(R.string.files_name),
            confirm = stringResource(R.string.files_rename),
            initial = entry.name,
            onConfirm = { name ->
                renaming = false
                controller.rename(entry, name)
            },
            onDismiss = { renaming = false },
            selectStem = entry.kind != FileKind.Directory,
        )
    }
    if (confirmDelete) {
        val entries = controller.selectedEntries()
        val side = selection?.side
        if (entries.isEmpty() || side == null) {
            confirmDelete = false
        } else {
            FileDeleteDialog(
                names = entries.map { it.name },
                throughRoot = (if (side == PaneSide.Left) left else right).throughRoot,
                onConfirm = {
                    confirmDelete = false
                    controller.delete()
                },
                onDismiss = { confirmDelete = false },
            )
        }
    }
    for (pane in listOf(left, right)) {
        val refusal = pane.rootRefusal ?: continue
        val side = if (pane === left) PaneSide.Left else PaneSide.Right
        AlertDialog(
            onDismissRequest = { controller.dismissRootRefusal(side) },
            title = { Text(stringResource(R.string.files_root_failed_title)) },
            text = {
                Text(
                    when (refusal) {
                        is RootAnswer.GrantInManager ->
                            stringResource(R.string.runtime_root_grant_in_manager, keepTogether(refusal.managerName))
                        else -> stringResource(R.string.files_root_refused_body)
                    },
                )
            },
            confirmButton = {
                ActionTextButton(onClick = { controller.dismissRootRefusal(side) }) { Text(stringResource(R.string.close)) }
            },
        )
    }
    JobDialog(controller, sentTo = null, onDone = {})
}

@Composable
private fun JobDialog(controller: FilesController, sentTo: String?, onDone: () -> Unit) {
    val job by controller.job.collectAsStateWithLifecycle()
    job?.let { shown ->
        FileJobDialog(
            job = shown,
            onCancel = controller::cancelJob,
            onReplace = { controller.answerConflict(ConflictChoice.Replace) },
            onSkip = { controller.answerConflict(ConflictChoice.Skip) },
            onDismiss = {
                val succeeded = shown is FileJob.Finished && shown.result.failure == null
                controller.dismissJob()
                if (succeeded) onDone()
            },
            sentTo = sentTo,
        )
    }
}

/**
 * "Send to" for files the system share sheet handed over: choose an environment or host, then a
 * folder in it. [controller] is the chosen destination's single pane, null while choosing.
 */
@Composable
internal fun SendToRoute(
    files: SharedFiles,
    controller: FilesController?,
    environments: List<LinuxEnvironment>,
    hosts: List<SshHost>,
    onPick: (FileLocation) -> Unit,
    onSend: () -> Unit,
    onGrantStorage: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var newFolder by rememberSaveable { mutableStateOf(false) }
    val pane = controller?.pane(PaneSide.Right)?.collectAsStateWithLifecycle()?.value
    SendToPage(
        files = files,
        environments = environments,
        hosts = hosts,
        pane = pane?.named(environments, hosts),
        paneActions = controller?.let {
            paneActions(it, onGrantStorage, onNewFolder = { newFolder = true }, onRename = {}, onDelete = {})
        } ?: EMPTY_ACTIONS,
        onPick = onPick,
        onSend = onSend,
        onNewFolder = { newFolder = true },
        modifier = modifier,
    )
    if (controller != null) {
        if (newFolder) {
            FileNameDialog(
                title = stringResource(R.string.files_new_folder),
                label = stringResource(R.string.files_folder_name),
                confirm = stringResource(R.string.files_create),
                initial = "",
                onConfirm = { name ->
                    newFolder = false
                    controller.makeDirectory(PaneSide.Right, name)
                },
                onDismiss = { newFolder = false },
            )
        }
        JobDialog(controller, sentTo = pane?.directory, onDone = onDone)
    }
}

private val EMPTY_ACTIONS = FilesPageActions(
    { _, _ -> }, { _, _ -> }, { _, _ -> }, {}, {}, {}, {}, {}, {}, {}, {}, {}, {},
)
