package dev.zerotermux.environment.data

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import dev.zerotermux.common.writeFileAtomic
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** What the pending-export record file decoded to. */
internal sealed interface PendingExportRecords {
    /** The URIs a dead export still owes a sweep; empty when nothing is tracked. */
    data class Loaded(val uris: Set<String>) : PendingExportRecords

    /**
     * The record file exists but cannot be read. It must be reported, never answered
     * with an empty set: the next write would drop every URI still owed a sweep.
     */
    data object Unreadable : PendingExportRecords
}

/**
 * Remembers which SAF documents running exports are writing, so the next launch can delete
 * the partial package a killed process leaves behind — the exporter can only remove the
 * document while it is alive to do so. Every tracked document carries a persisted URI
 * grant, which is what lets the sweep still reach it after a restart; providers that do
 * not offer persisted grants simply leave their exports untracked, the same as before.
 * [settle] runs on every finished export: the document is then either complete and must
 * be kept, or already deleted by the export itself. Only a process death between track
 * and settle leaves an entry behind, and [sweep] collects exactly those.
 */
internal object PendingExportDocuments {
    private const val TAG = "PendingExportDocs"
    private const val FILE_NAME = "pending-export-documents"
    private val GRANT_FLAGS =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    private val lock = Any()

    /**
     * Starts tracking [uri] as an export destination. A provider that refuses a persisted
     * grant cannot be swept later, so the document is left untracked rather than recorded
     * without a way to reach it.
     */
    fun track(context: Context, uri: Uri) {
        val resolver = context.contentResolver
        val granted = try {
            resolver.takePersistableUriPermission(uri, GRANT_FLAGS)
            true
        } catch (_: SecurityException) {
            false
        }
        if (!granted) {
            Log.w(TAG, "provider does not persist grants; export document stays untracked")
            return
        }
        if (!record(context.filesDir, uri.toString())) {
            releasePersistableGrant(resolver, uri)
        }
    }

    /** The export ended: forget [uri] and drop the grant the tracker took on it. */
    fun settle(context: Context, uri: Uri) {
        if (forget(context.filesDir, uri.toString())) {
            releasePersistableGrant(context.contentResolver, uri)
        }
    }

    /**
     * Deletes every document a dead export left behind. Entries whose document is already
     * gone — the export deleted it before dying — are dropped too; only documents that
     * still exist and refuse deletion stay recorded for the next launch.
     */
    fun sweep(context: Context) {
        val resolver = context.contentResolver
        sweep(context.filesDir) { uri -> removeDocument(resolver, Uri.parse(uri)) }
    }

    /** Removes [uri]'s document and its persisted grant; false while the document remains. */
    private fun removeDocument(resolver: ContentResolver, uri: Uri): Boolean {
        val deleted = try {
            DocumentsContract.deleteDocument(resolver, uri) != null
        } catch (_: FileNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        }
        if (!deleted && documentExists(resolver, uri)) return false
        releasePersistableGrant(resolver, uri)
        return true
    }

    private fun releasePersistableGrant(resolver: ContentResolver, uri: Uri) {
        try {
            resolver.releasePersistableUriPermission(uri, GRANT_FLAGS)
        } catch (_: SecurityException) {
            // The persisted grant may already have been revoked by the provider or system.
        }
    }

    /** Whether the provider still lists [uri]; a document the export already removed counts as gone. */
    private fun documentExists(resolver: ContentResolver, uri: Uri): Boolean =
        resolver
            .query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?.use { it.moveToFirst() } == true

    // ---- the record file --------------------------------------------------------

    /**
     * Deletes every recorded document [remove] confirms gone. The file is re-read under the
     * lock before rewriting so a document tracked while the sweep ran is not lost; a record
     * that cannot be read or written keeps every entry for the next launch.
     */
    internal fun sweep(filesDir: File, remove: (String) -> Boolean) {
        val pending = synchronized(lock) { read(filesDir) }
        val tracked = (pending as? PendingExportRecords.Loaded)?.uris.orEmpty()
        if (tracked.isEmpty()) return
        val handled = tracked.filter { uri ->
            try {
                remove(uri)
            } catch (e: Exception) {
                Log.w(TAG, "sweep could not remove a pending export document", e)
                false
            }
        }.toSet()
        if (handled.isEmpty()) return
        synchronized(lock) {
            val current = read(filesDir)
            if (current is PendingExportRecords.Loaded) {
                write(filesDir, current.uris - handled)
            }
        }
    }

    /** Adds [uri] to the record; false when the record is unreadable or the write failed. */
    internal fun record(filesDir: File, uri: String): Boolean = synchronized(lock) {
        when (val current = read(filesDir)) {
            is PendingExportRecords.Unreadable -> false
            is PendingExportRecords.Loaded -> write(filesDir, current.uris + uri)
        }
    }

    /** Drops [uri] from the record; false when it was not tracked or the write failed. */
    internal fun forget(filesDir: File, uri: String): Boolean = synchronized(lock) {
        when (val current = read(filesDir)) {
            is PendingExportRecords.Unreadable -> false
            is PendingExportRecords.Loaded ->
                uri in current.uris && write(filesDir, current.uris - uri)
        }
    }

    private fun store(filesDir: File): File = File(filesDir, FILE_NAME)

    internal fun read(filesDir: File): PendingExportRecords {
        val file = store(filesDir)
        if (!file.exists()) return PendingExportRecords.Loaded(emptySet())
        return try {
            PendingExportRecords.Loaded(
                file.readText().lineSequence().filter { it.isNotEmpty() }.toSet(),
            )
        } catch (e: Exception) {
            Log.w(TAG, "pending export record is unreadable", e)
            PendingExportRecords.Unreadable
        }
    }

    /** False when the record could not be written; the failure is already in logcat. */
    private fun write(filesDir: File, uris: Set<String>): Boolean {
        val file = store(filesDir)
        return try {
            if (uris.isEmpty()) {
                // delete() reports failure only by returning false.
                if (!file.delete() && file.exists()) throw IOException("cannot delete ${file.path}")
            } else {
                writeFileAtomic(file, (uris.joinToString("\n") + "\n").toByteArray())
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "could not write the pending export record", e)
            false
        }
    }
}
