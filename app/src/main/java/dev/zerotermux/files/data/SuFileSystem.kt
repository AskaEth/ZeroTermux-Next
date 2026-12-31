package dev.zerotermux.files.data

import android.content.Context
import dev.zerotermux.files.FileEntry
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.ZtRootError
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.ZtRoot
import dev.zerotermux.runtime.data.findSuPath
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.runtime.feedStdinScript
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Result of running a non-streaming su shell script.
 */
internal data class SuCommandResult(
    val spawned: Boolean,
    val timedOut: Boolean,
    val exitCode: Int?,
    val stdout: ByteArray,
    val stderr: String,
    val spawnError: String? = null,
)

/**
 * Executes [LaunchSpec] su scripts; extracted so unit tests can verify scripts and output parsing
 * without spawning a real su binary.
 */
internal interface SuCommandRunner {
    suspend fun run(spec: LaunchSpec, timeoutMs: Long): SuCommandResult

    suspend fun streamRead(
        spec: LaunchSpec,
        idleTimeoutMs: Long,
        sink: suspend (ByteArray, Int) -> Unit,
    ): SuReadResult

    suspend fun streamWrite(
        spec: LaunchSpec,
        timeoutMs: Long,
        source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
    ): SuCommandResult
}

internal data class SuReadResult(
    val spawned: Boolean,
    val timedOut: Boolean,
    val exitCode: Int?,
    val bytesRead: Long,
    val stderr: String,
    val spawnError: String? = null,
    val complete: Boolean = false,
)

/**
 * [FileSystem] backed by `su --mount-master`.
 *
 * Two modes exist:
 * - [phone]: browses the device's whole filesystem from `"/"`, opening at `"/sdcard"`.
 * - [chroot]: browses a ruri chroot environment's rootfs where `"/"` maps to the rootfs
 *   directory on the host and symbolic links are resolved under container semantics.
 */
internal class SuFileSystem private constructor(
    private val mode: Mode,
    private val pathsProvider: () -> RuntimePaths,
    private val runner: SuCommandRunner,
    private val busy: () -> Boolean,
) : FileSystem {

    private sealed interface Mode {
        data object Phone : Mode
        data class Chroot(val rootfs: String) : Mode
    }

    override val top: String = "/"

    override suspend fun start(): String = when (mode) {
        Mode.Phone -> "/sdcard"
        is Mode.Chroot -> {
            val rootEntry = stat("/root")
            val isDir = rootEntry != null &&
                (rootEntry.kind == FileKind.Directory || (rootEntry.kind == FileKind.Link && rootEntry.linkToDirectory))
            if (isDir) "/root" else "/"
        }
    }

    override suspend fun list(directory: String): List<FileEntry> {
        val normalized = normalizeOrThrow(directory)
        val result = runner.run(rootSpec("ls", normalized), DEFAULT_TIMEOUT_MS)
        ensureSuSuccess(result)
        return parseListOutput(normalized, result.stdout)
    }

    override suspend fun stat(path: String): FileEntry? {
        val normalized = normalizeOrThrow(path)
        val result = runner.run(rootSpec("stat", normalized), DEFAULT_TIMEOUT_MS)
        ensureSuSuccess(result)
        return parseStatOutput(normalized, result.stdout)
    }

    override suspend fun makeDirectory(path: String) {
        checkNotBusy()
        val normalized = normalizeOrThrow(path)
        if (normalized == "/") {
            throw FileOperationException(FileFailure.AlreadyExists, "root already exists")
        }
        ensureSuSuccess(runner.run(rootSpec("mkdir", normalized), DEFAULT_TIMEOUT_MS))
    }

    override suspend fun rename(path: String, target: String) {
        checkNotBusy()
        val src = normalizeOrThrow(path)
        val dst = normalizeOrThrow(target)
        if (src == "/") {
            throw FileOperationException(FileFailure.MountPoint, "cannot rename root")
        }
        if (dst == "/") {
            throw FileOperationException(FileFailure.AlreadyExists, "target is root")
        }
        // The program checks for mounts at or under the source in its own mount namespace
        // before it moves anything, so the verdict and the move are one process.
        ensureSuSuccess(runner.run(rootSpec("rename", "--guard-source", src, dst), DEFAULT_TIMEOUT_MS))
    }

    override suspend fun delete(path: String, onRemoved: (String) -> Unit) {
        checkNotBusy()
        val normalized = normalizeOrThrow(path)
        if (normalized == "/") {
            throw FileOperationException(FileFailure.MountPoint, "cannot delete root")
        }
        val paths = requireSuPaths()
        // The device path is resolved by its own call because rm-tree takes real paths;
        // --exist makes a missing target an error instead of a silent success.
        val resolved = runner.run(rootSpec("resolve", "--exist", normalized), DEFAULT_TIMEOUT_MS)
        ensureSuSuccess(resolved)
        val hostTarget = splitNulTokens(resolved.stdout).singleOrNull()
            ?.toString(StandardCharsets.UTF_8)?.takeIf { it.startsWith('/') } ?: invalidReply()
        if (hostTarget == "/" || normalizeDisplayPath(hostTarget) != hostTarget) invalidReply()
        if (mode is Mode.Chroot && !hostTarget.startsWith(mode.rootfs + "/")) invalidReply()
        val deleteSpec = ZtRoot.spec(
            paths,
            ZtRoot.Command("rm-tree", listOf(hostTarget), guards = listOf(hostTarget)),
        ) ?: throw FileOperationException(FileFailure.PermissionDenied, "su not found")
        ensureSuSuccess(runner.run(deleteSpec, DELETE_TIMEOUT_MS))
        onRemoved(normalized.substringAfterLast('/'))
    }

    override suspend fun removeFile(path: String, noFollowFrom: String?) {
        removeSingle(path, rmdir = false, noFollowFrom = noFollowFrom)
    }

    override suspend fun removeEmptyDirectory(path: String, noFollowFrom: String?) {
        removeSingle(path, rmdir = true, noFollowFrom = noFollowFrom)
    }

    private suspend fun removeSingle(path: String, rmdir: Boolean, noFollowFrom: String?) {
        checkNotBusy()
        val normalized = normalizeOrThrow(path)
        if (normalized == "/") {
            throw FileOperationException(FileFailure.MountPoint, "cannot remove root")
        }
        val args = mutableListOf(if (rmdir) "--rmdir" else "--file")
        if (noFollowFrom != null) {
            val normPrefix = normalizeOrThrow(noFollowFrom)
            val boundary = if (normPrefix == "/") "/" else "$normPrefix/"
            if (normalized != normPrefix && !normalized.startsWith(boundary)) {
                throw FileOperationException(
                    FileFailure.Failed,
                    "path $normalized is outside no-follow boundary $normPrefix",
                )
            }
            args += listOf("--no-follow-from", normPrefix)
        }
        args += normalized
        ensureSuSuccess(runner.run(rootSpec("remove", *args.toTypedArray()), DEFAULT_TIMEOUT_MS))
    }

    override suspend fun makeLink(path: String, target: String) {
        checkNotBusy()
        val normalized = normalizeOrThrow(path)
        if (normalized == "/") {
            throw FileOperationException(FileFailure.AlreadyExists, "cannot replace root with link")
        }
        ensureSuSuccess(runner.run(rootSpec("symlink", target, normalized), DEFAULT_TIMEOUT_MS))
    }

    override suspend fun read(path: String, sink: suspend (ByteArray, Int) -> Unit): Long {
        val normalized = normalizeOrThrow(path)
        val result = runner.streamRead(rootSpec("read", "--framed", normalized), STREAM_IDLE_TIMEOUT_MS, sink)
        if (!result.spawned || result.timedOut) {
            throw FileOperationException(FileFailure.PermissionDenied, result.spawnError ?: "su failed or timed out")
        }
        if (result.exitCode != 0) {
            throw mapFailure(result.exitCode, result.stderr)
        }
        if (!result.complete) {
            invalidReply()
        }
        return result.bytesRead
    }

    override suspend fun write(
        path: String,
        executable: Boolean,
        source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
    ) {
        checkNotBusy()
        val normalized = normalizeOrThrow(path)
        if (normalized == "/") {
            throw FileOperationException(FileFailure.Failed, "cannot write root")
        }
        val options = if (executable) arrayOf("--exec") else emptyArray()
        var sourceInvoked = false
        var bytesSent = 0L
        try {
            // The program removes its temporary file itself when the framed input ends
            // early, so a cancelled upload needs no cleanup call from here.
            val result = runner.streamWrite(
                rootSpec("write", *options, normalized),
                STREAM_IDLE_TIMEOUT_MS,
            ) { emit ->
                sourceInvoked = true
                source { buf, len ->
                    if (len > 0) {
                        emit(buf, len)
                        bytesSent += len
                    }
                }
            }
            ensureSuSuccess(result)
            if (!sourceInvoked || !result.stdout.contentEquals(writeAckBytes(bytesSent))) {
                invalidReply()
            }
        } catch (e: IOException) {
            throw FileOperationException(FileFailure.Failed, e.message ?: "write failed", e)
        }
    }

    private fun checkNotBusy() {
        if (busy()) {
            throw FileOperationException(FileFailure.Busy, "environment is busy")
        }
    }

    private fun requireSuPaths(): RuntimePaths {
        val paths = pathsProvider()
        if (paths.suPath.isNullOrEmpty()) {
            throw FileOperationException(FileFailure.PermissionDenied, "su not found")
        }
        return paths
    }

    /** su running `libztroot.so <command> [--root rootfs] <arguments>`, in the mount-master namespace. */
    private fun rootSpec(command: String, vararg arguments: String): LaunchSpec {
        val paths = requireSuPaths()
        val rootArguments = when (mode) {
            Mode.Phone -> emptyList()
            is Mode.Chroot -> listOf("--root", mode.rootfs)
        }
        return ZtRoot.spec(paths, ZtRoot.Command(command, rootArguments + arguments))
            ?: throw FileOperationException(FileFailure.PermissionDenied, "su not found")
    }

    private fun ensureSuSuccess(result: SuCommandResult) {
        if (!result.spawned || result.timedOut) {
            throw FileOperationException(FileFailure.PermissionDenied, result.spawnError ?: "su failed or timed out")
        }
        if (result.exitCode != 0) {
            throw mapFailure(result.exitCode, result.stderr)
        }
    }

    private fun parseListOutput(directory: String, stdout: ByteArray): List<FileEntry> {
        val tokens = splitNulTokens(stdout)
        val mountsText = tokens[0].toString(StandardCharsets.UTF_8)
        val mountMatcher = buildMountMatcher(mountsText)
        val entries = ArrayList<FileEntry>()
        var idx = 1
        while (idx < tokens.size) {
            if (idx + 1 >= tokens.size) invalidReply()
            val meta = tokens[idx++].toString(StandardCharsets.UTF_8)
            val name = tokens[idx++].toString(StandardCharsets.UTF_8)
            if (name.isEmpty() || name == "." || name == ".." || '/' in name) invalidReply()
            val parsedMeta = parseStatMeta(meta) ?: invalidReply()
            var linkTarget: String? = null
            var linkToDirectory = false
            if (parsedMeta.kind == FileKind.Link) {
                if (idx + 1 >= tokens.size) invalidReply()
                linkTarget = tokens[idx++].toString(StandardCharsets.UTF_8)
                linkToDirectory = parseDirectoryFlag(tokens[idx++])
            }
            val entryPath = childPath(directory, name)
            entries += FileEntry(
                name = name,
                path = entryPath,
                kind = parsedMeta.kind,
                sizeBytes = if (parsedMeta.kind == FileKind.File) parsedMeta.sizeBytes else null,
                modifiedAt = parsedMeta.modifiedAtMs,
                linkTarget = linkTarget,
                linkToDirectory = linkToDirectory,
                mountPoint = mountMatcher(entryPath),
                executable = parsedMeta.executable,
            )
        }
        return entries
    }

    private fun parseStatOutput(path: String, stdout: ByteArray): FileEntry? {
        val tokens = splitNulTokens(stdout)
        if (tokens.size == 1) return null
        val mountsText = tokens[0].toString(StandardCharsets.UTF_8)
        val mountMatcher = buildMountMatcher(mountsText)
        val meta = tokens[1].toString(StandardCharsets.UTF_8)
        val parsedMeta = parseStatMeta(meta) ?: invalidReply()
        var linkTarget: String? = null
        var linkToDirectory = false
        if (parsedMeta.kind == FileKind.Link) {
            if (tokens.size != 4) invalidReply()
            linkTarget = tokens[2].toString(StandardCharsets.UTF_8)
            linkToDirectory = parseDirectoryFlag(tokens[3])
        } else if (tokens.size != 2) {
            invalidReply()
        }
        val name = if (path == "/") "/" else path.substringAfterLast('/')
        return FileEntry(
            name = name,
            path = path,
            kind = parsedMeta.kind,
            sizeBytes = if (parsedMeta.kind == FileKind.File) parsedMeta.sizeBytes else null,
            modifiedAt = parsedMeta.modifiedAtMs,
            linkTarget = linkTarget,
            linkToDirectory = linkToDirectory,
            mountPoint = mountMatcher(path),
            executable = parsedMeta.executable,
        )
    }

    private fun buildMountMatcher(mountsText: String): (String) -> Boolean {
        val mounts = when (mode) {
            Mode.Phone -> ChrootLaunch.parseMountPoints(mountsText).toSet()
            is Mode.Chroot -> ChrootLaunch.mountRelativePaths(mode.rootfs, mountsText)
        }
        return { displayPath -> displayPath in mounts }
    }

    companion object {
        private const val DEFAULT_TIMEOUT_MS = 15_000L
        private const val DELETE_TIMEOUT_MS = 60_000L
        private const val STREAM_IDLE_TIMEOUT_MS = 30_000L
        // Align with LocalFileSystem: POSIX owner-execute bit (0100 octal).
        private const val OWNER_EXECUTE_BIT = 0x40

        fun phone(
            context: Context,
            runner: SuCommandRunner = ProcessSuCommandRunner,
        ): SuFileSystem {
            val app = context.applicationContext
            return phone(
                pathsProvider = { runtimePaths(app).copy(suPath = findSuPath()) },
                runner = runner,
            )
        }

        fun phone(
            pathsProvider: () -> RuntimePaths,
            runner: SuCommandRunner = ProcessSuCommandRunner,
        ): SuFileSystem = SuFileSystem(
            mode = Mode.Phone,
            pathsProvider = pathsProvider,
            runner = runner,
            busy = { false },
        )

        fun chroot(
            context: Context,
            rootfs: String,
            busy: () -> Boolean,
            runner: SuCommandRunner = ProcessSuCommandRunner,
        ): SuFileSystem {
            val app = context.applicationContext
            return chroot(
                rootfs = rootfs,
                busy = busy,
                pathsProvider = { runtimePaths(app).copy(suPath = findSuPath()) },
                runner = runner,
            )
        }

        fun chroot(
            rootfs: String,
            busy: () -> Boolean,
            pathsProvider: () -> RuntimePaths,
            runner: SuCommandRunner = ProcessSuCommandRunner,
        ): SuFileSystem {
            val normalizedRootfs = normalizeDisplayPath(rootfs)
            require(normalizedRootfs != "/") { "chroot rootfs must not be /" }
            val canonicalRootfs = try {
                File(normalizedRootfs).canonicalPath
            } catch (_: IOException) {
                normalizedRootfs
            }
            return SuFileSystem(
                mode = Mode.Chroot(canonicalRootfs),
                pathsProvider = pathsProvider,
                runner = runner,
                busy = busy,
            )
        }

        internal fun normalizeDisplayPath(path: String): String {
            if (!path.startsWith("/") || '\u0000' in path) {
                throw FileOperationException(FileFailure.NotFound, "invalid path")
            }
            val stack = ArrayList<String>()
            for (segment in path.split('/')) {
                when (segment) {
                    "", "." -> Unit
                    ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                    else -> stack += segment
                }
            }
            return if (stack.isEmpty()) "/" else "/" + stack.joinToString("/")
        }

        internal fun writeAckBytes(bytesSent: Long): ByteArray =
            "DONE $bytesSent\n".toByteArray(StandardCharsets.US_ASCII)

        private fun normalizeOrThrow(path: String): String = normalizeDisplayPath(path)

        private fun invalidReply(): Nothing =
            throw FileOperationException(FileFailure.Failed, "Invalid ztroot response")

        private fun parseDirectoryFlag(token: ByteArray): Boolean = when (token.singleOrNull()?.toInt()) {
            '0'.code -> false
            '1'.code -> true
            else -> invalidReply()
        }

        private fun splitNulTokens(bytes: ByteArray): List<ByteArray> {
            // su can return success after the helper dies. Even an empty directory or
            // a missing path has a NUL-terminated mount table, and resolve emits a path.
            if (bytes.lastOrNull() != 0.toByte()) invalidReply()
            val out = ArrayList<ByteArray>()
            var start = 0
            for (i in bytes.indices) {
                if (bytes[i] == 0.toByte()) {
                    out += bytes.copyOfRange(start, i)
                    start = i + 1
                }
            }
            return out
        }

        internal data class StatMeta(
            val kind: FileKind,
            val sizeBytes: Long?,
            val modifiedAtMs: Long?,
            val executable: Boolean,
        )

        internal fun parseStatMeta(meta: String): StatMeta? {
            val parts = meta.split('|')
            if (parts.size != 3) return null
            val modeHex = parts[0].trim().toIntOrNull(16) ?: return null
            val size = parts[1].trim().toLongOrNull() ?: return null
            val mtimeSec = parts[2].trim().toLongOrNull() ?: return null
            val kind = when (modeHex and 0xf000) {
                0x4000 -> FileKind.Directory
                0x8000 -> FileKind.File
                0xa000 -> FileKind.Link
                else -> FileKind.Other
            }
            return StatMeta(
                kind = kind,
                sizeBytes = size,
                modifiedAtMs = mtimeSec.takeIf { it > 0 }?.times(1000L),
                executable = kind == FileKind.File && (modeHex and OWNER_EXECUTE_BIT) != 0,
            )
        }

        /**
         * The failure for a non-zero exit of the program: its own error line says what
         * happened; without one su refused the program or never ran it, and a usage error
         * (status 2) is a bug in the caller.
         */
        internal fun mapFailure(exitCode: Int?, stderr: String): FileOperationException {
            val error = ZtRootError.parse(stderr)
                ?: return if (exitCode == 2) {
                    FileOperationException(FileFailure.Failed, "usage")
                } else {
                    FileOperationException(FileFailure.PermissionDenied, "su refused the program")
                }
            val failure = when {
                error.mountsRemain -> FileFailure.MountPoint
                error.errno == "ENOENT" || error.errno == "ENOTDIR" -> FileFailure.NotFound
                error.errno == "EEXIST" -> FileFailure.AlreadyExists
                error.errno == "EACCES" || error.errno == "EPERM" || error.errno == "EROFS" -> FileFailure.PermissionDenied
                error.errno == "ENOSPC" || error.errno == "EDQUOT" -> FileFailure.NoSpace
                else -> FileFailure.Failed
            }
            return FileOperationException(failure, "${error.errno} at ${error.step}")
        }
    }
}

/**
 * Default [SuCommandRunner] spawning real `su` processes via [ProcessBuilder].
 */
internal object ProcessSuCommandRunner : SuCommandRunner {
    private const val IO_BUFFER_SIZE = 16 * 1024
    private const val MAX_STDERR_BYTES = 64 * 1024
    private const val MAX_READ_FRAME_BYTES = 1024 * 1024L
    private const val PROTOCOL_ERROR_EXIT_GRACE_MS = 2_000L
    private val WRITE_READY_BYTES = "READY\n".toByteArray(StandardCharsets.US_ASCII)

    override suspend fun run(spec: LaunchSpec, timeoutMs: Long): SuCommandResult =
        withContext(Dispatchers.IO) {
            val process = startProcess(spec)
                ?: return@withContext SuCommandResult(false, false, null, ByteArray(0), "", "failed to start su")
            try {
                process.feedStdinScript(spec)
                val stdoutBuf = ByteArrayOutputStream()
                val stderrBuf = ByteArrayOutputStream()
                val outThread = Thread {
                    try {
                        process.inputStream.copyTo(stdoutBuf, IO_BUFFER_SIZE)
                    } catch (_: IOException) {
                    }
                }
                val errThread = Thread {
                    readLimited(process.errorStream, stderrBuf, MAX_STDERR_BYTES)
                }
                outThread.start()
                errThread.start()
                val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    process.waitFor(5, TimeUnit.SECONDS)
                }
                outThread.join(2_000)
                errThread.join(2_000)
                SuCommandResult(
                    spawned = true,
                    timedOut = !finished,
                    exitCode = if (finished) process.exitValue() else null,
                    stdout = stdoutBuf.toByteArray(),
                    stderr = stderrBuf.toString(StandardCharsets.UTF_8.name()),
                )
            } finally {
                if (process.isAlive) {
                    process.destroyForcibly()
                }
            }
        }

    override suspend fun streamRead(
        spec: LaunchSpec,
        idleTimeoutMs: Long,
        sink: suspend (ByteArray, Int) -> Unit,
    ): SuReadResult = withContext(Dispatchers.IO) {
        val process = startProcess(spec)
            ?: return@withContext SuReadResult(false, false, null, 0L, "", "failed to start su")
        val stderrBuf = ByteArrayOutputStream()
        val errThread = Thread {
            readLimited(process.errorStream, stderrBuf, MAX_STDERR_BYTES)
        }
        errThread.start()
        val guard = StreamGuard(process, idleTimeoutMs, currentCoroutineContext()[Job])
        try {
            process.feedStdinScript(spec)
            val header = ByteArray(4)
            val buffer = ByteArray(IO_BUFFER_SIZE)
            var total = 0L
            var complete = false
            var protocolError = false
            val input = process.inputStream
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val headerRead = readExactBytes(input, header, header.size, guard::touch)
                    if (headerRead != header.size) {
                        protocolError = true
                        break
                    }
                    val length = parseFrameLength(header)
                    if (length == 0L) {
                        // A valid framed stream ends right after the zero-length marker.
                        if (input.read() >= 0) {
                            protocolError = true
                        } else {
                            complete = true
                        }
                        break
                    }
                    if (length > MAX_READ_FRAME_BYTES) {
                        protocolError = true
                        break
                    }
                    var remaining = length
                    while (remaining > 0L) {
                        currentCoroutineContext().ensureActive()
                        val want = minOf(remaining, buffer.size.toLong()).toInt()
                        val read = input.read(buffer, 0, want)
                        if (read < 0) {
                            protocolError = true
                            break
                        }
                        if (read > 0) {
                            guard.touch()
                            total += read
                            sink(buffer, read)
                            guard.touch()
                            remaining -= read
                        }
                    }
                    if (protocolError) break
                }
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                protocolError = true
            }
            currentCoroutineContext().ensureActive()
            val graceMs = if (protocolError) minOf(idleTimeoutMs.coerceAtLeast(1L), PROTOCOL_ERROR_EXIT_GRACE_MS) else null
            val (exited, exitCode) = finishAfterStream(process, errThread, guard, graceMs)
            val timedOut = guard.isTimedOut
            val stderr = stderrBuf.toString(StandardCharsets.UTF_8.name())
            val effectiveExitCode = effectiveExitCode(timedOut, exited, exitCode, stderr)
            SuReadResult(
                spawned = true,
                timedOut = timedOut,
                exitCode = effectiveExitCode,
                bytesRead = total,
                stderr = stderr,
                complete = complete && exited && !timedOut && !protocolError,
            )
        } finally {
            closeQuietly(process.inputStream)
            guard.close()
        }
    }

    override suspend fun streamWrite(
        spec: LaunchSpec,
        timeoutMs: Long,
        source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
    ): SuCommandResult = withContext(Dispatchers.IO) {
        val process = startProcess(spec)
            ?: return@withContext SuCommandResult(false, false, null, ByteArray(0), "", "failed to start su")
        val stderrBuf = ByteArrayOutputStream()
        val errThread = Thread {
            readLimited(process.errorStream, stderrBuf, MAX_STDERR_BYTES)
        }
        errThread.start()
        val guard = StreamGuard(process, timeoutMs, currentCoroutineContext()[Job])
        try {
            val stdin = process.outputStream
            val input = process.inputStream
            val script = spec.stdinScript ?: ""
            var scriptFailed = false
            try {
                stdin.write(script.toByteArray(StandardCharsets.UTF_8))
                stdin.flush()
                guard.touch()
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                // Process exited before reading the script; wait below reports the exit code/stderr.
                scriptFailed = true
            }
            var bytesSent = 0L
            var protocolError = false
            var ack = ByteArray(0)
            if (scriptFailed) {
                closeQuietly(stdin)
                protocolError = true
            } else {
                val ready = try {
                    readExactExpectedLine(input, WRITE_READY_BYTES, requireEofAfter = false, guard::touch)
                } catch (_: IOException) {
                    currentCoroutineContext().ensureActive()
                    false
                }
                currentCoroutineContext().ensureActive()
                if (!ready) {
                    closeQuietly(stdin)
                    protocolError = true
                } else {
                    var pipeFailure: IOException? = null
                    var framesWritten = false
                    try {
                        // The program takes length-prefixed chunks and commits only after the
                        // empty one, so an upload that dies half way never replaces the file.
                        source { buf, len ->
                            require(len in 0..buf.size) { "invalid chunk length: $len" }
                            if (len > 0) {
                                currentCoroutineContext().ensureActive()
                                try {
                                    stdin.write(frameHeader(len))
                                    var offset = 0
                                    while (offset < len) {
                                        currentCoroutineContext().ensureActive()
                                        val part = minOf(len - offset, IO_BUFFER_SIZE)
                                        stdin.write(buf, offset, part)
                                        offset += part
                                        bytesSent += part
                                        guard.touch()
                                    }
                                } catch (e: IOException) {
                                    pipeFailure = e
                                    throw e
                                }
                            }
                        }
                        try {
                            stdin.write(frameHeader(0))
                            stdin.flush()
                            guard.touch()
                            framesWritten = true
                        } catch (e: IOException) {
                            pipeFailure = e
                            throw e
                        }
                    } catch (e: IOException) {
                        currentCoroutineContext().ensureActive()
                        if (e !== pipeFailure) throw e
                        protocolError = true
                    }
                    if (framesWritten) {
                        val expectedAck = SuFileSystem.writeAckBytes(bytesSent)
                        val ackOk = try {
                            readExactExpectedLine(input, expectedAck, requireEofAfter = true, guard::touch)
                        } catch (_: IOException) {
                            currentCoroutineContext().ensureActive()
                            false
                        }
                        currentCoroutineContext().ensureActive()
                        if (ackOk && !guard.isTimedOut) {
                            ack = expectedAck
                        } else {
                            protocolError = true
                        }
                    }
                    closeQuietly(stdin)
                }
            }
            currentCoroutineContext().ensureActive()
            val graceMs = if (protocolError) minOf(timeoutMs.coerceAtLeast(1L), PROTOCOL_ERROR_EXIT_GRACE_MS) else null
            val (exited, exitCode) = finishAfterStream(process, errThread, guard, graceMs)
            val timedOut = guard.isTimedOut
            val stderr = stderrBuf.toString(StandardCharsets.UTF_8.name())
            val effectiveExitCode = effectiveExitCode(timedOut, exited, exitCode, stderr)
            val verifiedAck = if (exited && !timedOut && !protocolError) ack else ByteArray(0)
            SuCommandResult(
                spawned = true,
                timedOut = timedOut,
                exitCode = effectiveExitCode,
                stdout = verifiedAck,
                stderr = stderr,
            )
        } finally {
            closeQuietly(process.outputStream)
            closeQuietly(process.inputStream)
            guard.close()
        }
    }

    private fun effectiveExitCode(timedOut: Boolean, exited: Boolean, exitCode: Int?, stderr: String): Int? = when {
        timedOut -> null
        exited -> exitCode
        ZtRootError.parse(stderr) != null -> 1
        // Killed after a protocol error without a ztroot-error line: let the caller reject the bad reply.
        else -> 0
    }

    private fun finishAfterStream(
        process: Process,
        errThread: Thread,
        guard: StreamGuard,
        graceMs: Long?,
    ): Pair<Boolean, Int?> {
        if (guard.isTimedOut) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
            errThread.join(2_000)
            return false to null
        }
        val exited = if (graceMs != null) {
            process.waitFor(graceMs, TimeUnit.MILLISECONDS)
        } else {
            var done = false
            while (!guard.isTimedOut) {
                if (process.waitFor(200, TimeUnit.MILLISECONDS)) {
                    done = true
                    break
                }
            }
            done
        }
        if (!exited) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        errThread.join(2_000)
        return exited to if (exited) process.exitValue() else null
    }

    private class StreamGuard(
        private val process: Process,
        timeoutMs: Long,
        private val job: Job?,
    ) : Closeable {
        private val doneSignal = CountDownLatch(1)
        private val timedOut = AtomicBoolean(false)
        private val lastActivity = AtomicLong(System.nanoTime())
        private val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))
        private val watchdog = Thread {
            while (doneSignal.count > 0L) {
                if (job != null && !job.isActive) {
                    process.destroyForcibly()
                    break
                }
                val remainingNanos = timeoutNanos - (System.nanoTime() - lastActivity.get())
                if (remainingNanos <= 0L) {
                    timedOut.set(true)
                    process.destroyForcibly()
                    break
                }
                val waitMs = minOf(
                    TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L),
                    CANCEL_POLL_MS,
                )
                try {
                    if (doneSignal.await(waitMs, TimeUnit.MILLISECONDS)) break
                } catch (_: InterruptedException) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            name = "su-io-watchdog"
            start()
        }

        val isTimedOut: Boolean get() = timedOut.get()

        fun touch() {
            lastActivity.set(System.nanoTime())
        }

        override fun close() {
            doneSignal.countDown()
            watchdog.join(1_000)
            if (process.isAlive) {
                process.destroyForcibly()
            }
        }

        companion object {
            private const val CANCEL_POLL_MS = 50L
        }
    }

    private fun parseFrameLength(header: ByteArray): Long =
        ((header[0].toLong() and 0xffL) shl 24) or
            ((header[1].toLong() and 0xffL) shl 16) or
            ((header[2].toLong() and 0xffL) shl 8) or
            (header[3].toLong() and 0xffL)

    private fun readExactBytes(
        stream: java.io.InputStream,
        buffer: ByteArray,
        size: Int,
        onProgress: () -> Unit,
    ): Int {
        var have = 0
        while (have < size) {
            val n = stream.read(buffer, have, size - have)
            if (n < 0) return have
            if (n > 0) {
                onProgress()
                have += n
            }
        }
        return have
    }

    private fun readExactExpectedLine(
        stream: java.io.InputStream,
        expected: ByteArray,
        requireEofAfter: Boolean,
        onProgress: () -> Unit,
    ): Boolean {
        for (b in expected) {
            val got = stream.read()
            if (got < 0 || got.toByte() != b) return false
            onProgress()
        }
        if (requireEofAfter && stream.read() >= 0) return false
        return true
    }

    private fun closeQuietly(stream: Closeable) {
        try {
            stream.close()
        } catch (_: IOException) {
        }
    }

    private fun frameHeader(length: Int): ByteArray =
        byteArrayOf((length ushr 24).toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte())

    internal fun startProcess(spec: LaunchSpec): Process? = try {
        ProcessBuilder(listOf(spec.executable) + spec.arguments).apply {
            environment().clear()
            environment().putAll(spec.environment)
            directory(File(spec.workingDirectory))
            redirectErrorStream(false)
        }.start()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun readLimited(stream: java.io.InputStream, out: ByteArrayOutputStream, limit: Int) {
        val buf = ByteArray(2048)
        var total = 0
        try {
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                val keep = minOf(n, limit - total)
                if (keep > 0) {
                    out.write(buf, 0, keep)
                    total += keep
                }
            }
        } catch (_: IOException) {
        }
    }
}
