package dev.zerotermux.access.data

import android.content.SharedPreferences
import dev.zerotermux.access.AccessStorageDamagedException
import dev.zerotermux.access.AccessStorageState
import dev.zerotermux.access.AccessTemplate
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.UserAccessTemplate
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PreferencesKeyValueStorage
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONException

/**
 * The permission templates: the three built-ins — which are fixed and never persisted — plus
 * the user templates saved as JSON. The flow always lists built-ins first, then user
 * templates, so the template manager shows one ordered list. Which services reference a
 * template is answered by `templateUsers` in the package root, which needs the service and
 * remote access stores as well.
 *
 * [storedTemplates] reports what the saved document decoded to. While it is
 * [AccessStorageState.Damaged] the stored bytes are kept untouched — every write throws
 * [AccessStorageDamagedException] instead of overwriting them — until
 * [clearDamagedTemplates] drops them and the store starts over.
 */
internal class AccessTemplateStore(private val storage: KeyValueStorage) {

    constructor(preferences: SharedPreferences) : this(PreferencesKeyValueStorage(preferences))

    private val _storedTemplates = MutableStateFlow(readTemplates())
    private val users = MutableStateFlow(loadedUsers(_storedTemplates.value))
    private val state = MutableStateFlow(combined(users.value))
    private val lock = Any()

    /** Built-ins first, then user templates in saved order. */
    val templates: StateFlow<List<AccessTemplate>> = state.asStateFlow()

    /**
     * What the saved user templates decoded to: [AccessStorageState.Loaded] with the stored
     * list, or [AccessStorageState.Damaged] when the stored JSON cannot be read. While
     * damaged, [templates] shows only the built-ins and writes are refused.
     */
    val storedTemplates: StateFlow<AccessStorageState<List<UserAccessTemplate>>> =
        _storedTemplates.asStateFlow()

    /** A fresh id for a template that is not saved yet. */
    fun newId(): String = UUID.randomUUID().toString()

    /** Adds a template or replaces the user template with the same id. */
    fun save(template: UserAccessTemplate) {
        synchronized(lock) {
            requireWritable()
            val current = users.value
            setUsers(
                if (current.any { it.id == template.id }) {
                    current.map { if (it.id == template.id) template else it }
                } else {
                    current + template
                },
            )
            persist()
        }
    }

    /** Renames a user template; built-ins and unknown ids are left alone. */
    fun rename(id: String, name: String) {
        synchronized(lock) {
            requireWritable()
            val template = users.value.firstOrNull { it.id == id } ?: return
            save(template.copy(name = name))
        }
    }

    /** Deletes a user template; built-ins and unknown ids stay. Returns whether one was removed. */
    fun delete(id: String): Boolean = synchronized(lock) {
        requireWritable()
        val current = users.value
        if (current.none { it.id == id }) return false
        setUsers(current.filterNot { it.id == id })
        persist()
        true
    }

    /**
     * Copies any template — built-in or user — into a new user template with a fresh id under
     * [name]. Returns null when [id] names no template.
     */
    fun duplicate(id: String, name: String): UserAccessTemplate? {
        requireWritable()
        val source = templates.value.firstOrNull { it.id == id } ?: return null
        return UserAccessTemplate(newId(), name, source.permission).also(::save)
    }

    /**
     * The "clear and set up again" action for a damaged store: drops the unreadable stored
     * value so writes work again. Does nothing while the stored templates read fine, so it is
     * safe for the interface to offer unconditionally on the damaged state.
     */
    fun clearDamagedTemplates() {
        synchronized(lock) {
            if (_storedTemplates.value !is AccessStorageState.Damaged) return
            storage.remove(KEY_TEMPLATES)
            _storedTemplates.value = AccessStorageState.Loaded(emptyList())
            setUsers(users.value.filter { it.id.startsWith(EXAMPLE_PREFIX) })
        }
    }

    /** Example user templates, merged in only while the mock-data switch is on; never persisted. */
    fun setExamples(show: Boolean) {
        synchronized(lock) {
            val own = users.value.filterNot { it.id.startsWith(EXAMPLE_PREFIX) }
            setUsers(if (show) own + AccessExamples.templates() else own)
        }
    }

    private fun requireWritable() {
        val stored = _storedTemplates.value
        if (stored is AccessStorageState.Damaged) {
            throw AccessStorageDamagedException("templates", stored.reason)
        }
    }

    private fun setUsers(templates: List<UserAccessTemplate>) {
        users.value = templates
        state.value = combined(templates)
    }

    private fun combined(templates: List<UserAccessTemplate>): List<AccessTemplate> =
        BuiltInAccessTemplate.entries + templates

    private fun persist() {
        val data = JSONArray()
        users.value.filterNot { it.id.startsWith(EXAMPLE_PREFIX) }
            .forEach { data.put(AccessJson.encodeTemplate(it)) }
        storage.putString(KEY_TEMPLATES, data.toString())
    }

    /**
     * Reads the saved user templates. An absent key is an empty list; a key that holds
     * anything but a JSON array of decodable entries is [AccessStorageState.Damaged] — the
     * bytes stay untouched until [clearDamagedTemplates].
     */
    private fun readTemplates(): AccessStorageState<List<UserAccessTemplate>> {
        val raw = storage.getString(KEY_TEMPLATES) ?: return AccessStorageState.Loaded(emptyList())
        val data = try {
            JSONArray(raw)
        } catch (e: JSONException) {
            return AccessStorageState.Damaged("templates is not a JSON array")
        }
        val templates = mutableListOf<UserAccessTemplate>()
        for (index in 0 until data.length()) {
            val entry = data.optJSONObject(index)
                ?: return AccessStorageState.Damaged("templates[$index] is not an object")
            templates += AccessJson.decodeTemplate(entry)
                ?: return AccessStorageState.Damaged("templates[$index] has no id")
        }
        return AccessStorageState.Loaded(templates)
    }

    private fun loadedUsers(stored: AccessStorageState<List<UserAccessTemplate>>): List<UserAccessTemplate> =
        (stored as? AccessStorageState.Loaded)?.value.orEmpty()

    companion object {
        /** The preferences file user templates persist to. */
        const val PREFERENCES_NAME = "access_templates"

        const val EXAMPLE_PREFIX = "example-"
        private const val KEY_TEMPLATES = "templates"
    }
}
