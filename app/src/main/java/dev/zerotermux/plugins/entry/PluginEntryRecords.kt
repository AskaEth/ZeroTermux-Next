package dev.zerotermux.plugins.entry

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * One pinned launcher shortcut: the shortcut id the launcher gave it (needed for
 * `disableShortcuts` and `enableShortcuts`) and the entry target it resolves to.
 */
internal data class PluginEntryPin(
    val shortcutId: String,
    val target: PluginEntryTarget,
    val pinnedAt: Long,
)

/**
 * Everything the entry layer persists, kept as one JSON document in a single
 * SharedPreferences value so a mutation is one atomic write. [bootEnabled] and
 * [home] store target keys, not objects: the stored string is also the identity the
 * codec and shortcut ids share, and resolution happens against live state on every
 * read — a stored target never carries a copy of plugin or environment data.
 */
internal data class PluginEntryRecords(
    val pins: Map<String, PluginEntryPin> = emptyMap(),
    val bootEnabled: Set<String> = emptySet(),
    val home: List<String> = emptyList(),
) {

    /** Adds or replaces the pin under [shortcutId]. */
    fun withPin(pin: PluginEntryPin): PluginEntryRecords =
        copy(pins = pins + (pin.shortcutId to pin))

    fun withoutPin(shortcutId: String): PluginEntryRecords =
        copy(pins = pins - shortcutId)

    /** Marks [key] enabled for boot, or clears it when [enabled] is false. */
    fun withBoot(key: String, enabled: Boolean): PluginEntryRecords =
        if (enabled) copy(bootEnabled = bootEnabled + key)
        else copy(bootEnabled = bootEnabled - key)

    /** Replaces the home list, dropping duplicate keys while keeping first-seen order. */
    fun withHome(keys: List<String>): PluginEntryRecords =
        copy(home = keys.distinct())

    /**
     * Drops every pin, boot toggle and home row whose target names [pluginId] — the
     * uninstall cleanup: a removed plugin's entries can never resolve again.
     */
    fun withoutPlugin(pluginId: String): PluginEntryRecords =
        dropTargets { it.pluginId == pluginId }

    /** Same cleanup for [environmentId]: a deleted environment's entries go with it. */
    fun withoutEnvironment(environmentId: Long): PluginEntryRecords =
        dropTargets { it.environmentId == environmentId }

    private fun dropTargets(matches: (PluginEntryTarget) -> Boolean): PluginEntryRecords {
        fun keyMatches(key: String): Boolean =
            PluginEntryTarget.parse(key)?.let(matches) ?: false
        return copy(
            pins = pins.filterValues { !matches(it.target) },
            bootEnabled = bootEnabled.filterTo(HashSet()) { !keyMatches(it) },
            home = home.filterNot(::keyMatches),
        )
    }

    companion object {
        val EMPTY = PluginEntryRecords()

        fun decode(raw: String?): PluginEntryRecords {
            val text = raw?.takeIf { it.isNotBlank() } ?: return EMPTY
            val json = try {
                JSONObject(text)
            } catch (e: JSONException) {
                return EMPTY
            }
            val pins = json.optJSONObject("pins")?.let { pinsJson ->
                buildMap {
                    for (key in pinsJson.keys()) {
                        val pinJson = pinsJson.optJSONObject(key) ?: continue
                        val targetJson = pinJson.optString("t").takeIf { it.isNotEmpty() }
                            ?: continue
                        val target = PluginEntryTarget.parse(targetJson) ?: continue
                        put(key, PluginEntryPin(
                            shortcutId = key,
                            target = target,
                            pinnedAt = pinJson.optLong("at", 0L),
                        ))
                    }
                }
            } ?: emptyMap()
            val boot = json.optJSONArray("boot")?.let { array ->
                buildSet {
                    for (i in 0 until array.length()) {
                        val key = array.optString(i).takeIf { it.isNotEmpty() } ?: continue
                        PluginEntryTarget.parse(key) ?: continue
                        add(key)
                    }
                }
            } ?: emptySet()
            val home = json.optJSONArray("home")?.let { array ->
                buildList {
                    for (i in 0 until array.length()) {
                        val key = array.optString(i).takeIf { it.isNotEmpty() } ?: continue
                        PluginEntryTarget.parse(key) ?: continue
                        add(key)
                    }
                }.distinct()
            } ?: emptyList()
            return PluginEntryRecords(pins, boot, home)
        }

        fun encode(records: PluginEntryRecords): String {
            val pinsJson = JSONObject()
            for ((shortcutId, pin) in records.pins) {
                pinsJson.put(shortcutId, JSONObject()
                    .put("t", pin.target.key)
                    .put("at", pin.pinnedAt))
            }
            return JSONObject()
                .put("pins", pinsJson)
                .put("boot", JSONArray(records.bootEnabled.toList()))
                .put("home", JSONArray(records.home))
                .toString()
        }
    }
}
