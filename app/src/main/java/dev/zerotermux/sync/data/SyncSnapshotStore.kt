package dev.zerotermux.sync.data

import dev.zerotermux.common.writeFileAtomic
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncFailure
import dev.zerotermux.sync.SyncSection
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Pre-overwrite backups: before a sync run replaces either side's content, the outgoing copy
 * lands here so a mistaken merge can be undone from the settings page. Each snapshot holds the
 * configuration as its `config.json` section object plus — when keys were part of the
 * overwrite — the already-sealed `keys.ztenc` envelope verbatim; key material is never stored
 * unsealed. Only the newest [RETAINED] snapshots are kept.
 */
internal class SyncSnapshotStore(private val dir: File) {

    enum class Origin { Local, Remote }

    /** What the settings list shows: when, which side lost content, and which sections. */
    data class Snapshot(
        val id: String,
        val at: Long,
        val origin: Origin,
        val sections: List<SyncSection>,
    )

    /** A snapshot's full content: [config] is null when the snapshot only carried keys. */
    data class Entry(val snapshot: Snapshot, val config: SyncAppConfig?, val keysEnvelope: ByteArray?)

    /** Newest first; see [readMeta] for how unreadable folders are treated. */
    fun list(): List<Snapshot> =
        dir.listFiles { file -> file.isDirectory }
            ?.mapNotNull { readMeta(it) }
            ?.sortedByDescending { it.at }
            ?: emptyList()

    /**
     * Null only when no such snapshot exists. Content that cannot be read or decoded is
     * corrupt: it fails the restore instead of silently importing part of the snapshot.
     */
    fun read(id: String): Entry? {
        val folder = snapshotDir(id) ?: return null
        val meta = parseMeta(folder) ?: return null
        val configFile = File(folder, CONFIG_NAME)
        val config = if (configFile.isFile) {
            try {
                SyncFileCodec.configFromSectionJson(JSONObject(configFile.readText(Charsets.UTF_8)))
            } catch (e: IOException) {
                throw SyncException(SyncFailure.Local, "a sync snapshot cannot be read", e)
            } catch (e: JSONException) {
                throw SyncException(SyncFailure.Local, "a sync snapshot is not readable JSON", e)
            }
        } else {
            null
        }
        val keysFile = File(folder, SyncFileCodec.KEYS_NAME)
        val keys = if (keysFile.isFile) {
            try {
                keysFile.readBytes()
            } catch (e: IOException) {
                throw SyncException(SyncFailure.Local, "a sync snapshot cannot be read", e)
            }
        } else {
            null
        }
        return Entry(meta, config, keys)
    }

    fun write(
        origin: Origin,
        at: Long,
        sections: Set<SyncSection>,
        config: SyncAppConfig?,
        keysEnvelope: ByteArray?,
    ) {
        val id = "${at}-${origin.name.lowercase()}-${System.nanoTime().toString(16)}"
        val folder = File(dir, id)
        folder.mkdirs()
        val meta = JSONObject()
            .put("format", FORMAT)
            .put("schema", SCHEMA)
            .put("at", at)
            .put("origin", origin.name)
            .put("sections", JSONArray().also { array ->
                sections.sortedBy { it.ordinal }.forEach { array.put(it.name) }
            })
        writeFileAtomic(File(folder, META_NAME), meta.toString().toByteArray(Charsets.UTF_8))
        if (config != null) {
            writeFileAtomic(
                File(folder, CONFIG_NAME),
                SyncFileCodec.configSectionJson(config).toString().toByteArray(Charsets.UTF_8),
            )
        }
        if (keysEnvelope != null) {
            writeFileAtomic(File(folder, SyncFileCodec.KEYS_NAME), keysEnvelope)
        }
        prune()
    }

    private fun prune() {
        val folders = dir.listFiles { file -> file.isDirectory }
            ?.sortedByDescending { it.name } ?: return
        folders.drop(RETAINED).forEach { it.deleteRecursively() }
    }

    /**
     * The lenient meta read [list] uses: a folder whose meta is missing or unreadable cannot
     * be shown or restored anyway, and skipping it destroys nothing — the bytes stay until
     * the snapshot ages out like any other. [read] goes through [parseMeta] instead, so a
     * restore reports the corruption rather than acting on partial content.
     */
    private fun readMeta(folder: File): Snapshot? = try {
        parseMeta(folder)
    } catch (e: SyncException) {
        null
    }

    /** Null only when the folder has no meta file — a write interrupted before it landed. */
    private fun parseMeta(folder: File): Snapshot? {
        val file = File(folder, META_NAME)
        if (!file.isFile) return null
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            throw SyncException(SyncFailure.Local, "a sync snapshot cannot be read", e)
        }
        val root = try {
            JSONObject(text)
        } catch (e: JSONException) {
            throw SyncException(SyncFailure.Local, "a sync snapshot is not readable JSON", e)
        }
        if (root.optString("format") != FORMAT || root.optInt("schema") != SCHEMA) {
            throw SyncException(SyncFailure.Local, "a sync snapshot has an unsupported format")
        }
        val origin = Origin.entries.firstOrNull { it.name == root.optString("origin") }
            ?: throw SyncException(SyncFailure.Local, "a sync snapshot has no known origin")
        val sections = root.optJSONArray("sections")?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                SyncSection.entries.firstOrNull { it.name == array.optString(index) }
            }
        }.orEmpty()
        return Snapshot(
            id = folder.name,
            at = root.optLong("at"),
            origin = origin,
            sections = sections,
        )
    }

    private fun snapshotDir(id: String): File? {
        if (id.any { it == '/' || it == '\\' || it == '.' }) return null
        return File(dir, id).takeIf { it.isDirectory }
    }

    private companion object {
        const val RETAINED = 5
        const val FORMAT = "zerotermux-sync-snapshot"
        const val SCHEMA = 1
        const val META_NAME = "meta.json"
        const val CONFIG_NAME = "config.json"
    }
}
