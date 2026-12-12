package dev.zerotermux.sync.data

import dev.zerotermux.sync.SyncFailure
import java.io.ByteArrayOutputStream
import okhttp3.ResponseBody

/** The two files every sync destination holds; transports map them onto their own layout. */
internal enum class SyncObject(val fileName: String) {
    Config("config.json"),
    Keys("keys.ztenc"),
}

internal data class SyncFileStat(val size: Long, val modifiedAtMs: Long?)

/**
 * The largest sync object a store reads back; a bigger remote answer fails as
 * [SyncFailure.Format] instead of being buffered whole. The files are small JSON lists and
 * sealed keys, so anything near this size is not a sync file this app wrote.
 */
internal const val MAX_SYNC_FILE_BYTES = 8L * 1024 * 1024

private const val READ_BUFFER = 64 * 1024

/**
 * What [SyncFileStore.read] returns: the bytes plus the version token a later conditional
 * [SyncFileStore.write] must present back. The token is opaque to the engine — each transport
 * defines it (a Workers version number, a WebDAV ETag, an SFTP content hash) — and null when
 * the server cannot identify the content at all.
 */
internal data class SyncFileRead(val data: ByteArray, val version: String?)

/**
 * What a conditional [SyncFileStore.write] asserts about the object's current state.
 * [Absent] requires the object not to exist yet; [Match] requires it to still carry the
 * version token an earlier [SyncFileStore.read] returned — a null token means the transport
 * cannot prove the precondition and the write fails as [SyncFailure.Unsupported].
 */
internal sealed interface SyncExpectation {
    data object Absent : SyncExpectation
    data class Match(val version: String?) : SyncExpectation
}

/**
 * What the sync engine needs from a destination: read, write and stat the two sync objects.
 * Implementations throw [SyncException] with the matching [SyncFailure] for transport problems
 * and return null from [read]/[stat] when the object does not exist yet. Writes are conditional:
 * a remote that moved between the read and the write rejects the precondition with
 * [SyncFailure.RemoteChanged] instead of being overwritten blindly.
 */
internal interface SyncFileStore {
    /** Attributes of [obj], or null when it does not exist. */
    suspend fun stat(obj: SyncObject): SyncFileStat?

    /** The whole content of [obj] plus its version token, or null when it does not exist. */
    suspend fun read(obj: SyncObject): SyncFileRead?

    /**
     * Replaces [obj] with [data] only while the remote still matches [expect]; creating the
     * remote collection when needed. Throws [SyncException] with [SyncFailure.RemoteChanged]
     * when the precondition fails and [SyncFailure.Unsupported] when it cannot be expressed.
     */
    suspend fun write(obj: SyncObject, data: ByteArray, expect: SyncExpectation)

    /** Ensures the remote collection exists; a no-op for stores that need none. */
    suspend fun makeDirectories()

    /** Releases the store's resources; HTTP stores hold none, SFTP closes its session. */
    suspend fun close() = Unit
}

/**
 * Reads a response body under the sync size cap: a declared length past
 * [MAX_SYNC_FILE_BYTES] fails before a byte is pulled, and bodies without one are capped
 * while streaming, so a hostile or broken server cannot make the app buffer it whole.
 */
internal fun ResponseBody?.readSyncBytes(): ByteArray {
    this ?: return ByteArray(0)
    if (contentLength() > MAX_SYNC_FILE_BYTES) {
        throw SyncException(SyncFailure.Format, "the sync file is too large")
    }
    val input = byteStream()
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(READ_BUFFER)
    var total = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > MAX_SYNC_FILE_BYTES) {
            throw SyncException(SyncFailure.Format, "the sync file is too large")
        }
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

/** A sync failure already classified for the settings page; [cause] keeps the transport detail. */
internal class SyncException(
    val failure: SyncFailure,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
