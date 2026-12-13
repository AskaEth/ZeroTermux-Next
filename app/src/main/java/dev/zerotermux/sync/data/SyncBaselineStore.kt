package dev.zerotermux.sync.data

import dev.zerotermux.common.writeFileAtomic
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.SyncFailure
import dev.zerotermux.sync.targetKey
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import org.json.JSONException
import org.json.JSONObject

/**
 * The content both sides held after the last completed exchange — the three-way merge's common
 * ancestor, kept one file per sync target under [dir] (the file name is the target's
 * [SyncConfiguration.targetKey] digest). The configuration is stored as its `config.json`
 * section object; keys are kept only as each key's id and content fingerprint, never as key
 * material. Files are rewritten atomically, so a crash mid-write cannot leave a torn
 * baseline, and only the current target's baseline is kept: writing one removes every other
 * target's file, so switching destinations starts from "never synced" instead of merging
 * against content the new target never saw.
 */
internal class SyncBaselineStore(private val dir: File) {

    /** [config] is null only in memory; a stored baseline always carries one. */
    data class Baseline(
        val config: SyncAppConfig,
        val keyFingerprints: Map<String, String>,
        val savedAt: Long,
        val keyRestorePending: Boolean = false,
    )

    /**
     * Null only when this target never synced. A file that exists but cannot be read or
     * decoded is corrupt state, not an empty baseline: it fails the run so the merge never
     * runs against a made-up ancestor and the file is not overwritten by the next write.
     */
    fun read(config: SyncConfiguration): Baseline? {
        val text = try {
            file(config).readText(Charsets.UTF_8)
        } catch (e: FileNotFoundException) {
            return null
        } catch (e: IOException) {
            throw SyncException(SyncFailure.Local, "the sync baseline cannot be read", e)
        }
        val root = try {
            JSONObject(text)
        } catch (e: JSONException) {
            throw SyncException(SyncFailure.Local, "the sync baseline is not readable JSON", e)
        }
        if (root.optString("format") != FORMAT || root.optInt("schema") != SCHEMA) {
            throw SyncException(SyncFailure.Local, "the sync baseline has an unsupported format")
        }
        val configSection = root.optJSONObject("config")?.let(SyncFileCodec::configFromSectionJson)
            ?: throw SyncException(SyncFailure.Local, "the sync baseline has no configuration")
        val keys = root.optJSONObject("keys") ?: JSONObject()
        val fingerprints = keys.keys().asSequence().associateWith { keys.optString(it) }
        return Baseline(configSection, fingerprints, root.optLong("savedAt"), root.optBoolean("keyRestorePending"))
    }

    fun write(config: SyncConfiguration, baseline: Baseline, at: Long) {
        val file = file(config)
        val root = JSONObject()
            .put("format", FORMAT)
            .put("schema", SCHEMA)
            .put("savedAt", at)
            .put("keyRestorePending", baseline.keyRestorePending)
            .put("config", SyncFileCodec.configSectionJson(baseline.config))
            .put("keys", JSONObject().also { keys ->
                baseline.keyFingerprints.forEach { (id, fp) -> keys.put(id, fp) }
            })
        writeFileAtomic(file, root.toString().toByteArray(Charsets.UTF_8))
        dir.listFiles()
            ?.filter { it.name != file.name }
            ?.forEach { it.delete() }
    }

    private fun file(config: SyncConfiguration): File = File(dir, "${config.targetKey()}.json")

    private companion object {
        const val FORMAT = "zerotermux-sync-baseline"
        const val SCHEMA = 1
    }
}
