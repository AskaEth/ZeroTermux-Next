package dev.zerotermux.app

import dev.zerotermux.files.ConflictChoice
import dev.zerotermux.files.FileEntry
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileJob
import dev.zerotermux.files.FileJobKind
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileLocation
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.files.FilePane
import dev.zerotermux.files.FileSelection
import dev.zerotermux.files.PaneContent
import dev.zerotermux.files.PaneSide
import dev.zerotermux.files.RootAnswer
import dev.zerotermux.files.TransferProgress
import dev.zerotermux.files.TransferResult
import dev.zerotermux.files.data.FileSystem
import dev.zerotermux.files.data.copyEntries
import dev.zerotermux.files.data.deleteEntries
import dev.zerotermux.files.data.moveEntries
import dev.zerotermux.files.data.childPath
import dev.zerotermux.files.data.parentPath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How a location's tree is reached right now. */
internal sealed interface TreeAccess {
    data class Ready(val tree: FileSystem, val throughRoot: Boolean, val canAskRoot: Boolean = false) : TreeAccess

    /** The phone without "All files access". */
    data object NeedsStoragePermission : TreeAccess

    /** An SSH host that needs a sign-in; the app shows the authentication dialog. */
    data object NeedsSignIn : TreeAccess

    data class Unavailable(val failure: FileFailure) : TreeAccess
}

/**
 * The state behind the Files page and the "Send to" folder picker: one [FileSystem] per pane,
 * the directory each shows, the selection and the running operation. Trees are opened through
 * [openTree], which the view model wires to the phone, the environments and SSH; a pane that needs
 * a grant, a root answer or a sign-in shows that state until [reopen] or [attach] gives it a tree.
 */
internal class FilesController(
    private val scope: CoroutineScope,
    locations: Map<PaneSide, FileLocation>,
    private val openTree: suspend (FileLocation) -> TreeAccess,
    /** Asks for root for the phone pane; true when it was granted. */
    private val askRoot: suspend () -> RootAnswer = { RootAnswer.Refused },
) {
    private class PaneState(
        val location: FileLocation,
        var tree: FileSystem? = null,
        var throughRoot: Boolean = false,
        var canAskRoot: Boolean = false,
        var askingRoot: Boolean = false,
        var rootRefusal: RootAnswer? = null,
        var directory: String? = null,
        var content: PaneContent = PaneContent.Loading,
    )

    private val states = locations.mapValues { (_, location) -> PaneState(location) }
    private val flows = locations.mapValues { (side, _) -> MutableStateFlow(snapshot(side)) }

    fun pane(side: PaneSide): StateFlow<FilePane> = requireNotNull(flows[side]).asStateFlow()

    private val _selection = MutableStateFlow<FileSelection?>(null)
    val selection: StateFlow<FileSelection?> = _selection.asStateFlow()

    /** The pane last touched: new folders go there. The right pane is what the page was opened for. */
    private val _active = MutableStateFlow(if (PaneSide.Right in locations) PaneSide.Right else PaneSide.Left)
    val active: StateFlow<PaneSide> = _active.asStateFlow()

    fun activate(side: PaneSide) {
        if (side in states) _active.value = side
    }

    private val _job = MutableStateFlow<FileJob?>(null)
    val job: StateFlow<FileJob?> = _job.asStateFlow()

    private var running: Job? = null
    private var conflictAnswer: CompletableDeferred<ConflictChoice>? = null

    /**
     * Opens every pane's tree. Not done in the constructor: the view model's scope runs a launch
     * at once, and a tree that needs the controller (an SFTP sign-in hands its tree back to it)
     * would see none.
     */
    fun start() {
        states.keys.forEach { reopen(it) }
    }

    private fun state(side: PaneSide) = requireNotNull(states[side])

    private fun snapshot(side: PaneSide): FilePane {
        val s = state(side)
        val tree = s.tree
        val directory = s.directory
        return FilePane(
            location = s.location,
            name = null,
            directory = directory,
            top = tree?.top,
            canAskRoot = s.canAskRoot,
            canCreate = tree != null && directory != null && tree.canCreateIn(directory),
            askingRoot = s.askingRoot,
            throughRoot = s.throughRoot,
            rootRefusal = s.rootRefusal,
            content = s.content,
        )
    }

    private fun publish(side: PaneSide) {
        flows[side]?.value = snapshot(side)
    }

    /** Opens the pane's tree again: after a grant, a root answer, or a lost connection. */
    fun reopen(side: PaneSide, startAt: String? = null) {
        val s = state(side)
        s.content = PaneContent.Loading
        publish(side)
        scope.launch {
            val previous = s.tree
            s.tree = null
            previous?.let { withContext(NonCancellable) { it.close() } }
            when (val access = openTree(s.location)) {
                is TreeAccess.Ready -> attach(side, access, startAt)
                TreeAccess.NeedsStoragePermission -> show(side, PaneContent.NeedsStoragePermission)
                TreeAccess.NeedsSignIn -> show(side, PaneContent.Connecting)
                is TreeAccess.Unavailable -> show(side, PaneContent.Failed(access.failure))
            }
        }
    }

    /** Gives the pane a tree that was opened outside [openTree], such as a finished SSH sign-in. */
    fun attach(side: PaneSide, access: TreeAccess.Ready, startAt: String? = null) {
        val s = state(side)
        s.tree = access.tree
        s.throughRoot = access.throughRoot
        s.canAskRoot = access.canAskRoot
        scope.launch {
            val start = startAt ?: guarded(side) { access.tree.start() } ?: return@launch
            list(side, start)
        }
    }

    /** The SSH sign-in ended without a connection; [failure] is null for a cancel. */
    fun signInEnded(side: PaneSide, failure: FileFailure?) {
        show(side, PaneContent.Disconnected(failure))
    }

    private fun show(side: PaneSide, content: PaneContent) {
        state(side).content = content
        publish(side)
    }

    /** Runs [block] against the pane's tree, turning a failure into the pane's failed state. */
    private suspend fun <T> guarded(side: PaneSide, block: suspend () -> T): T? = try {
        block()
    } catch (e: FileOperationException) {
        val content = if (e.failure == FileFailure.Connection) {
            PaneContent.Disconnected(FileFailure.Connection)
        } else {
            PaneContent.Failed(e.failure)
        }
        show(side, content)
        null
    }

    private suspend fun list(side: PaneSide, directory: String) {
        val s = state(side)
        val tree = s.tree ?: return
        val entries = guarded(side) { tree.list(directory) } ?: return
        s.directory = directory
        s.content = PaneContent.Listed(
            entries.sortedWith(ENTRY_ORDER),
            fixed = entries.filterNot { tree.canChange(it.path) }.map { it.path }.toSet(),
        )
        // Leaving a directory ends the selection made in it.
        if (_selection.value?.side == side) _selection.value = null
        publish(side)
    }

    /** Jumps to [directory], an ancestor of where the pane is, as a tap on its path does. */
    fun goTo(side: PaneSide, directory: String) {
        if (state(side).tree == null) return
        activate(side)
        scope.launch { list(side, directory) }
    }

    fun open(side: PaneSide, entry: FileEntry) {
        if (entry.kind != FileKind.Directory && !entry.linkToDirectory) return
        activate(side)
        scope.launch { list(side, entry.path) }
    }

    /** Asks for root and, once granted, shows the whole phone from "/". */
    fun climbWithRoot(side: PaneSide) {
        val s = state(side)
        if (!s.canAskRoot || s.askingRoot) return
        s.askingRoot = true
        publish(side)
        scope.launch {
            val answer = askRoot()
            s.askingRoot = false
            if (answer == RootAnswer.Granted) {
                reopen(side, startAt = "/")
            } else {
                s.rootRefusal = answer
                publish(side)
            }
        }
    }

    fun dismissRootRefusal(side: PaneSide) {
        state(side).rootRefusal = null
        publish(side)
    }

    fun refresh(side: PaneSide) {
        val s = state(side)
        val directory = s.directory
        if (s.tree == null) {
            reopen(side)
        } else if (directory != null) {
            scope.launch { list(side, directory) }
        } else {
            reopen(side)
        }
    }

    fun toggle(side: PaneSide, entry: FileEntry) {
        val listed = state(side).content as? PaneContent.Listed
        if (entry.mountPoint || listed == null || entry.path in listed.fixed) return
        val current = _selection.value
        val paths = if (current?.side == side) current.paths else emptySet()
        val next = if (entry.path in paths) paths - entry.path else paths + entry.path
        _selection.value = if (next.isEmpty()) null else FileSelection(side, next)
        activate(side)
    }

    fun selectAll(side: PaneSide) {
        val listed = state(side).content as? PaneContent.Listed ?: return
        val all = listed.entries.filterNot { it.mountPoint || it.path in listed.fixed }.map { it.path }.toSet()
        val current = _selection.value?.paths.orEmpty()
        _selection.value = if (current == all || all.isEmpty()) null else FileSelection(side, all)
    }

    fun clearSelection() {
        _selection.value = null
    }

    /** The selected entries, for dialogs that name them. */
    fun selectedEntries(): List<FileEntry> {
        val selection = _selection.value ?: return emptyList()
        val entries = (state(selection.side).content as? PaneContent.Listed)?.entries ?: return emptyList()
        return entries.filter { it.path in selection.paths }
    }

    fun makeDirectory(side: PaneSide, name: String) = quick(side, FileJobKind.MakeDirectory, name) { tree, directory ->
        tree.makeDirectory(childPath(directory, name))
    }

    fun rename(entry: FileEntry, name: String) {
        val side = _selection.value?.side ?: return
        quick(side, FileJobKind.Rename, entry.name) { tree, directory ->
            tree.rename(entry.path, childPath(directory, name))
        }
    }

    /** An operation that finishes at once: no progress dialog, only a failure if there is one. */
    private fun quick(side: PaneSide, kind: FileJobKind, name: String, block: suspend (FileSystem, String) -> Unit) {
        val s = state(side)
        val tree = s.tree ?: return
        val directory = s.directory ?: return
        _selection.value = null
        scope.launch {
            try {
                block(tree, directory)
            } catch (e: FileOperationException) {
                _job.value = FileJob.Finished(kind, TransferResult(0, 0, e.failure, name))
            }
            refresh(side)
        }
    }

    fun copy() = transfer(FileJobKind.Copy)

    fun move() = transfer(FileJobKind.Move)

    private fun transfer(kind: FileJobKind) {
        val selection = _selection.value ?: return
        val from = state(selection.side)
        val toSide = PaneSide.entries.first { it != selection.side }
        val to = state(toSide)
        val source = from.tree ?: return
        val target = to.tree ?: return
        val directory = to.directory ?: return
        val paths = selection.paths.toList()
        _selection.value = null
        launchJob(kind, refresh = listOf(selection.side, toSide)) { progress ->
            if (kind == FileJobKind.Copy) {
                copyEntries(source, paths, target, directory, ::askConflict, progress)
            } else {
                moveEntries(source, paths, target, directory, ::askConflict, progress)
            }
        }
    }

    fun delete() {
        val selection = _selection.value ?: return
        val tree = state(selection.side).tree ?: return
        val paths = selection.paths.toList()
        _selection.value = null
        launchJob(FileJobKind.Delete, refresh = listOf(selection.side)) { progress ->
            deleteEntries(tree, paths, progress)
        }
    }

    /**
     * Runs a transfer with its progress dialog. A clean result closes the dialog; a failure or a
     * partial result stays until dismissed. The panes refresh either way, so what made it shows.
     */
    fun launchJob(
        kind: FileJobKind,
        refresh: List<PaneSide>,
        work: suspend (progress: (TransferProgress) -> Unit) -> TransferResult,
    ) {
        if (running?.isActive == true) return
        _job.value = FileJob.Running(kind, TransferProgress(null, 0, null, 0, null))
        running = scope.launch {
            try {
                val result = work { progress -> _job.value = FileJob.Running(kind, progress) }
                _job.value = if (result.failure == null && kind != FileJobKind.Send) null else FileJob.Finished(kind, result)
            } catch (e: CancellationException) {
                _job.value = null
                throw e
            } catch (e: FileOperationException) {
                _job.value = FileJob.Finished(kind, TransferResult(0, 0, e.failure))
            } finally {
                withContext(NonCancellable) { refresh.forEach(::refresh) }
            }
        }
    }

    private suspend fun askConflict(entry: FileEntry): ConflictChoice {
        val previous = _job.value
        val answer = CompletableDeferred<ConflictChoice>()
        conflictAnswer = answer
        _job.value = FileJob.Conflict(previous?.kind ?: FileJobKind.Copy, entry.name, entry.kind == FileKind.Directory)
        return try {
            answer.await()
        } finally {
            conflictAnswer = null
            if (previous != null && _job.value is FileJob.Conflict) _job.value = previous
        }
    }

    /** The same wait for callers that only have a name, such as a share. */
    suspend fun askConflict(name: String): ConflictChoice =
        askConflict(FileEntry(name, name, FileKind.File, null, null))

    fun answerConflict(choice: ConflictChoice) {
        conflictAnswer?.complete(choice)
    }

    fun cancelJob() {
        running?.cancel()
    }

    fun dismissJob() {
        if (_job.value is FileJob.Finished) _job.value = null
    }

    /** The tree and directory a pane shows, for operations that start outside the page. */
    fun target(side: PaneSide): Pair<FileSystem, String>? {
        val s = state(side)
        val tree = s.tree ?: return null
        val directory = s.directory ?: return null
        return tree to directory
    }

    fun close() {
        running?.cancel()
        states.values.forEach { s ->
            val tree = s.tree ?: return@forEach
            s.tree = null
            scope.launch { withContext(NonCancellable) { tree.close() } }
        }
    }

    private companion object {
        /** Folders first, then by name as people read it, the way file managers list. */
        val ENTRY_ORDER: Comparator<FileEntry> = compareBy<FileEntry> {
            if (it.kind == FileKind.Directory || it.linkToDirectory) 0 else 1
        }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
    }
}
