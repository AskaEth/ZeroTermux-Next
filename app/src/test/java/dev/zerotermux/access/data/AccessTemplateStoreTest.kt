package dev.zerotermux.access.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessScope
import dev.zerotermux.access.AccessStorageDamagedException
import dev.zerotermux.access.AccessStorageState
import dev.zerotermux.access.AccessZone
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.UserAccessTemplate
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.ssh.data.KeyValueStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AccessTemplateStoreTest {

    private class MemoryStorage : KeyValueStorage {
        val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    private fun newStore(storage: MemoryStorage = MemoryStorage()) =
        AccessTemplateStore(storage)

    private fun userTemplate(id: String = "t1", name: String = "mine") = UserAccessTemplate(
        id = id,
        name = name,
        permission = AccessPermission(
            zones = mapOf(AccessZone.Files to AccessLevel.Operate),
            environments = AccessScope.Selected(setOf(7L)),
            sshHosts = AccessScope.Selected(setOf("home")),
            approval = AiApproval.Every,
        ),
    )

    @Test
    fun builtInsComeFirstAndAreNeverPersisted() {
        val storage = MemoryStorage()
        val store = newStore(storage)
        assertEquals(
            BuiltInAccessTemplate.entries.toList(),
            store.templates.value.filterIsInstance<BuiltInAccessTemplate>(),
        )
        assertEquals(3, store.templates.value.size)
        // Saving a user template writes only it; built-ins are code, not data.
        store.save(userTemplate())
        assertTrue(storage.values.values.none { it.contains("builtin") })
        assertTrue(storage.values.values.any { it.contains("t1") })
    }

    @Test
    fun saveReplacesSameIdAndPersists() {
        val storage = MemoryStorage()
        val store = newStore(storage)
        store.save(userTemplate())
        store.save(userTemplate().copy(name = "renamed"))
        val users = store.templates.value.filterIsInstance<UserAccessTemplate>()
        assertEquals(1, users.size)
        assertEquals("renamed", users.single().name)

        val restarted = newStore(storage)
        assertEquals(users, restarted.templates.value.filterIsInstance<UserAccessTemplate>())
        // The full permission — zones, scopes and approval — survived the round trip.
        assertEquals(AccessScope.Selected(setOf(7L)), restarted.templates.value
            .filterIsInstance<UserAccessTemplate>().single().permission.environments)
        assertEquals(AiApproval.Every, restarted.templates.value
            .filterIsInstance<UserAccessTemplate>().single().permission.approval)
    }

    @Test
    fun renameAndDeleteTouchOnlyUserTemplates() {
        val store = newStore()
        store.save(userTemplate())
        store.rename("t1", "new-name")
        assertEquals("new-name", store.templates.value.filterIsInstance<UserAccessTemplate>().single().name)
        // Built-ins and unknown ids are left alone.
        store.rename(BuiltInAccessTemplate.ReadOnly.id, "hacked")
        store.rename("missing", "hacked")
        assertEquals(3 + 1, store.templates.value.size)

        assertFalse(store.delete(BuiltInAccessTemplate.ReadOnly.id))
        assertFalse(store.delete("missing"))
        assertTrue(store.delete("t1"))
        assertFalse(store.delete("t1"))
        assertEquals(3, store.templates.value.size)
    }

    @Test
    fun duplicateCopiesAnyTemplateUnderAFreshId() {
        val store = newStore()
        val copy = store.duplicate(BuiltInAccessTemplate.Everyday.id, "my-everyday")
        assertTrue(copy != null)
        assertNotEquals(BuiltInAccessTemplate.Everyday.id, copy!!.id)
        assertEquals("my-everyday", copy.name)
        assertEquals(BuiltInAccessTemplate.Everyday.permission, copy.permission)
        assertTrue(store.templates.value.any { it.id == copy.id })
        assertNull(store.duplicate("missing", "x"))
    }

    @Test
    fun examplesAppearOnlyWhileTheSwitchIsOnAndNeverPersist() {
        val storage = MemoryStorage()
        val store = newStore(storage)
        store.save(userTemplate())
        store.setExamples(true)
        val withExamples = store.templates.value.filterIsInstance<UserAccessTemplate>()
        assertTrue(withExamples.any { it.id.startsWith(AccessTemplateStore.EXAMPLE_PREFIX) })
        assertEquals(2, withExamples.size)

        store.setExamples(false)
        assertEquals(listOf("t1"), store.templates.value.filterIsInstance<UserAccessTemplate>().map { it.id })
        // A restarted store on the same storage never sees the examples.
        assertTrue(newStore(storage).templates.value.none {
            it.id.startsWith(AccessTemplateStore.EXAMPLE_PREFIX)
        })
        // Even saving while examples are on does not write them.
        store.setExamples(true)
        store.save(userTemplate(id = "t2"))
        store.setExamples(false)
        assertTrue(storage.values.values.none { it.contains(AccessTemplateStore.EXAMPLE_PREFIX) })
    }

    @Test
    fun missingKeyReadsAsLoadedEmpty() {
        val store = newStore()
        assertEquals(
            AccessStorageState.Loaded(emptyList<UserAccessTemplate>()),
            store.storedTemplates.value,
        )
        assertEquals(3, store.templates.value.size)
        store.save(userTemplate())
        assertTrue(store.storedTemplates.value is AccessStorageState.Loaded)
    }

    @Test
    fun damagedJsonIsReportedAndWritesAreBlocked() {
        val storage = MemoryStorage()
        storage.putString("templates", "{not json")
        val store = newStore(storage)
        // Damage is observable; the flow still shows the built-ins only.
        val stored = store.storedTemplates.value
        assertTrue(stored is AccessStorageState.Damaged)
        assertEquals(3, store.templates.value.size)
        assertTrue(store.templates.value.all { it is BuiltInAccessTemplate })

        // Every write throws and the damaged bytes stay untouched.
        for (write in listOf<() -> Unit>(
            { store.save(userTemplate()) },
            { store.rename("t1", "x") },
            { store.delete("t1") },
            { store.duplicate(BuiltInAccessTemplate.Everyday.id, "copy") },
        )) {
            try {
                write()
                fail("expected AccessStorageDamagedException")
            } catch (expected: AccessStorageDamagedException) {
            }
        }
        assertEquals("{not json", storage.values["templates"])

        // The explicit clear drops the damaged bytes and the store works again.
        store.clearDamagedTemplates()
        assertEquals(AccessStorageState.Loaded(emptyList<UserAccessTemplate>()), store.storedTemplates.value)
        assertFalse(storage.values.containsKey("templates"))
        store.save(userTemplate())
        assertEquals(listOf("t1"), store.templates.value.filterIsInstance<UserAccessTemplate>().map { it.id })
    }

    @Test
    fun aSingleUndecodableEntryDamagesTheWholeDocument() {
        val storage = MemoryStorage()
        // One entry misses its id; the rest are fine — the document is still damaged.
        storage.putString(
            "templates",
            """[{"name":"ok","permission":{}},{"id":"t1","name":"mine","permission":{}}]""",
        )
        val store = newStore(storage)
        assertTrue(store.storedTemplates.value is AccessStorageState.Damaged)
        try {
            store.save(userTemplate())
            fail("expected AccessStorageDamagedException")
        } catch (expected: AccessStorageDamagedException) {
        }
        assertTrue(storage.values["templates"]!!.contains("\"name\":\"ok\""))
    }

    @Test
    fun clearDamagedTemplatesIsANoOpWhileLoaded() {
        val storage = MemoryStorage()
        val store = newStore(storage)
        store.save(userTemplate())
        store.clearDamagedTemplates()
        assertEquals(listOf("t1"), store.templates.value.filterIsInstance<UserAccessTemplate>().map { it.id })
        assertTrue(storage.values["templates"]!!.contains("t1"))
    }
}
