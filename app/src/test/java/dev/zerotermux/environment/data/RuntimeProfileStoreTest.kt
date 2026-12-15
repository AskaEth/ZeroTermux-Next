package dev.zerotermux.environment.data

import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeProfileStoreTest {

    @Test
    fun missingPreferencesIsNotDamaged() {
        val store = RuntimeProfileStore(FakePreferences(emptyMap()))
        assertFalse(store.damaged.value)
        assertTrue(store.profiles.value.isNotEmpty())
    }

    @Test
    fun damagedPreferencesMarksDamagedAndPreservesRawBytesOnSave() {
        val prefs = FakePreferences(mapOf("profiles" to "{not-json"))
        val store = RuntimeProfileStore(prefs)

        assertTrue(store.damaged.value)
        store.save(RuntimeProfile("custom-1", RuntimeKind.PROOT, name = "Custom"))
        assertEquals("{not-json", prefs.getString("profiles", null))

        store.resetDamaged()
        assertFalse(store.damaged.value)
        assertTrue(prefs.getString("profiles", "")!!.contains("custom-1"))
    }

    @Test(expected = JSONException::class)
    fun importJsonThrowsOnMalformedArray() {
        val store = RuntimeProfileStore(FakePreferences(emptyMap()))
        store.importJson("{bad")
    }
}
