package dev.zerotermux.files.data

import dev.zerotermux.files.ConflictChoice
import dev.zerotermux.files.FileEntry
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.files.TransferProgress
import dev.zerotermux.files.TransferResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val PROGRESS_THROTTLE_NS = 100_000_000L

private class PlannedNode(
    val entry: FileEntry,
    val children: List<PlannedNode>,
    val totalItems: Int,
    val totalBytes: Long,
    /** Whether the subtree holds [FileKind.Other] entries, which no [FileSystem] can recreate. */
    val hasUncopyable: Boolean,
)

private class ProgressThrottle(
    private val callback: (TransferProgress) -> Unit,
) {
    private var lastEmitNs = 0L

    fun emit(progress: TransferProgress, force: Boolean = false) {
        val now = System.nanoTime()
        if (force || lastEmitNs == 0L || now - lastEmitNs >= PROGRESS_THROTTLE_NS) {
            lastEmitNs = now
            callback(progress)
        }
    }
}

/**
 * Copies [paths] from [source] into [directory] on [target] without following symlinks.
 * Rejects mount points and copying a directory into itself before any write occurs.
 */
internal suspend fun copyEntries(
    source: FileSystem,
    paths: List<String>,
    target: FileSystem,
    directory: String,
    conflict: suspend (FileEntry) -> ConflictChoice,
    progress: (TransferProgress) -> Unit,
): TransferResult {
    if (paths.isEmpty()) {
        progress(TransferProgress(null, 0, 0, 0L, 0L))
        return TransferResult(completed = 0, skipped = 0, failure = null)
    }
    val throttle = ProgressThrottle(progress)
    val planResult = planTrees(
        source = source,
        paths = paths,
        targetForSelfCheck = if (source === target) directory else null,
        throttle = throttle,
    )
    if (planResult.failure != null) {
        throttle.emit(TransferProgress(planResult.failedName, 0, null, 0L, null), force = true)
        return TransferResult(0, 0, planResult.failure, planResult.failedName)
    }
    val nodes = planResult.nodes
    val totalItems = nodes.sumOf { it.totalItems }
    val totalBytes = nodes.sumOf { it.totalBytes }
    val state = TransferState(totalItems = totalItems, totalBytes = totalBytes, throttle = throttle)
    state.emit(currentName = null, force = true)

    var completed = 0
    var skipped = 0
    for (topNode in nodes) {
        currentCoroutineContext().ensureActive()
        val outcome = try {
            copyTopLevel(source, topNode, target, directory, conflict, state)
        } catch (e: FileOperationException) {
            state.emit(topNode.entry.name, force = true)
            return TransferResult(completed, skipped, e.failure, e.failedNameOr(topNode.entry.name))
        }
        when (outcome) {
            TopLevelOutcome.Copied -> completed++
            TopLevelOutcome.Skipped -> skipped++
        }
    }
    state.emit(currentName = null, force = true)
    return TransferResult(completed = completed, skipped = skipped, failure = null)
}

/**
 * Moves [paths] from [source] into [directory] on [target] without following symlinks.
 * Within the same [FileSystem], attempts [FileSystem.rename] first; across trees or when rename
 * fails for a reason other than [FileFailure.AlreadyExists], copies everything first and deletes
 * the source entries only after the copy succeeds completely.
 */
internal suspend fun moveEntries(
    source: FileSystem,
    paths: List<String>,
    target: FileSystem,
    directory: String,
    conflict: suspend (FileEntry) -> ConflictChoice,
    progress: (TransferProgress) -> Unit,
): TransferResult {
    if (paths.isEmpty()) {
        progress(TransferProgress(null, 0, 0, 0L, 0L))
        return TransferResult(completed = 0, skipped = 0, failure = null)
    }
    val throttle = ProgressThrottle(progress)
    val planResult = planTrees(
        source = source,
        paths = paths,
        targetForSelfCheck = if (source === target) directory else null,
        throttle = throttle,
    )
    if (planResult.failure != null) {
        throttle.emit(TransferProgress(planResult.failedName, 0, null, 0L, null), force = true)
        return TransferResult(0, 0, planResult.failure, planResult.failedName)
    }
    val nodes = planResult.nodes
    val totalItems = nodes.sumOf { it.totalItems }
    val totalBytes = nodes.sumOf { it.totalBytes }
    val state = TransferState(totalItems = totalItems, totalBytes = totalBytes, throttle = throttle)
    state.emit(currentName = null, force = true)

    if (source === target) {
        return moveSameTree(source, nodes, directory, conflict, state)
    }
    return moveCrossTree(source, nodes, target, directory, conflict, state)
}

/**
 * Deletes [paths] from [fs] without following symlinks, refusing mount points before removing
 * anything.
 */
internal suspend fun deleteEntries(
    fs: FileSystem,
    paths: List<String>,
    progress: (TransferProgress) -> Unit,
): TransferResult {
    if (paths.isEmpty()) {
        progress(TransferProgress(null, 0, 0, 0L, 0L))
        return TransferResult(completed = 0, skipped = 0, failure = null)
    }
    val throttle = ProgressThrottle(progress)
    val planResult = planTrees(
        source = fs,
        paths = paths,
        targetForSelfCheck = null,
        throttle = throttle,
    )
    if (planResult.failure != null) {
        throttle.emit(TransferProgress(planResult.failedName, 0, null, 0L, null), force = true)
        return TransferResult(0, 0, planResult.failure, planResult.failedName)
    }
    val nodes = planResult.nodes
    val totalItems = nodes.sumOf { it.totalItems }
    val totalBytes = nodes.sumOf { it.totalBytes }
    val state = TransferState(totalItems = totalItems, totalBytes = totalBytes, throttle = throttle)
    state.emit(currentName = null, force = true)

    var completed = 0
    for (topNode in nodes) {
        currentCoroutineContext().ensureActive()
        val beforeItems = state.doneItems
        try {
            fs.delete(topNode.entry.path) { removedName ->
                state.doneItems = (state.doneItems + 1).coerceAtMost(beforeItems + topNode.totalItems)
                state.emit(removedName)
            }
        } catch (e: FileOperationException) {
            state.emit(topNode.entry.name, force = true)
            return TransferResult(completed, 0, e.failure, topNode.entry.name)
        }
        state.doneItems = beforeItems + topNode.totalItems
        state.doneBytes += topNode.totalBytes
        completed++
        state.emit(topNode.entry.name)
    }
    state.emit(currentName = null, force = true)
    return TransferResult(completed = completed, skipped = 0, failure = null)
}

private suspend fun moveSameTree(
    fs: FileSystem,
    nodes: List<PlannedNode>,
    directory: String,
    conflict: suspend (FileEntry) -> ConflictChoice,
    state: TransferState,
): TransferResult {
    var completed = 0
    var skipped = 0
    for (topNode in nodes) {
        currentCoroutineContext().ensureActive()
        val entry = topNode.entry
        if (entry.kind == FileKind.Other) {
            skipped++
            state.doneItems += topNode.totalItems
            state.emit(entry.name)
            continue
        }
        val destPath = childPath(directory, entry.name)
        if (destPath == entry.path) {
            completed++
            state.doneItems += topNode.totalItems
            state.doneBytes += topNode.totalBytes
            state.emit(entry.name)
            continue
        }
        val existingDest = try {
            fs.stat(destPath)
        } catch (e: FileOperationException) {
            state.emit(entry.name, force = true)
            return TransferResult(completed, skipped, e.failure, entry.name)
        }
        if (existingDest != null) {
            // A tree holding FileKind.Other entries can only move by rename; with the
            // destination taken there is no lossless copy, so the whole top level is skipped.
            if (topNode.hasUncopyable || conflict(entry) == ConflictChoice.Skip) {
                skipped++
                state.doneItems += topNode.totalItems
                state.doneBytes += topNode.totalBytes
                state.emit(entry.name)
                continue
            }
            try {
                copyNode(fs, topNode, fs, destPath, existingDest, state)
                fs.delete(entry.path)
            } catch (e: FileOperationException) {
                state.emit(entry.name, force = true)
                return TransferResult(completed, skipped, e.failure, entry.name)
            }
            completed++
            continue
        }
        var renamed = false
        try {
            fs.rename(entry.path, destPath)
            renamed = true
        } catch (e: FileOperationException) {
            if (e.failure == FileFailure.AlreadyExists) {
                state.emit(entry.name, force = true)
                return TransferResult(completed, skipped, e.failure, entry.name)
            }
        }
        if (renamed) {
            completed++
            state.doneItems += topNode.totalItems
            state.doneBytes += topNode.totalBytes
            state.emit(entry.name)
        } else if (topNode.hasUncopyable) {
            // The copy fallback cannot recreate FileKind.Other entries and the source
            // delete would lose them, so the whole top level stays.
            skipped++
            state.doneItems += topNode.totalItems
            state.doneBytes += topNode.totalBytes
            state.emit(entry.name)
        } else {
            try {
                copyNode(fs, topNode, fs, destPath, null, state)
                fs.delete(entry.path)
            } catch (e: FileOperationException) {
                state.emit(entry.name, force = true)
                return TransferResult(completed, skipped, e.failure, entry.name)
            }
            completed++
        }
    }
    state.emit(currentName = null, force = true)
    return TransferResult(completed = completed, skipped = skipped, failure = null)
}

private suspend fun moveCrossTree(
    source: FileSystem,
    nodes: List<PlannedNode>,
    target: FileSystem,
    directory: String,
    conflict: suspend (FileEntry) -> ConflictChoice,
    state: TransferState,
): TransferResult {
    val copiedSources = mutableListOf<PlannedNode>()
    var skipped = 0
    for (topNode in nodes) {
        currentCoroutineContext().ensureActive()
        if (topNode.hasUncopyable) {
            // Copy cannot recreate FileKind.Other entries and the source delete would
            // lose them, so the whole top level stays.
            skipped++
            state.doneItems += topNode.totalItems
            state.doneBytes += topNode.totalBytes
            state.emit(topNode.entry.name)
            continue
        }
        val outcome = try {
            copyTopLevel(source, topNode, target, directory, conflict, state)
        } catch (e: FileOperationException) {
            // Do not delete any source entry unless every item copied cleanly.
            state.emit(topNode.entry.name, force = true)
            return TransferResult(0, skipped, e.failure, e.failedNameOr(topNode.entry.name))
        }
        when (outcome) {
            TopLevelOutcome.Copied -> copiedSources.add(topNode)
            TopLevelOutcome.Skipped -> skipped++
        }
    }
    var completed = 0
    for (topNode in copiedSources) {
        currentCoroutineContext().ensureActive()
        try {
            source.delete(topNode.entry.path)
        } catch (e: FileOperationException) {
            state.emit(topNode.entry.name, force = true)
            return TransferResult(completed, skipped, e.failure, topNode.entry.name)
        }
        completed++
    }
    state.emit(currentName = null, force = true)
    return TransferResult(completed = completed, skipped = skipped, failure = null)
}

private enum class TopLevelOutcome { Copied, Skipped }

private suspend fun copyTopLevel(
    source: FileSystem,
    topNode: PlannedNode,
    target: FileSystem,
    directory: String,
    conflict: suspend (FileEntry) -> ConflictChoice,
    state: TransferState,
): TopLevelOutcome {
    val entry = topNode.entry
    if (entry.kind == FileKind.Other) {
        state.doneItems += topNode.totalItems
        state.emit(entry.name)
        return TopLevelOutcome.Skipped
    }
    val destPath = childPath(directory, entry.name)
    val existingDest = target.stat(destPath)
    if (existingDest != null) {
        if (conflict(entry) == ConflictChoice.Skip) {
            state.doneItems += topNode.totalItems
            state.doneBytes += topNode.totalBytes
            state.emit(entry.name)
            return TopLevelOutcome.Skipped
        }
    }
    copyNode(source, topNode, target, destPath, existingDest, state)
    return TopLevelOutcome.Copied
}

private suspend fun copyNode(
    source: FileSystem,
    node: PlannedNode,
    target: FileSystem,
    destPath: String,
    existingDest: FileEntry?,
    state: TransferState,
) {
    currentCoroutineContext().ensureActive()
    val entry = node.entry
    when (entry.kind) {
        FileKind.Other -> {
            state.doneItems++
            state.emit(entry.name)
        }
        FileKind.Link -> {
            if (existingDest != null) {
                target.delete(destPath)
            }
            target.makeLink(destPath, entry.linkTarget ?: "")
            state.doneItems++
            state.emit(entry.name)
        }
        FileKind.File -> {
            if (existingDest != null && (existingDest.kind == FileKind.Directory || existingDest.kind == FileKind.Link)) {
                target.delete(destPath)
            }
            target.write(destPath, executable = entry.executable) { writeChunk ->
                source.read(entry.path) { bytes, len ->
                    writeChunk(bytes, len)
                    state.doneBytes += len
                    state.emit(entry.name)
                }
            }
            state.doneItems++
            state.emit(entry.name)
        }
        FileKind.Directory -> {
            if (existingDest == null) {
                target.makeDirectory(destPath)
            } else if (existingDest.kind != FileKind.Directory) {
                target.delete(destPath)
                target.makeDirectory(destPath)
            }
            state.doneItems++
            state.emit(entry.name)
            for (child in node.children) {
                val subDest = childPath(destPath, child.entry.name)
                val subExisting = target.stat(subDest)
                copyNode(source, child, target, subDest, subExisting, state)
            }
        }
    }
}

private class PlanResult(
    val nodes: List<PlannedNode>,
    val failure: FileFailure?,
    val failedName: String?,
)

private suspend fun planTrees(
    source: FileSystem,
    paths: List<String>,
    targetForSelfCheck: String?,
    throttle: ProgressThrottle,
): PlanResult {
    val planned = mutableListOf<PlannedNode>()
    for (path in paths) {
        currentCoroutineContext().ensureActive()
        val entry = try {
            source.stat(path)
        } catch (e: FileOperationException) {
            return PlanResult(emptyList(), e.failure, path.substringAfterLast('/').ifEmpty { path })
        } ?: return PlanResult(emptyList(), FileFailure.NotFound, path.substringAfterLast('/').ifEmpty { path })

        if (targetForSelfCheck != null && isIntoItself(entry.path, targetForSelfCheck)) {
            return PlanResult(emptyList(), FileFailure.IntoItself, entry.name)
        }
        val node = try {
            buildPlannedNode(source, entry, throttle)
        } catch (e: NamedTransferException) {
            return PlanResult(emptyList(), e.failure, e.entryName)
        } catch (e: FileOperationException) {
            return PlanResult(emptyList(), e.failure, e.failedNameOr(entry.name))
        }
        planned.add(node)
    }
    return PlanResult(planned, null, null)
}

private suspend fun buildPlannedNode(
    source: FileSystem,
    entry: FileEntry,
    throttle: ProgressThrottle,
): PlannedNode {
    currentCoroutineContext().ensureActive()
    if (entry.mountPoint) {
        throw NamedTransferException(FileFailure.MountPoint, entry.name)
    }
    throttle.emit(TransferProgress(entry.name, 0, null, 0L, null))
    if (entry.kind != FileKind.Directory) {
        val bytes = if (entry.kind == FileKind.File) entry.sizeBytes ?: 0L else 0L
        return PlannedNode(
            entry = entry,
            children = emptyList(),
            totalItems = 1,
            totalBytes = bytes,
            hasUncopyable = entry.kind == FileKind.Other,
        )
    }
    val childrenEntries = source.list(entry.path)
    val children = mutableListOf<PlannedNode>()
    var items = 1
    var bytes = 0L
    var hasUncopyable = false
    for (child in childrenEntries) {
        val childNode = buildPlannedNode(source, child, throttle)
        children.add(childNode)
        items += childNode.totalItems
        bytes += childNode.totalBytes
        hasUncopyable = hasUncopyable || childNode.hasUncopyable
    }
    return PlannedNode(
        entry = entry,
        children = children,
        totalItems = items,
        totalBytes = bytes,
        hasUncopyable = hasUncopyable,
    )
}

private fun isIntoItself(sourcePath: String, targetDirectory: String): Boolean {
    if (targetDirectory == sourcePath) return true
    val prefix = if (sourcePath == "/") "/" else "$sourcePath/"
    return targetDirectory.startsWith(prefix)
}

private class TransferState(
    val totalItems: Int,
    val totalBytes: Long,
    private val throttle: ProgressThrottle,
) {
    var doneItems: Int = 0
    var doneBytes: Long = 0L

    fun emit(currentName: String?, force: Boolean = false) {
        throttle.emit(
            TransferProgress(
                currentName = currentName,
                doneItems = doneItems,
                totalItems = totalItems,
                doneBytes = doneBytes,
                totalBytes = totalBytes,
            ),
            force = force,
        )
    }
}

private class NamedTransferException(
    val failure: FileFailure,
    val entryName: String,
) : Exception("Transfer failed on $entryName: $failure")

private fun FileOperationException.failedNameOr(fallback: String): String = fallback
