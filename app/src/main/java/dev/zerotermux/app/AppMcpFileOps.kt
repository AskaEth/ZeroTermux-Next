package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.common.deleteTree
import dev.zerotermux.common.listDirEntries
import dev.zerotermux.common.writeFileAtomic
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.data.environmentHomeDir
import dev.zerotermux.environment.data.isInsideRoot
import dev.zerotermux.environment.data.resolveDocumentPath
import dev.zerotermux.environment.profileFor
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpFileContent
import dev.zerotermux.mcp.McpFileEntry
import dev.zerotermux.mcp.McpFileWrite
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpFileOps
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The app's [McpFileOps]: file operations inside an environment's home, resolved through
 * the same [environmentHomeDir]/[resolveDocumentPath] pair the documents provider uses,
 * so an MCP client sees exactly the tree the file picker shows and a symlink can never
 * lead a read, write or delete outside the home. Paths are "/"-separated and relative to
 * the home; "" and "." both name the home itself.
 *
 * The environment list and runtime profiles are read per call — the snapshot flows are
 * the same ones the interface observes, so a just-created environment or a just-saved
 * profile is visible without a restart. The constructor takes the lookups as lambdas so
 * unit tests can point them at plain lists and a temporary directory.
 */
internal class AppMcpFileOps(
    private val filesDir: File,
    private val environments: () -> List<LinuxEnvironment>,
    private val profiles: () -> List<RuntimeProfile>,
) : McpFileOps {

    /** A path resolved inside an environment home; [isHome] marks the home itself. */
    private class Target(
        val home: File,
        val file: File,
        /** The normalized in-home path ("" for the home), used for child paths. */
        val path: String,
        /** The path as the caller sent it, for error reporting. */
        val requestPath: String,
        val isHome: Boolean,
    )

    override suspend fun list(environmentId: Long, path: String): McpOpResult<List<McpFileEntry>> =
        withContext(Dispatchers.IO) {
            when (val target = resolve(environmentId, path)) {
                is McpOpResult.Failed -> target
                is McpOpResult.Ok -> listEntries(target.value)
            }
        }

    override suspend fun read(environmentId: Long, path: String, maxBytes: Int): McpOpResult<McpFileContent> =
        withContext(Dispatchers.IO) {
            when (val target = resolve(environmentId, path)) {
                is McpOpResult.Failed -> target
                is McpOpResult.Ok -> readFile(target.value, maxBytes)
            }
        }

    override suspend fun write(environmentId: Long, path: String, content: McpFileWrite): McpOpResult<Unit> =
        withContext(Dispatchers.IO) {
            when (val target = resolve(environmentId, path)) {
                is McpOpResult.Failed -> target
                is McpOpResult.Ok -> writeFile(target.value, content)
            }
        }

    override suspend fun delete(environmentId: Long, path: String, recursive: Boolean): McpOpResult<Unit> =
        withContext(Dispatchers.IO) {
            when (val target = resolve(environmentId, path)) {
                is McpOpResult.Failed -> target
                is McpOpResult.Ok -> deleteFile(target.value, recursive)
            }
        }

    private fun listEntries(target: Target): McpOpResult<List<McpFileEntry>> {
        val dir = target.file
        if (!dir.exists()) {
            return McpOpResult.Failed(McpToolError.NotFound("path ${target.requestPath}"))
        }
        if (!dir.isDirectory) {
            return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.InvalidArgument, "the path is not a directory"),
            )
        }
        val entries = listDirEntries(dir.toPath())
            .sortedBy { it.fileName.toString() }
            .map { child ->
                val childFile = child.toFile()
                // A symlinked directory counts only while its target stays inside the home,
                // the same rule the documents provider applies to its rows.
                val directory = childFile.isDirectory &&
                    (!Files.isSymbolicLink(child) || isInsideRoot(target.home, childFile))
                McpFileEntry(
                    name = child.fileName.toString(),
                    path = childPath(target.path, child.fileName.toString()),
                    directory = directory,
                    sizeBytes = if (directory) null else childFile.length(),
                    modifiedAt = childFile.lastModified().takeIf { it > 0 },
                )
            }
        return McpOpResult.Ok(entries)
    }

    /**
     * Maps [path] inside [environmentId]'s home to a file, or answers why it cannot:
     * unknown environment, an environment with no files on this device, a malformed path,
     * or one whose canonical target leaves the home. "" and "." name the home itself.
     */
    private fun resolve(environmentId: Long, path: String): McpOpResult<Target> {
        val environment = environments().firstOrNull { it.id == environmentId }
            ?: return McpOpResult.Failed(McpToolError.NotFound("environment $environmentId"))
        val fakeRoot = profiles().profileFor(environment)?.fakeRoot != false
        val home = environmentHomeDir(filesDir, environment, fakeRoot)
            ?: return McpOpResult.Failed(
                McpToolError.Failed(
                    McpFailReason.Unavailable,
                    "the environment has no files on this device",
                ),
            )
        val normalized = if (path == ".") "" else path
        if (normalized.isNotEmpty() &&
            normalized.split('/').any { it.isEmpty() || it == "." || it == ".." }
        ) {
            return McpOpResult.Failed(
                McpToolError.Failed(
                    McpFailReason.InvalidArgument,
                    "the path is not valid inside the environment home",
                ),
            )
        }
        val file = resolveDocumentPath(home, normalized)
            ?: return McpOpResult.Failed(McpToolError.NotFound("path $path"))
        return McpOpResult.Ok(Target(home, file, normalized, path, normalized.isEmpty()))
    }

    private fun readFile(target: Target, maxBytes: Int): McpOpResult<McpFileContent> {
        val file = target.file
        if (!file.exists()) {
            return McpOpResult.Failed(McpToolError.NotFound("path ${target.requestPath}"))
        }
        if (file.isDirectory) {
            return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.InvalidArgument, "the path is a directory"),
            )
        }
        val sizeBytes = file.length()
        val bytes = try {
            file.inputStream().use { it.readUpTo(maxBytes) }
        } catch (e: FileNotFoundException) {
            // The file vanished between the existence check and the open.
            return McpOpResult.Failed(McpToolError.NotFound("path ${target.requestPath}"))
        } catch (e: IOException) {
            return McpOpResult.Failed(McpToolError.Failed(McpFailReason.Io))
        }
        val truncated = sizeBytes > bytes.size
        decodeUtf8(bytes)?.let { text ->
            return McpOpResult.Ok(McpFileContent.Text(text, truncated, sizeBytes))
        }
        return McpOpResult.Ok(
            McpFileContent.Base64(Base64.getEncoder().encodeToString(bytes), truncated, sizeBytes),
        )
    }

    /** Reads at most [limit] bytes; the caller's cap keeps the allocation bounded. */
    private fun InputStream.readUpTo(limit: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(limit, 8192))
        val buffer = ByteArray(minOf(limit, 64 * 1024))
        var remaining = limit
        while (remaining > 0) {
            val read = read(buffer, 0, minOf(buffer.size, remaining))
            if (read < 0) break
            out.write(buffer, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    /** The text when [bytes] is well-formed UTF-8; null sends the caller to Base64. */
    private fun decodeUtf8(bytes: ByteArray): String? {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            null
        }
    }

    private fun writeFile(target: Target, content: McpFileWrite): McpOpResult<Unit> {
        val file = target.file
        if (file.isDirectory) {
            return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.InvalidArgument, "the path is a directory"),
            )
        }
        val bytes = when (content) {
            is McpFileWrite.Text -> content.text.toByteArray(Charsets.UTF_8)
            is McpFileWrite.Base64 -> try {
                Base64.getDecoder().decode(content.data)
            } catch (e: IllegalArgumentException) {
                return McpOpResult.Failed(
                    McpToolError.Failed(
                        McpFailReason.InvalidArgument,
                        "the base64 content is not valid",
                    ),
                )
            }
        }
        val parent = file.parentFile
        if (parent != null && parent.isFile) {
            return McpOpResult.Failed(
                McpToolError.Failed(
                    McpFailReason.InvalidArgument,
                    "the parent path is not a directory",
                ),
            )
        }
        return try {
            writeFileAtomic(file, bytes)
            McpOpResult.Ok(Unit)
        } catch (e: IOException) {
            McpOpResult.Failed(McpToolError.Failed(McpFailReason.Io))
        } catch (e: SecurityException) {
            McpOpResult.Failed(McpToolError.Failed(McpFailReason.Io))
        }
    }

    private fun deleteFile(target: Target, recursive: Boolean): McpOpResult<Unit> {
        if (target.isHome) {
            return McpOpResult.Failed(
                McpToolError.Failed(
                    McpFailReason.InvalidArgument,
                    "the environment home cannot be deleted",
                ),
            )
        }
        val file = target.file
        // NOFOLLOW existence: a dangling symlink is still an entry worth deleting.
        if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return McpOpResult.Failed(McpToolError.NotFound("path ${target.requestPath}"))
        }
        val directory = Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        if (directory && !recursive && listDirEntries(file.toPath()).isNotEmpty()) {
            return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.InvalidArgument, "the directory is not empty"),
            )
        }
        return if (deleteTree(file.toPath())) {
            McpOpResult.Ok(Unit)
        } else {
            McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Io, "some entries could not be deleted"),
            )
        }
    }

    private fun childPath(parentPath: String, name: String): String =
        if (parentPath.isEmpty()) name else "$parentPath/$name"

    companion object {
        /** The ops instance [AppMcpBackend] serves; the stores are read fresh per call. */
        fun create(context: Context): AppMcpFileOps {
            val app = context.applicationContext
            return AppMcpFileOps(
                filesDir = app.filesDir,
                environments = {
                    EnvironmentListing.backend(app).snapshot.value.environments
                },
                profiles = {
                    RuntimeProfiles.store(app).profiles.value
                },
            )
        }
    }
}
