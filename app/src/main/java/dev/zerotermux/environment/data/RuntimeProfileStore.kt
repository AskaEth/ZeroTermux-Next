package dev.zerotermux.environment.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import dev.zerotermux.environment.DirectoryBind
import dev.zerotermux.environment.ROOTFS_RUNTIMES
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.defaultProfileId

/**
 * Runtime profiles, grouped by rootfs runtime. Every runtime always has its default profile;
 * edits to it are saved like any other.
 */
internal class RuntimeProfileStore(private val preferences: SharedPreferences) {
    private val unreadableState = MutableStateFlow(false)
    /**
     * True when the stored profile bytes are not valid JSON. The stored data is kept as it is and
     * does not accept new changes; only a successful [importJson] replaces it.
     */
    val storedProfilesUnreadable: StateFlow<Boolean> = unreadableState.asStateFlow()

    private val state = MutableStateFlow(withDefaults(readSaved()))
    val profiles = state.asStateFlow()

    /** Adds a new profile or replaces the one with the same id. */
    fun save(profile: RuntimeProfile) {
        // An unreadable store keeps its stored bytes; accepting the change here would show it
        // as saved and then lose it on the next start.
        if (unreadableState.value) return
        val current = state.value
        state.value = if (current.any { it.id == profile.id }) {
            current.map { if (it.id == profile.id) profile else it }
        } else {
            current + profile
        }
        persist()
    }

    /** Returns a fresh id for a profile that is not saved yet. */
    fun newId(): String = UUID.randomUUID().toString()

    /** Deletes a profile the person made; defaults stay. */
    fun delete(id: String) {
        if (unreadableState.value) return
        if (state.value.any { it.id == id && it.builtIn }) return
        state.value = state.value.filterNot { it.id == id }
        persist()
    }

    /** The persisted profiles as the sync file's `runtimeProfiles` array. */
    fun exportJson(): String {
        // Unreadable stored data reads as only the defaults; exporting that would make the sync
        // overwrite the intact remote profiles.
        check(!unreadableState.value) { "the stored runtime profiles are unreadable" }
        val data = JSONArray()
        state.value.forEach { data.put(it.toJson()) }
        return data.toString()
    }

    /**
     * Replaces the profiles with the synced [json]; the remote list wins wholesale, unreadable
     * entries are skipped and every runtime's default profile is re-ensured afterwards.
     * Throws [JSONException] when [json] itself is not a JSON array.
     */
    fun importJson(json: String) {
        val data = try {
            JSONArray(json)
        } catch (e: JSONException) {
            Log.w(TAG, "Failed to parse imported runtime profiles", e)
            throw e
        }
        val imported = (0 until data.length()).mapNotNull { data.optJSONObject(it)?.toProfile() }
        unreadableState.value = false
        state.value = withDefaults(imported)
        persist()
    }

    private fun withDefaults(saved: List<RuntimeProfile>): List<RuntimeProfile> =
        ROOTFS_RUNTIMES.map { runtime ->
            saved.firstOrNull { it.id == defaultProfileId(runtime) }
                ?: RuntimeProfile(defaultProfileId(runtime), runtime, name = null)
        } + saved.filterNot { profile -> ROOTFS_RUNTIMES.any { defaultProfileId(it) == profile.id } }

    private fun persist() {
        if (unreadableState.value) return
        val data = JSONArray()
        state.value.forEach { data.put(it.toJson()) }
        preferences.edit { putString("profiles", data.toString()) }
    }

    private fun readSaved(): List<RuntimeProfile> {
        val raw = preferences.getString("profiles", null) ?: return emptyList()
        val data = try {
            JSONArray(raw)
        } catch (e: JSONException) {
            Log.w(TAG, "Saved runtime profiles are unreadable", e)
            unreadableState.value = true
            return emptyList()
        }
        return (0 until data.length()).mapNotNull { index -> data.optJSONObject(index)?.toProfile() }
    }

    private companion object {
        const val TAG = "RuntimeProfileStore"
    }

}

/**
 * The process-wide [RuntimeProfileStore]: the view model edits profiles through it and the
 * environment backend resolves launches through the same instance, so a saved profile is
 * never stale for either side.
 */
internal object RuntimeProfiles {
    @Volatile
    private var instance: RuntimeProfileStore? = null

    fun store(context: Context): RuntimeProfileStore =
        instance ?: synchronized(this) {
            instance ?: RuntimeProfileStore(
                context.applicationContext.getSharedPreferences("runtime_profiles", Context.MODE_PRIVATE),
            ).also { instance = it }
        }
}

/**
 * Deletes a custom runtime profile from [store] and resets any environments
 * referencing it via [forgetProfile] back to their runtime's default profile.
 */
internal fun deleteRuntimeProfile(
    store: RuntimeProfileStore,
    forgetProfile: (String) -> Unit,
    profileId: String,
) {
    store.delete(profileId)
    forgetProfile(profileId)
}

private fun RuntimeProfile.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("runtime", runtime.name)
    .put("name", name ?: JSONObject.NULL)
    .put("sharedStorage", sharedStorage)
    .put("binds", JSONArray(binds.map { JSONObject().put("host", it.host).put("guest", it.guest).put("readOnly", it.readOnly) }))
    .put("dns", JSONArray(dns))
    .put("fakeRoot", fakeRoot)
    .put("isolate", isolate)
    .put("memoryLimitMb", memoryLimitMb ?: JSONObject.NULL)
    .put("cpuLimitPercent", cpuLimitPercent ?: JSONObject.NULL)
    .put("hostname", hostname ?: JSONObject.NULL)
    .put("readOnlyRoot", readOnlyRoot)

private fun JSONObject.toProfile(): RuntimeProfile? {
    val runtime = ROOTFS_RUNTIMES.firstOrNull { it.name == optString("runtime") } ?: return null
    val id = optString("id").takeIf { it.isNotBlank() } ?: return null
    val binds = optJSONArray("binds")
    val dns = optJSONArray("dns")
    return RuntimeProfile(
        id = id,
        runtime = runtime,
        name = optString("name").takeUnless { isNull("name") || it.isBlank() },
        sharedStorage = optBoolean("sharedStorage", true),
        binds = (0 until (binds?.length() ?: 0)).mapNotNull { i ->
            binds?.optJSONObject(i)?.let { DirectoryBind(it.optString("host"), it.optString("guest"), it.optBoolean("readOnly")) }
        },
        dns = (0 until (dns?.length() ?: 0)).mapNotNull { dns?.optString(it)?.takeIf(String::isNotBlank) },
        fakeRoot = optBoolean("fakeRoot", true),
        isolate = optBoolean("isolate"),
        memoryLimitMb = if (isNull("memoryLimitMb")) null else optInt("memoryLimitMb"),
        cpuLimitPercent = if (isNull("cpuLimitPercent")) null else optInt("cpuLimitPercent"),
        hostname = optString("hostname").takeUnless { isNull("hostname") || it.isBlank() },
        readOnlyRoot = optBoolean("readOnlyRoot"),
    )
}
