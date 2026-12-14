package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpFileContent
import dev.zerotermux.mcp.McpFileEntry
import dev.zerotermux.mcp.McpFileWrite
import dev.zerotermux.mcp.McpOpResult

/**
 * File operations inside an environment's home directory, backing the `files/`
 * tools. Implemented in the `app` layer over the same document/SAF-free path
 * resolution the environment file browser uses; paths are always relative to
 * the environment home, "/"-separated, with "" or "." meaning home itself.
 *
 * The tool layer has already checked the environment is inside the caller's
 * scope; implementations must additionally refuse paths that resolve outside
 * the home (the existing `resolveDocumentPath`-style guard).
 */
internal interface McpFileOps {
    /** Lists one directory's children; [path] must name a directory. */
    suspend fun list(environmentId: Long, path: String): McpOpResult<List<McpFileEntry>>

    /**
     * Reads up to [maxBytes] of a file. Text decodes as UTF-8, anything else
     * comes back Base64; [McpFileContent.truncated] marks a cut file.
     */
    suspend fun read(environmentId: Long, path: String, maxBytes: Int): McpOpResult<McpFileContent>

    /**
     * Writes [content] to [path], creating parent directories as needed and
     * replacing an existing file atomically where the backend allows.
     */
    suspend fun write(environmentId: Long, path: String, content: McpFileWrite): McpOpResult<Unit>

    /**
     * Deletes a file, or a directory when [recursive] is set; deleting a
     * non-empty directory without it fails with `McpFailReason.InvalidArgument`.
     * The environment home itself can never be deleted.
     */
    suspend fun delete(environmentId: Long, path: String, recursive: Boolean): McpOpResult<Unit>
}
