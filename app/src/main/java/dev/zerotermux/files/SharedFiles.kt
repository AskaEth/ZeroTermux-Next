package dev.zerotermux.files

/**
 * One item shared into the app via ACTION_SEND or ACTION_SEND_MULTIPLE. [uri] is the string form
 * of the incoming Android Uri, [name] is a sanitized file name safe for [dev.zerotermux.files.data.FileSystem],
 * and [sizeBytes] is the size reported by the provider if known.
 */
internal data class SharedFile(
    val uri: String,
    val name: String,
    val sizeBytes: Long?,
)

/** A batch of files shared into the app to be written into a chosen directory. */
internal data class SharedFiles(
    val files: List<SharedFile>,
)
