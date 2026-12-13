package dev.zerotermux.mcp

/** One child of a listed directory, relative to the environment's home. */
internal data class McpFileEntry(
    val name: String,
    /** Path inside the environment home, "/"-separated, no leading slash. */
    val path: String,
    val directory: Boolean,
    val sizeBytes: Long?,
    val modifiedAt: Long?,
)

/**
 * `files/read` payload: text when the content decodes as UTF-8, Base64 otherwise, so
 * binary files survive the round trip. [truncated] marks a file cut at the read cap;
 * [sizeBytes] is the full size so the caller knows how much was left out.
 */
internal sealed interface McpFileContent {
    val truncated: Boolean
    val sizeBytes: Long

    data class Text(
        val text: String,
        override val truncated: Boolean,
        override val sizeBytes: Long,
    ) : McpFileContent

    data class Base64(
        val data: String,
        override val truncated: Boolean,
        override val sizeBytes: Long,
    ) : McpFileContent
}

/**
 * `files/write` payload: exactly one variant is set — [Text] for UTF-8 content,
 * [Base64] for arbitrary bytes. The tool layer rejects calls carrying both or
 * neither before this reaches an operation.
 */
internal sealed interface McpFileWrite {
    data class Text(val text: String) : McpFileWrite
    data class Base64(val data: String) : McpFileWrite
}
