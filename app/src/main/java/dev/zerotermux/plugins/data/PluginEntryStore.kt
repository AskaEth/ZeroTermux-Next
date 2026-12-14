package dev.zerotermux.plugins.data

import android.content.Context
import android.content.SharedPreferences
import dev.zerotermux.plugins.entry.PluginEntryPin
import dev.zerotermux.plugins.entry.PluginEntryRecords
import dev.zerotermux.plugins.entry.PluginEntryTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The persisted state behind plugin entry points: which launcher shortcuts are pinned
 * (and to what target), which boot targets the user enabled, and which targets the home
 * page shows, in order. One SharedPreferences document backs all three, so pin, boot
 * and home mutations never interleave.
 *
 * Like [PluginHosts] this is a process-wide object: [init] loads the document once,
 * every public method takes the application [Context] and is safe to call from any
 * thread (the read-modify-write is synchronized). Reads come back as [StateFlow]s the
 * shortcut reconciler and home page collect.
 */
internal object PluginEntryStore {

    private const val PREFS = "plugin_entries"
    private const val KEY_RECORDS = "records"

    private val lock = Any()
    private var preferences: SharedPreferences? = null
    private var records: PluginEntryRecords = PluginEntryRecords.EMPTY

    private val _pins = MutableStateFlow<Map<String, PluginEntryPin>>(emptyMap())
    val pins: StateFlow<Map<String, PluginEntryPin>> = _pins.asStateFlow()

    private val _bootEnabled = MutableStateFlow<Set<String>>(emptySet())
    val bootEnabled: StateFlow<Set<String>> = _bootEnabled.asStateFlow()

    private val _home = MutableStateFlow<List<String>>(emptyList())
    val home: StateFlow<List<String>> = _home.asStateFlow()

    /** Loads the document on first use; later calls are no-ops. */
    fun init(context: Context) {
        synchronized(lock) {
            if (preferences != null) return
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val loaded = PluginEntryRecords.decode(prefs.getString(KEY_RECORDS, null))
            preferences = prefs
            records = loaded
            _pins.value = loaded.pins
            _bootEnabled.value = loaded.bootEnabled
            _home.value = loaded.home
        }
    }

    /** Records [pin] under its shortcut id, replacing any pin that already had it. */
    fun addPin(context: Context, pin: PluginEntryPin) {
        update(context) { it.withPin(pin) }
    }

    fun removePin(context: Context, shortcutId: String) {
        update(context) { it.withoutPin(shortcutId) }
    }

    /** The pin whose target is [key], if the user pinned that target already. */
    fun pinForTarget(context: Context, key: String): PluginEntryPin? {
        init(context)
        return synchronized(lock) {
            records.pins.values.firstOrNull { it.target.key == key }
        }
    }

    /** Marks the boot target [key] names enabled or not; non-boot keys are ignored. */
    fun setBootEnabled(context: Context, key: String, enabled: Boolean) {
        if (PluginEntryTarget.parse(key) !is PluginEntryTarget.Boot) return
        update(context) { it.withBoot(key, enabled) }
    }

    /** Replaces the home list; unparseable keys drop out, duplicates keep first order. */
    fun setHome(context: Context, keys: List<String>) {
        update(context) {
            it.withHome(keys.filter { key -> PluginEntryTarget.parse(key) != null })
        }
    }

    /** Appends [key] when absent; unparseable keys and duplicates are ignored. */
    fun addHome(context: Context, key: String) {
        if (PluginEntryTarget.parse(key) == null) return
        update(context) { it.withHome(it.home + key) }
    }

    /** Removes [key] from the home list. */
    fun removeHome(context: Context, key: String) {
        update(context) { it.withHome(it.home - key) }
    }

    /** Drops every record naming [pluginId]: its pins, boot toggles and home rows. */
    fun dropPlugin(context: Context, pluginId: String) {
        update(context) { it.withoutPlugin(pluginId) }
    }

    /** Drops every record naming [environmentId]. */
    fun dropEnvironment(context: Context, environmentId: Long) {
        update(context) { it.withoutEnvironment(environmentId) }
    }

    private fun update(context: Context, transform: (PluginEntryRecords) -> PluginEntryRecords) {
        init(context)
        synchronized(lock) {
            val next = transform(records)
            if (next == records) return
            records = next
            preferences?.edit()?.putString(KEY_RECORDS, PluginEntryRecords.encode(next))?.apply()
            _pins.value = next.pins
            _bootEnabled.value = next.bootEnabled
            _home.value = next.home
        }
    }
}
