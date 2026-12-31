package dev.zerotermux.files.data

import dev.zerotermux.files.FileEntry
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.data.SshFileAttributes
import dev.zerotermux.ssh.data.SshFileKind
import dev.zerotermux.ssh.data.SshFileStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * [FileSystem] backed by an already-connected [SshFileStore] over SFTP.
 *
 * When a transport-level failure occurs, [onDisconnected] is invoked once and every subsequent
 * call fails immediately with [FileFailure.Connection] without attempting to reconnect.
 */
internal class SftpFileSystem(
    private val store: SshFileStore,
    private val onDisconnected: () -> Unit = {},
) : FileSystem {

    private val disconnected = AtomicBoolean(false)

    override val top: String = "/"

    override suspend fun start(): String = runSftp {
        store.realpath(".").ifEmpty { "/" }
    }

    override suspend fun list(directory: String): List<FileEntry> = runSftp {
        store.list(directory).map { item ->
            val entryPath = childPath(directory, item.name)
            entryFor(item.name, entryPath, item.attributes)
        }
    }

    override suspend fun stat(path: String): FileEntry? = runSftp {
        val attrs = store.lstat(path) ?: return@runSftp null
        val name = if (path == "/") "/" else path.substringAfterLast('/')
        entryFor(name, path, attrs)
    }

    override suspend fun makeDirectory(path: String): Unit = runSftp {
        try {
            store.mkdir(path)
        } catch (e: SshConnectException) {
            val mapped = mapException(e)
            if (mapped.failure == FileFailure.Failed && existsSafely(path)) {
                throw FileOperationException(FileFailure.AlreadyExists, "directory already exists: $path", e)
            }
            throw mapped
        }
    }

    override suspend fun rename(path: String, target: String): Unit = runSftp {
        if (path == target) {
            if (store.lstat(path) == null) {
                throw FileOperationException(FileFailure.NotFound, "not found: $path")
            }
            return@runSftp
        }
        if (store.lstat(target) != null) {
            throw FileOperationException(FileFailure.AlreadyExists, "target already exists: $target")
        }
        try {
            store.rename(path, target)
        } catch (e: SshConnectException) {
            val mapped = mapException(e)
            if (mapped.failure == FileFailure.Failed && existsSafely(target)) {
                throw FileOperationException(FileFailure.AlreadyExists, "target already exists: $target", e)
            }
            throw mapped
        }
    }

    /**
     * Removes [path] recursively over SFTP without following symbolic links.
     *
     * Unlike local storage, which delegates to `common/FileTree.kt`'s `deleteTree`, this tree lives
     * on a remote SSH host and must walk via `lstat`, `list`, `remove` (for files and links), and
     * `rmdir` (after directory children are removed).
     */
    override suspend fun delete(path: String, onRemoved: (String) -> Unit): Unit = runSftp {
        val attrs = store.lstat(path)
            ?: throw FileOperationException(FileFailure.NotFound, "not found: $path")
        val name = if (path == "/") "/" else path.substringAfterLast('/')
        deleteNode(path, attrs.kind, name, onRemoved)
    }

    override suspend fun removeFile(path: String, noFollowFrom: String?): Unit = runSftp {
        verifyNoFollowChain(path, noFollowFrom)
        val attrs = store.lstat(path)
            ?: throw FileOperationException(FileFailure.NotFound, "not found: $path")
        if (attrs.kind != SshFileKind.File && attrs.kind != SshFileKind.Link) {
            throw FileOperationException(FileFailure.Failed, "not a regular file or link: $path")
        }
        store.remove(path)
    }

    override suspend fun removeEmptyDirectory(path: String, noFollowFrom: String?): Unit = runSftp {
        if (path == "/") {
            throw FileOperationException(FileFailure.MountPoint, "cannot remove root")
        }
        verifyNoFollowChain(path, noFollowFrom)
        val attrs = store.lstat(path)
            ?: throw FileOperationException(FileFailure.NotFound, "not found: $path")
        if (attrs.kind != SshFileKind.Directory) {
            throw FileOperationException(FileFailure.Failed, "not a directory: $path")
        }
        store.rmdir(path)
    }

    private suspend fun verifyNoFollowChain(path: String, noFollowFrom: String?) {
        if (noFollowFrom == null) return
        if (!path.startsWith("/") || !noFollowFrom.startsWith("/")) {
            throw FileOperationException(FileFailure.Failed, "invalid path for no-follow check")
        }
        val cleanPath = path.trimEnd('/').ifEmpty { "/" }
        val cleanPrefix = noFollowFrom.trimEnd('/').ifEmpty { "/" }
        val boundary = if (cleanPrefix == "/") "/" else "$cleanPrefix/"
        if (cleanPath != cleanPrefix && !cleanPath.startsWith(boundary)) {
            throw FileOperationException(
                FileFailure.Failed,
                "path $path is outside no-follow boundary $noFollowFrom",
            )
        }
        if (cleanPath == cleanPrefix) return
        val relative = if (cleanPrefix == "/") cleanPath.removePrefix("/") else cleanPath.removePrefix(boundary)
        val segments = relative.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." }) {
            throw FileOperationException(FileFailure.Failed, "invalid segment in path: $path")
        }
        var current = cleanPrefix
        val prefixAttrs = store.lstat(current)
            ?: throw FileOperationException(FileFailure.NotFound, "not found: $current")
        if (prefixAttrs.kind != SshFileKind.Directory) {
            throw FileOperationException(FileFailure.Failed, "not a real directory: $current")
        }
        for (i in 0 until segments.lastIndex) {
            current = childPath(current, segments[i])
            val attrs = store.lstat(current)
                ?: throw FileOperationException(FileFailure.NotFound, "not found: $current")
            if (attrs.kind != SshFileKind.Directory) {
                throw FileOperationException(FileFailure.Failed, "not a real directory: $current")
            }
        }
    }

    override suspend fun makeLink(path: String, target: String): Unit = runSftp {
        try {
            store.symlink(path, target)
        } catch (e: SshConnectException) {
            val mapped = mapException(e)
            if (mapped.failure == FileFailure.Failed && existsSafely(path)) {
                throw FileOperationException(FileFailure.AlreadyExists, "link already exists: $path", e)
            }
            throw mapped
        }
    }

    override suspend fun read(path: String, sink: suspend (ByteArray, Int) -> Unit): Long = runSftp {
        store.read(path, sink)
    }

    override suspend fun write(
        path: String,
        executable: Boolean,
        source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
    ): Unit = runSftp {
        val dir = parentPath(path)
        val baseName = path.substringAfterLast('/')
        val tempPath = childPath(dir, ".$baseName.ztmp-${UUID.randomUUID()}")
        try {
            store.write(tempPath, source)
            store.setExecutable(tempPath, executable)
            if (store.renameReplacesExisting) {
                store.rename(tempPath, path)
            } else {
                // Non-atomic fallback: plain SFTPv3 RENAME cannot overwrite an existing target,
                // so the existing file is removed before moving the temporary file into place.
                store.remove(path)
                store.rename(tempPath, path)
            }
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                try {
                    store.remove(tempPath)
                } catch (_: SshConnectException) {
                    // Best-effort cleanup; keep the original failure or cancellation.
                }
            }
            throw e
        }
    }

    private suspend fun deleteNode(
        nodePath: String,
        kind: SshFileKind,
        name: String,
        onRemoved: (String) -> Unit,
    ) {
        if (kind == SshFileKind.Directory) {
            for (child in store.list(nodePath)) {
                deleteNode(childPath(nodePath, child.name), child.attributes.kind, child.name, onRemoved)
            }
            store.rmdir(nodePath)
        } else {
            store.remove(nodePath)
        }
        onRemoved(name)
    }

    private suspend fun entryFor(name: String, path: String, attrs: SshFileAttributes): FileEntry {
        val kind = attrs.kind.toFileKind()
        var linkTarget: String? = null
        var linkToDirectory = false
        if (kind == FileKind.Link) {
            linkTarget = try {
                store.readlink(path)
            } catch (e: SshConnectException) {
                if (e.kind == SshConnectException.Kind.Connect) throw e
                null
            }
            linkToDirectory = try {
                store.statAttributes(path)?.kind == SshFileKind.Directory
            } catch (e: SshConnectException) {
                if (e.kind == SshConnectException.Kind.Connect) throw e
                false
            }
        }
        val executable = kind == FileKind.File && ((attrs.permissions ?: 0) and OWNER_EXECUTE_BIT) != 0
        return FileEntry(
            name = name,
            path = path,
            kind = kind,
            sizeBytes = attrs.sizeBytes,
            modifiedAt = attrs.modifiedAtMillis,
            linkTarget = linkTarget,
            linkToDirectory = linkToDirectory,
            mountPoint = false,
            executable = executable,
        )
    }

    private suspend fun existsSafely(path: String): Boolean =
        try {
            store.lstat(path) != null
        } catch (e: SshConnectException) {
            if (e.kind == SshConnectException.Kind.Connect) throw mapException(e)
            false
        }

    private suspend inline fun <T> runSftp(block: () -> T): T {
        if (disconnected.get()) {
            throw FileOperationException(FileFailure.Connection, "SFTP connection is closed")
        }
        return try {
            block()
        } catch (e: CancellationException) {
            // Re-throw only when the caller's coroutine was cancelled; cbssh's internal writer
            // coroutine cancellation on disconnect surfaces as a Connection failure.
            currentCoroutineContext().ensureActive()
            notifyDisconnected()
            throw FileOperationException(FileFailure.Connection, e.message ?: "SFTP connection is closed", e)
        } catch (e: FileOperationException) {
            if (e.failure == FileFailure.Connection) notifyDisconnected()
            throw e
        } catch (e: SshConnectException) {
            throw mapException(e)
        }
    }

    private fun mapException(e: SshConnectException): FileOperationException {
        val failure = when (e.kind) {
            SshConnectException.Kind.Connect,
            SshConnectException.Kind.HostKeyRefused,
            SshConnectException.Kind.AuthFailed -> FileFailure.Connection
            SshConnectException.Kind.PermissionDenied -> FileFailure.PermissionDenied
            SshConnectException.Kind.Session -> mapSessionMessage(e.message)
        }
        if (failure == FileFailure.Connection) notifyDisconnected()
        return FileOperationException(failure, e.message, e)
    }

    private fun mapSessionMessage(message: String): FileFailure {
        val upper = message.uppercase()
        return when {
            upper.startsWith("NO_SUCH_FILE:") -> FileFailure.NotFound
            upper.startsWith("PERMISSION_DENIED:") -> FileFailure.PermissionDenied
            upper.startsWith("NO_CONNECTION:") || upper.startsWith("CONNECTION_LOST:") ->
                FileFailure.Connection
            "FILE_ALREADY_EXISTS" in upper || "ALREADY EXISTS" in upper ->
                FileFailure.AlreadyExists
            "NO_SPACE_ON_FILESYSTEM" in upper ||
                "QUOTA_EXCEEDED" in upper ||
                "NO SPACE" in upper ||
                "QUOTA EXCEEDED" in upper ->
                FileFailure.NoSpace
            else -> FileFailure.Failed
        }
    }

    private fun notifyDisconnected() {
        if (disconnected.compareAndSet(false, true)) {
            onDisconnected()
        }
    }

    private fun SshFileKind.toFileKind(): FileKind = when (this) {
        SshFileKind.Directory -> FileKind.Directory
        SshFileKind.File -> FileKind.File
        SshFileKind.Link -> FileKind.Link
        SshFileKind.Other -> FileKind.Other
    }

    private companion object {
        // Align with LocalFileSystem: POSIX owner-execute bit (0100 octal).
        const val OWNER_EXECUTE_BIT = 0x40
    }
}
