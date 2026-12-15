package dev.zerotermux.plugins.data

import dev.zerotermux.environment.data.FakePreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginStateTest {

    private val logs = mutableListOf<String>()

    private fun store(vararg entries: Pair<String, Any>) = SharedPluginStateStore(
        FakePreferences(entries.toMap()),
        log = { _, message, _ -> logs.add(message) },
    )

    @Test
    fun absentValuesReadAsEmpty() {
        val store = store()
        assertEquals(PluginStates.Loaded(emptyMap()), store.readStates())
        assertEquals(PluginIntegrityRecords.Loaded(emptyMap()), store.readIntegrity())
        assertTrue(logs.isEmpty())
    }

    @Test
    fun statesAndIntegrityRoundTrip() {
        val store = store()
        val states = mapOf(
            "dev.example.a" to SavedPluginState(enabled = false, environments = setOf(1L, 2L)),
            "dev.example.b" to SavedPluginState(enabled = true, environments = null),
        )
        val integrity = mapOf("dev.example.a" to mapOf("1.0.0" to "abc123"))
        store.writeStates(states)
        store.writeIntegrity(integrity)
        assertEquals(PluginStates.Loaded(states), store.readStates())
        assertEquals(PluginIntegrityRecords.Loaded(integrity), store.readIntegrity())
    }

    @Test
    fun corruptStatesJsonReportsUnreadable() {
        val store = store("plugin_states" to "{not json")
        assertEquals(PluginStates.Unreadable, store.readStates())
        assertTrue(logs.isNotEmpty())
    }

    @Test
    fun corruptIntegrityJsonReportsUnreadable() {
        val store = store("plugin_integrity" to "{not json")
        assertEquals(PluginIntegrityRecords.Unreadable, store.readIntegrity())
        assertTrue(logs.isNotEmpty())
    }

    @Test
    fun nonObjectIntegrityEntryReportsUnreadable() {
        val store = store("plugin_integrity" to """{"dev.example.a": 5}""")
        assertEquals(PluginIntegrityRecords.Unreadable, store.readIntegrity())
        assertTrue(logs.isNotEmpty())
    }

    @Test
    fun nonStringIntegrityHashReportsUnreadable() {
        val store = store("plugin_integrity" to """{"dev.example.a": {"1.0.0": 42}}""")
        assertEquals(PluginIntegrityRecords.Unreadable, store.readIntegrity())
        assertTrue(logs.isNotEmpty())
    }

    @Test
    fun corruptEnabledReadsDisabled() {
        val store = store(
            "plugin_states" to """{"dev.example.a": {"enabled": 7, "env": [3]}}""",
        )
        val states = (store.readStates() as PluginStates.Loaded).states
        assertEquals(SavedPluginState(enabled = false, environments = setOf(3L)), states["dev.example.a"])
        assertTrue(logs.isNotEmpty())
    }

    @Test
    fun corruptEnvReadsEmptyScope() {
        val store = store(
            "plugin_states" to """{"dev.example.a": {"enabled": true, "env": "everywhere"}}""",
        )
        val states = (store.readStates() as PluginStates.Loaded).states
        assertEquals(SavedPluginState(enabled = true, environments = emptySet()), states["dev.example.a"])
        assertTrue(logs.isNotEmpty())
    }

    @Test
    fun nonObjectStateEntryReadsDisabledAndScopedNowhere() {
        val store = store("plugin_states" to """{"dev.example.a": "yes"}""")
        val states = (store.readStates() as PluginStates.Loaded).states
        assertEquals(SavedPluginState(enabled = false, environments = emptySet()), states["dev.example.a"])
        assertTrue(logs.isNotEmpty())
    }

    @Test
    fun enabledStringBooleansStillDecode() {
        val store = store(
            "plugin_states" to """{"dev.example.a": {"enabled": "false"}}""",
        )
        val states = (store.readStates() as PluginStates.Loaded).states
        assertEquals(false, states["dev.example.a"]?.enabled)
    }
}
