package dev.zerotermux.environment.data

import dev.zerotermux.environment.ROOTFS_RUNTIMES
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import org.json.JSONArray
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeProfileStoreTest {

    @Test
    fun missingPreferencesIsNotUnreadable() {
        val store = storeOver(FakePreferences(emptyMap()))
        assertFalse(store.storedProfilesUnreadable.value)
        assertTrue(store.profiles.value.isNotEmpty())
    }

    @Test
    fun unreadablePreferencesAreFlaggedAndKeptOnSave() {
        val prefs = FakePreferences(mapOf("profiles" to "{not-json"))
        val store = storeOver(prefs)

        assertTrue(store.storedProfilesUnreadable.value)
        store.save(RuntimeProfile("custom-1", RuntimeKind.PRoot, name = "Custom"))
        assertEquals("{not-json", prefs.getString("profiles", null))
    }

    @Test(expected = JSONException::class)
    fun importJsonThrowsOnMalformedArray() {
        storeOver(FakePreferences(emptyMap())).importJson("{bad")
    }

    @Test
    fun unreadableStoreIgnoresSaveAndDelete() {
        val prefs = FakePreferences(mapOf("profiles" to "{not-json"))
        val store = storeOver(prefs)
        val before = store.profiles.value

        store.save(RuntimeProfile("custom-1", RuntimeKind.PRoot, name = "Custom"))
        store.delete("custom-1")

        assertEquals(before, store.profiles.value)
        assertEquals("{not-json", prefs.getString("profiles", null))
    }

    @Test(expected = IllegalStateException::class)
    fun unreadableStoreRefusesExport() {
        storeOver(FakePreferences(mapOf("profiles" to "{not-json"))).exportJson()
    }

    @Test
    fun importClearsUnreadableFlagAndWritesSyncedProfiles() {
        val prefs = FakePreferences(mapOf("profiles" to "{not-json"))
        val store = storeOver(prefs)

        store.importJson("[]")

        assertFalse(store.storedProfilesUnreadable.value)
        val written = requireNotNull(prefs.getString("profiles", null))
        assertNotEquals("{not-json", written)
        assertEquals(ROOTFS_RUNTIMES.size, JSONArray(written).length())

        store.save(RuntimeProfile("custom-1", RuntimeKind.PRoot, name = "Custom"))
        assertTrue(requireNotNull(prefs.getString("profiles", null)).contains("custom-1"))
    }

    private fun storeOver(prefs: FakePreferences) = RuntimeProfileStore(prefs)
}
