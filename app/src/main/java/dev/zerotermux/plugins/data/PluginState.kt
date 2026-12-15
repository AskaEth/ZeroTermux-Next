package dev.zerotermux.plugins.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Where plugin files and their writable data live under the app's files directory. */
internal object PluginDirs {
    const val ROOT = "plugins"
    const val DATA = "plugin-data"
}

/**
 * The per-plugin choices the user made: enabled or not, and which environments the plugin
 * applies to. Kept apart from [dev.zerotermux.plugins.PluginInstall] because the saved
 * form does not carry the version — the installed manifest always is the version of record.
 */
internal data class SavedPluginState(
    val enabled: Boolean,
    /**
     * null means the plugin applies to every environment it supports. An empty set means
     * the stored scope was empty or could not be decoded: the plugin then applies nowhere,
     * because reading a corrupt restriction as "everywhere" would silently widen it.
     */
    val environments: Set<Long>?,
)

/** What the saved "plugin_states" value decoded to. */
internal sealed interface PluginStates {
    data class Loaded(val states: Map<String, SavedPluginState>) : PluginStates

    /**
     * The stored value is not a readable state map. It must be reported, never answered
     * with an empty map: the next save would write "{}" over the user's plugin choices.
     */
    data object Unreadable : PluginStates
}

/** What the saved "plugin_integrity" value decoded to. */
internal sealed interface PluginIntegrityRecords {
    data class Loaded(val records: Map<String, Map<String, String>>) : PluginIntegrityRecords

    /**
     * The stored value is not a readable integrity map. It must be reported, never
     * answered with an empty map: the next save would write "{}" over the install-time
     * hashes, and every plugin would lose its tamper check.
     */
    data object Unreadable : PluginIntegrityRecords
}

/** Why the plugin store's saved data could not be read; the page picks copy per kind. */
internal enum class PluginStoreFailure {
    /** "plugin_states" — the per-plugin enabled and environment-scope choices. */
    StatesUnreadable,

    /** "plugin_integrity" — the install-time content hashes plugins are verified against. */
    IntegrityUnreadable,
}

/**
 * Where [PluginStore] persists plugin state and terminal style selections. Behind an
 * interface so unit tests can run the store without Android.
 */
internal interface PluginStateStore {
    fun readStates(): PluginStates
    fun writeStates(states: Map<String, SavedPluginState>)

    /** Content hash recorded at install, per plugin id and version directory name. */
    fun readIntegrity(): PluginIntegrityRecords
    fun writeIntegrity(integrity: Map<String, Map<String, String>>)

    /** The stored selection key ("<plugin id>/<contribution id>") for [key], or null for the default. */
    fun readSelection(key: String): String?
    fun writeSelection(key: String, value: String?)

    /** A stored on/off choice for [key]; null when the user never touched it. */
    fun readToggle(key: String): Boolean?
    fun writeToggle(key: String, value: Boolean?)
}

internal class SharedPluginStateStore(
    private val preferences: SharedPreferences,
    private val log: (tag: String, message: String, error: Throwable?) -> Unit = ::logcatWarning,
) : PluginStateStore {
    override fun readStates(): PluginStates {
        val record = try {
            preferences.getString(STATES_KEY, null)?.let { JSONObject(it) }
        } catch (e: RuntimeException) {
            log(TAG, "plugin states are not readable", e)
            return PluginStates.Unreadable
        } ?: return PluginStates.Loaded(emptyMap())
        val states = mutableMapOf<String, SavedPluginState>()
        val ids = record.keys()
        while (ids.hasNext()) {
            val id = ids.next()
            val entry = record.optJSONObject(id)
            if (entry == null) {
                // Not a state object at all: keep the plugin off and scoped nowhere rather
                // than letting defaults re-enable it or widen its scope.
                log(TAG, "plugin state for '$id' is not an object", null)
                states[id] = SavedPluginState(enabled = false, environments = emptySet())
                continue
            }
            states[id] = SavedPluginState(
                enabled = readEnabled(id, entry),
                environments = readScope(id, entry),
            )
        }
        return PluginStates.Loaded(states)
    }

    /**
     * The saved `enabled` flag; absent means the default (enabled). A present value that
     * is not a boolean — or a string "true"/"false" — is corruption: answering the
     * default would silently re-enable a plugin the user turned off, so it reports
     * disabled instead and logs.
     */
    private fun readEnabled(id: String, entry: JSONObject): Boolean =
        when (val value = entry.opt("enabled")) {
            null, JSONObject.NULL -> true
            is Boolean -> value
            is String -> when (value.lowercase()) {
                "true" -> true
                "false" -> false
                else -> corruptEnabled(id)
            }
            else -> corruptEnabled(id)
        }

    private fun corruptEnabled(id: String): Boolean {
        log(TAG, "plugin $id enabled flag is not readable", null)
        return false
    }

    /**
     * The saved environment scope of one plugin entry; null applies it everywhere. A
     * present but undecodable `env` answers an empty set — the plugin then applies
     * nowhere — because reading it as "everywhere" would silently widen a restriction
     * the user set.
     */
    private fun readScope(id: String, entry: JSONObject): Set<Long>? {
        if (!entry.has("env") || entry.isNull("env")) return null
        val list = entry.optJSONArray("env")
        if (list == null) {
            log(TAG, "plugin $id environment scope is not a list", null)
            return emptySet()
        }
        return try {
            (0 until list.length()).map { list.getLong(it) }.toSet()
        } catch (e: JSONException) {
            log(TAG, "plugin $id environment scope is not readable", e)
            emptySet()
        }
    }

    override fun writeStates(states: Map<String, SavedPluginState>) {
        val record = JSONObject()
        for ((id, state) in states) {
            record.put(
                id,
                JSONObject()
                    .put("enabled", state.enabled)
                    .put("env", state.environments?.let { ids ->
                        JSONArray(ids.sorted().map { it.toString() })
                    } ?: JSONObject.NULL),
            )
        }
        preferences.edit { putString(STATES_KEY, record.toString()) }
    }

    override fun readIntegrity(): PluginIntegrityRecords {
        val record = try {
            preferences.getString(INTEGRITY_KEY, null)?.let { JSONObject(it) }
        } catch (e: RuntimeException) {
            log(TAG, "plugin integrity records are not readable", e)
            return PluginIntegrityRecords.Unreadable
        } ?: return PluginIntegrityRecords.Loaded(emptyMap())
        val result = mutableMapOf<String, Map<String, String>>()
        val ids = record.keys()
        while (ids.hasNext()) {
            val id = ids.next()
            val versions = record.optJSONObject(id)
            if (versions == null) {
                // One undecodable entry means the stored value is not what the app wrote;
                // dropping it silently would switch off that plugin's tamper check, so
                // the whole record reports unreadable instead.
                log(TAG, "plugin integrity records for '$id' are not an object", null)
                return PluginIntegrityRecords.Unreadable
            }
            val hashes = mutableMapOf<String, String>()
            val keys = versions.keys()
            while (keys.hasNext()) {
                val version = keys.next()
                // The app only ever writes string hashes; anything else means the stored
                // value is not what it wrote. Coercing it (optString turns numbers and
                // objects into strings) would record a hash that can never match — or,
                // worse, drop the only record and let the plugin re-baseline as trusted —
                // so the whole record reports unreadable like a non-object entry does.
                val hash = versions.opt(version) as? String
                if (hash.isNullOrEmpty()) {
                    log(TAG, "plugin $id $version integrity hash is not a string", null)
                    return PluginIntegrityRecords.Unreadable
                }
                hashes[version] = hash
            }
            if (hashes.isNotEmpty()) result[id] = hashes
        }
        return PluginIntegrityRecords.Loaded(result)
    }

    override fun writeIntegrity(integrity: Map<String, Map<String, String>>) {
        val record = JSONObject()
        for ((id, versions) in integrity) {
            record.put(
                id,
                JSONObject().apply {
                    for ((version, hash) in versions) put(version, hash)
                },
            )
        }
        preferences.edit { putString(INTEGRITY_KEY, record.toString()) }
    }

    override fun readSelection(key: String): String? = preferences.getString("style_$key", null)

    override fun writeSelection(key: String, value: String?) {
        preferences.edit {
            if (value == null) remove("style_$key") else putString("style_$key", value)
        }
    }

    override fun readToggle(key: String): Boolean? =
        if (preferences.contains("toggle_$key")) preferences.getBoolean("toggle_$key", true) else null

    override fun writeToggle(key: String, value: Boolean?) {
        preferences.edit {
            if (value == null) remove("toggle_$key") else putBoolean("toggle_$key", value)
        }
    }

    private companion object {
        const val TAG = "PluginState"
        const val STATES_KEY = "plugin_states"
        const val INTEGRITY_KEY = "plugin_integrity"
    }
}

/** The production [SharedPluginStateStore.log]: a warning to logcat. */
private fun logcatWarning(tag: String, message: String, error: Throwable?) {
    if (error == null) Log.w(tag, message) else Log.w(tag, message, error)
}
