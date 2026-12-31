package dev.zerotermux.files.data

import dev.zerotermux.files.ConflictChoice
import dev.zerotermux.files.FileEntry
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.files.TransferProgress
import dev.zerotermux.files.TransferResult
import java.security.MessageDigest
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

/**
 * Receipt for one planned entry whose copy to the destination finished cleanly. Move source
 * cleanup walks only these receipts (never re-scanning the source tree to decide what to delete)
 * and verifies each entry against its recorded snapshot and digest before single-entry removal.
 */
private class CopiedEntry(
    val node: PlannedNode,
    val copiedBytes: Long?,
    val copiedSha256: ByteArray?,
    val children: List<CopiedEntry> = emptyList(),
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
                verifyPlannedSubtree(fs, topNode)
                val receipt = copyNode(fs, topNode, fs, destPath, existingDest, state, recordReceipt = true)
                    ?: throw NamedTransferException(FileFailure.Failed, entry.name)
                cleanCopiedSource(fs, receipt)
            } catch (e: NamedTransferException) {
                state.emit(e.entryName, force = true)
                return TransferResult(completed, skipped, e.failure, e.entryName)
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
                verifyPlannedSubtree(fs, topNode)
                val receipt = copyNode(fs, topNode, fs, destPath, null, state, recordReceipt = true)
                    ?: throw NamedTransferException(FileFailure.Failed, entry.name)
                cleanCopiedSource(fs, receipt)
            } catch (e: NamedTransferException) {
                state.emit(e.entryName, force = true)
                return TransferResult(completed, skipped, e.failure, e.entryName)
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
    val copiedSources = mutableListOf<CopiedEntry>()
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
        val receipt = try {
            copyTopLevelForMove(source, topNode, target, directory, conflict, state)
        } catch (e: NamedTransferException) {
            // Do not delete any source entry unless every item copied cleanly.
            state.emit(e.entryName, force = true)
            return TransferResult(0, skipped, e.failure, e.entryName)
        } catch (e: FileOperationException) {
            state.emit(topNode.entry.name, force = true)
            return TransferResult(0, skipped, e.failure, e.failedNameOr(topNode.entry.name))
        }
        if (receipt == null) {
            skipped++
        } else {
            copiedSources.add(receipt)
        }
    }
    var completed = 0
    for (receipt in copiedSources) {
        currentCoroutineContext().ensureActive()
        try {
            cleanCopiedSource(source, receipt)
        } catch (e: NamedTransferException) {
            state.emit(e.entryName, force = true)
            return TransferResult(completed, skipped, e.failure, e.entryName)
        } catch (e: FileOperationException) {
            state.emit(receipt.node.entry.name, force = true)
            return TransferResult(completed, skipped, e.failure, e.failedNameOr(receipt.node.entry.name))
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
    copyNode(source, topNode, target, destPath, existingDest, state, recordReceipt = false)
    return TopLevelOutcome.Copied
}

private suspend fun copyTopLevelForMove(
    source: FileSystem,
    topNode: PlannedNode,
    target: FileSystem,
    directory: String,
    conflict: suspend (FileEntry) -> ConflictChoice,
    state: TransferState,
): CopiedEntry? {
    val entry = topNode.entry
    if (entry.kind == FileKind.Other) {
        state.doneItems += topNode.totalItems
        state.emit(entry.name)
        return null
    }
    val destPath = childPath(directory, entry.name)
    val existingDest = target.stat(destPath)
    if (existingDest != null && conflict(entry) == ConflictChoice.Skip) {
        state.doneItems += topNode.totalItems
        state.doneBytes += topNode.totalBytes
        state.emit(entry.name)
        return null
    }
    // Check the source tree after waiting on conflict so concurrent changes abort before we
    // touch or replace an existing destination entry.
    verifyPlannedSubtree(source, topNode)
    return copyNode(source, topNode, target, destPath, existingDest, state, recordReceipt = true)
        ?: throw NamedTransferException(FileFailure.Failed, entry.name)
}

private suspend fun copyNode(
    source: FileSystem,
    node: PlannedNode,
    target: FileSystem,
    destPath: String,
    existingDest: FileEntry?,
    state: TransferState,
    recordReceipt: Boolean,
): CopiedEntry? {
    currentCoroutineContext().ensureActive()
    val entry = node.entry
    return when (entry.kind) {
        FileKind.Other -> {
            if (recordReceipt) {
                throw NamedTransferException(FileFailure.Failed, entry.name)
            }
            state.doneItems++
            state.emit(entry.name)
            null
        }
        FileKind.Link -> {
            if (existingDest != null) {
                target.delete(destPath)
            }
            target.makeLink(destPath, entry.linkTarget ?: "")
            state.doneItems++
            state.emit(entry.name)
            if (recordReceipt) {
                CopiedEntry(node = node, copiedBytes = null, copiedSha256 = null)
            } else {
                null
            }
        }
        FileKind.File -> {
            if (existingDest != null && (existingDest.kind == FileKind.Directory || existingDest.kind == FileKind.Link)) {
                target.delete(destPath)
            }
            val digest = if (recordReceipt) MessageDigest.getInstance("SHA-256") else null
            var bytesCopied = 0L
            target.write(destPath, executable = entry.executable) { writeChunk ->
                bytesCopied = 0L
                digest?.reset()
                val readTotal = source.read(entry.path) { bytes, len ->
                    if (len > 0) {
                        digest?.update(bytes, 0, len)
                        bytesCopied += len
                    }
                    writeChunk(bytes, len)
                    state.doneBytes += len
                    state.emit(entry.name)
                }
                if (recordReceipt && readTotal != bytesCopied) {
                    throw NamedTransferException(FileFailure.Failed, entry.name)
                }
                if (recordReceipt && entry.sizeBytes != null && readTotal != entry.sizeBytes) {
                    throw NamedTransferException(FileFailure.Failed, entry.name)
                }
            }
            state.doneItems++
            state.emit(entry.name)
            if (recordReceipt) {
                CopiedEntry(
                    node = node,
                    copiedBytes = bytesCopied,
                    copiedSha256 = digest!!.digest(),
                )
            } else {
                null
            }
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
            val copiedChildren = if (recordReceipt) ArrayList<CopiedEntry>(node.children.size) else null
            for (child in node.children) {
                val subDest = childPath(destPath, child.entry.name)
                val subExisting = target.stat(subDest)
                val childReceipt = copyNode(source, child, target, subDest, subExisting, state, recordReceipt)
                if (copiedChildren != null) {
                    copiedChildren.add(
                        childReceipt ?: throw NamedTransferException(FileFailure.Failed, child.entry.name),
                    )
                }
            }
            if (copiedChildren != null) {
                CopiedEntry(
                    node = node,
                    copiedBytes = null,
                    copiedSha256 = null,
                    children = copiedChildren,
                )
            } else {
                null
            }
        }
    }
}

private suspend fun verifyPlannedSubtree(source: FileSystem, node: PlannedNode) {
    val entry = node.entry
    val expectedNames = if (entry.kind == FileKind.Directory) {
        node.children.mapTo(HashSet(node.children.size)) { it.entry.name }
    } else {
        null
    }
    verifyTreeMatchesSnapshot(source, entry, expectedNames) {
        for (child in node.children) {
            verifyPlannedSubtree(source, child)
        }
    }
}

private suspend fun verifyCopiedStructure(source: FileSystem, receipt: CopiedEntry) {
    val entry = receipt.node.entry
    val expectedNames = if (entry.kind == FileKind.Directory) {
        receipt.children.mapTo(HashSet(receipt.children.size)) { it.node.entry.name }
    } else {
        null
    }
    verifyTreeMatchesSnapshot(source, entry, expectedNames) {
        for (child in receipt.children) {
            verifyCopiedStructure(source, child)
        }
    }
}

private suspend fun verifyTreeMatchesSnapshot(
    source: FileSystem,
    entry: FileEntry,
    expectedChildNames: Set<String>?,
    verifyChildren: suspend () -> Unit,
) {
    currentCoroutineContext().ensureActive()
    val current = source.stat(entry.path)
        ?: throw NamedTransferException(FileFailure.NotFound, entry.name)
    verifyEntrySnapshot(current, entry)
    if (entry.kind == FileKind.Directory) {
        val liveChildren = source.list(entry.path)
        val liveNames = liveChildren.mapTo(HashSet(liveChildren.size)) { it.name }
        val expected = expectedChildNames ?: emptySet()
        if (liveChildren.size != liveNames.size || liveNames != expected) {
            throw NamedTransferException(FileFailure.Failed, entry.name)
        }
        verifyChildren()
    }
}

private fun verifyEntrySnapshot(current: FileEntry, expected: FileEntry) {
    if (current.mountPoint) {
        throw NamedTransferException(FileFailure.MountPoint, expected.name)
    }
    if (current.kind != expected.kind) {
        throw NamedTransferException(FileFailure.Failed, expected.name)
    }
    when (expected.kind) {
        FileKind.Other -> throw NamedTransferException(FileFailure.Failed, expected.name)
        FileKind.Link -> {
            if (current.linkTarget != expected.linkTarget) {
                throw NamedTransferException(FileFailure.Failed, expected.name)
            }
        }
        FileKind.File -> {
            if (current.sizeBytes != expected.sizeBytes ||
                current.modifiedAt != expected.modifiedAt ||
                current.executable != expected.executable
            ) {
                throw NamedTransferException(FileFailure.Failed, expected.name)
            }
        }
        FileKind.Directory -> Unit
    }
}

/**
 * Deletes only the entries recorded in [receipt], never via recursive [FileSystem.delete].
 * First verifies the whole directory structure matches the receipts so newly added entries stop
 * cleanup before anything is removed; then deletes bottom-up, re-checking each file's digest
 * immediately before [FileSystem.removeFile] and removing directories only via
 * [FileSystem.removeEmptyDirectory].
 */
private suspend fun cleanCopiedSource(source: FileSystem, receipt: CopiedEntry) {
    verifyCopiedStructure(source, receipt)
    removeCopiedSubtree(source, receipt, noFollowFrom = receipt.node.entry.path)
}

private suspend fun removeCopiedSubtree(
    source: FileSystem,
    receipt: CopiedEntry,
    noFollowFrom: String,
) {
    currentCoroutineContext().ensureActive()
    val entry = receipt.node.entry
    when (entry.kind) {
        FileKind.Other -> throw NamedTransferException(FileFailure.Failed, entry.name)
        FileKind.Link -> {
            val current = source.stat(entry.path)
                ?: throw NamedTransferException(FileFailure.NotFound, entry.name)
            verifyEntrySnapshot(current, entry)
            source.removeFile(entry.path, noFollowFrom = noFollowFrom)
        }
        FileKind.File -> {
            verifyFileMatchesCopied(source, receipt)
            source.removeFile(entry.path, noFollowFrom = noFollowFrom)
        }
        FileKind.Directory -> {
            for (child in receipt.children) {
                removeCopiedSubtree(source, child, noFollowFrom = noFollowFrom)
            }
            currentCoroutineContext().ensureActive()
            val current = source.stat(entry.path)
                ?: throw NamedTransferException(FileFailure.NotFound, entry.name)
            verifyEntrySnapshot(current, entry)
            source.removeEmptyDirectory(entry.path, noFollowFrom = noFollowFrom)
        }
    }
}

private suspend fun verifyFileMatchesCopied(source: FileSystem, receipt: CopiedEntry) {
    currentCoroutineContext().ensureActive()
    val entry = receipt.node.entry
    val expectedBytes = receipt.copiedBytes
        ?: throw NamedTransferException(FileFailure.Failed, entry.name)
    val expectedDigest = receipt.copiedSha256
        ?: throw NamedTransferException(FileFailure.Failed, entry.name)
    val current = source.stat(entry.path)
        ?: throw NamedTransferException(FileFailure.NotFound, entry.name)
    verifyEntrySnapshot(current, entry)
    if (current.sizeBytes != null && current.sizeBytes != expectedBytes) {
        throw NamedTransferException(FileFailure.Failed, entry.name)
    }
    val digest = MessageDigest.getInstance("SHA-256")
    var actualBytes = 0L
    val readTotal = source.read(entry.path) { bytes, len ->
        currentCoroutineContext().ensureActive()
        if (len > 0) {
            actualBytes += len
            if (actualBytes > expectedBytes) {
                throw NamedTransferException(FileFailure.Failed, entry.name)
            }
            digest.update(bytes, 0, len)
        }
    }
    if (readTotal != expectedBytes || actualBytes != expectedBytes) {
        throw NamedTransferException(FileFailure.Failed, entry.name)
    }
    if (!digest.digest().contentEquals(expectedDigest)) {
        throw NamedTransferException(FileFailure.Failed, entry.name)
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
