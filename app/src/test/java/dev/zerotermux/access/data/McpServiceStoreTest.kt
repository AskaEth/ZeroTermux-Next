package dev.zerotermux.access.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessStorageDamagedException
import dev.zerotermux.access.AccessStorageState
import dev.zerotermux.access.AccessTokenStatus
import dev.zerotermux.access.AccessZone
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.McpService
import dev.zerotermux.access.McpSettings
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class McpServiceStoreTest {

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

    /** Reverses the bytes so a stored value is visibly not the secret it seals. */
    private class ReversingSealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.reversedArray()
        override fun open(sealed: ByteArray): ByteArray = sealed.reversedArray()
    }

    private class FailingSealSealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray =
            throw IllegalStateException("keystore unavailable")
        override fun open(sealed: ByteArray): ByteArray = sealed.copyOf()
    }

    private class FailingOpenSealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
        override fun open(sealed: ByteArray): ByteArray =
            throw IllegalStateException("keystore key lost")
    }

    private fun newStore(
        storage: MemoryStorage = MemoryStorage(),
        sealer: PrivateKeySealer = ReversingSealer(),
    ) = McpServiceStore(storage, AccessSealer(sealer))

    private val everyday = ServicePermission.TemplateRef(BuiltInAccessTemplate.Everyday.id)

    @Test
    fun addServiceGeneratesIdSegmentAndToken() {
        val store = newStore()
        val service = store.addService("claude", everyday)
        assertEquals("claude", service.name)
        assertEquals(everyday, service.permission)
        assertFalse(service.disabled)
        assertTrue(service.id.isNotBlank())
        assertTrue(service.pathSegment.isNotBlank())

        assertEquals(listOf(service), store.services.value)
        assertEquals(service, store.service(service.id))
        assertEquals(service, store.serviceByPathSegment(service.pathSegment))
        assertEquals(AccessTokenStatus.Set, store.tokenStatus(service.id))
        assertNotNull(store.accessToken(service.id))

        // A second service gets its own segment and token.
        val other = store.addService("codex", everyday)
        assertNotEquals(service.id, other.id)
        assertNotEquals(service.pathSegment, other.pathSegment)
        assertNotEquals(store.accessToken(service.id), store.accessToken(other.id))
    }

    @Test
    fun tokenIsSealedNotStoredInPlaintext() {
        val storage = MemoryStorage()
        val store = newStore(storage)
        val service = store.addService("claude", everyday)
        val token = store.accessToken(service.id)!!
        assertTrue(storage.values.values.none { it.contains(token) })
    }

    @Test
    fun updateServiceKeepsIdAndPathSegment() {
        val store = newStore()
        val service = store.addService("claude", everyday)
        val updated = service.copy(
            name = "claude-web",
            permission = ServicePermission.TemplateRef(BuiltInAccessTemplate.ReadOnly.id),
            disabled = true,
            // A caller cannot move the address clients already hold.
            pathSegment = "other-segment",
        )
        assertTrue(store.updateService(updated))
        val stored = store.service(service.id)!!
        assertEquals(service.id, stored.id)
        assertEquals(service.pathSegment, stored.pathSegment)
        assertEquals("claude-web", stored.name)
        assertEquals(BuiltInAccessTemplate.ReadOnly.id, (stored.permission as ServicePermission.TemplateRef).templateId)
        assertTrue(stored.disabled)
        assertNull(store.serviceByPathSegment("other-segment"))
        assertFalse(store.updateService(service.copy(id = "missing")))
    }

    @Test
    fun removeServiceDropsItAndItsToken() {
        val store = newStore()
        val service = store.addService("claude", everyday)
        store.removeService(service.id)
        assertTrue(store.services.value.isEmpty())
        assertNull(store.service(service.id))
        assertNull(store.serviceByPathSegment(service.pathSegment))
        assertEquals(AccessTokenStatus.None, store.tokenStatus(service.id))
        assertNull(store.accessToken(service.id))
    }

    @Test
    fun regenerateTokenReplacesTheOldOne() {
        val store = newStore()
        val service = store.addService("claude", everyday)
        val oldToken = store.accessToken(service.id)!!
        val newToken = store.regenerateToken(service.id)
        assertNotNull(newToken)
        assertNotEquals(oldToken, newToken)
        assertEquals(newToken, store.accessToken(service.id))
        assertEquals(AccessTokenStatus.Set, store.tokenStatus(service.id))
        // Unknown ids cannot mint a token.
        assertNull(store.regenerateToken("missing"))
    }

    @Test
    fun settingsRoundTripThroughStorage() {
        val storage = MemoryStorage()
        val store = newStore(storage)
        store.setEnabled(true)
        store.setPort(9090)
        assertTrue(store.settings.value.enabled)
        assertEquals(9090, store.settings.value.port)

        val restarted = newStore(storage)
        assertTrue(restarted.settings.value.enabled)
        assertEquals(9090, restarted.settings.value.port)
    }

    @Test(expected = IllegalArgumentException::class)
    fun portZeroIsRejected() {
        newStore().setPort(0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun portAboveRangeIsRejected() {
        newStore().setPort(65536)
    }

    @Test
    fun servicesAndTokensSurviveARestart() {
        val storage = MemoryStorage()
        val sealer = ReversingSealer()
        val first = newStore(storage, sealer)
        val service = first.addService("claude", everyday)
        first.setEnabled(true)

        val second = newStore(storage, sealer)
        assertEquals(listOf(service), second.services.value)
        assertEquals(first.accessToken(service.id), second.accessToken(service.id))
        assertEquals(AccessTokenStatus.Set, second.tokenStatus(service.id))
        assertTrue(second.settings.value.enabled)
    }

    @Test
    fun examplesProvideSeveralServicesAndNeverPersist() {
        val storage = MemoryStorage()
        val store = newStore(storage)
        store.setExamples(true)
        val examples = store.services.value.filter { it.id.startsWith(McpServiceStore.EXAMPLE_PREFIX) }
        // Several services, including a disabled one, a template reference and a full-access copy.
        assertTrue(examples.size >= 3)
        assertTrue(examples.any { it.disabled })
        assertTrue(examples.any { it.permission is ServicePermission.TemplateRef })
        assertTrue(examples.any {
            (it.permission as? ServicePermission.Custom)?.permission?.fullAccess == true
        })
        examples.forEach { assertEquals(AccessTokenStatus.Set, store.tokenStatus(it.id)) }

        store.setExamples(false)
        assertTrue(store.services.value.none { it.id.startsWith(McpServiceStore.EXAMPLE_PREFIX) })
        examples.forEach { assertEquals(AccessTokenStatus.None, store.tokenStatus(it.id)) }
        assertTrue(storage.values.values.none { it.contains(McpServiceStore.EXAMPLE_PREFIX) })
    }

    @Test
    fun keystoreSealFailureAddsNothing() {
        val store = newStore(sealer = FailingSealSealer())
        try {
            store.addService("claude", everyday)
            fail("expected AccessSecretException")
        } catch (expected: AccessSecretException) {
        }
        assertTrue(store.services.value.isEmpty())
    }

    @Test
    fun keystoreOpenFailureIsUnreadableNotAbsent() {
        val storage = MemoryStorage()
        val good = newStore(storage)
        val service = good.addService("claude", everyday)
        // Same stored data, but the Keystore can no longer open it.
        val broken = newStore(storage, FailingOpenSealer())
        assertEquals(AccessTokenStatus.Unreadable, broken.tokenStatus(service.id))
        try {
            broken.accessToken(service.id)
            fail("expected AccessSecretException")
        } catch (expected: AccessSecretException) {
        }
        // The failure must not look like "no token": regenerating still works.
        assertNotNull(broken.regenerateToken(service.id))
    }

    @Test
    fun missingKeysReadAsLoadedDefaults() {
        val store = newStore()
        assertEquals(
            AccessStorageState.Loaded(emptyList<McpService>()),
            store.storedServices.value,
        )
        assertEquals(AccessStorageState.Loaded(McpSettings()), store.storedSettings.value)
        assertTrue(store.services.value.isEmpty())
        assertEquals(McpSettings(), store.settings.value)
    }

    @Test
    fun damagedServicesJsonIsReportedAndWritesAreBlocked() {
        val storage = MemoryStorage()
        storage.putString("services", "{not json")
        val store = newStore(storage)
        assertTrue(store.storedServices.value is AccessStorageState.Damaged)
        assertTrue(store.services.value.isEmpty())
        // The settings document is independent and stays loaded.
        assertTrue(store.storedSettings.value is AccessStorageState.Loaded)

        for (write in listOf<() -> Unit>(
            { store.addService("claude", everyday) },
            { store.updateService(McpService("s", "n", "seg", everyday)) },
            { store.removeService("s") },
            { store.regenerateToken("s") },
        )) {
            try {
                write()
                fail("expected AccessStorageDamagedException")
            } catch (expected: AccessStorageDamagedException) {
            }
        }
        assertEquals("{not json", storage.values["services"])

        // Clearing restores the service list without touching settings.
        store.clearDamagedServices()
        assertEquals(AccessStorageState.Loaded(emptyList<McpService>()), store.storedServices.value)
        assertFalse(storage.values.containsKey("services"))
        val service = store.addService("claude", everyday)
        assertEquals(service, store.service(service.id))
    }

    @Test
    fun damagedSettingsJsonIsReportedAndWritesAreBlocked() {
        val storage = MemoryStorage()
        storage.putString("settings", "{not json")
        val store = newStore(storage)
        assertTrue(store.storedSettings.value is AccessStorageState.Damaged)
        assertEquals(McpSettings(), store.settings.value)
        // Services stay writable: the two documents are tracked separately.
        assertTrue(store.storedServices.value is AccessStorageState.Loaded)
        store.addService("claude", everyday)

        for (write in listOf<() -> Unit>(
            { store.setEnabled(true) },
            { store.setPort(9090) },
        )) {
            try {
                write()
                fail("expected AccessStorageDamagedException")
            } catch (expected: AccessStorageDamagedException) {
            }
        }
        assertEquals("{not json", storage.values["settings"])

        store.clearDamagedSettings()
        assertEquals(AccessStorageState.Loaded(McpSettings()), store.storedSettings.value)
        store.setEnabled(true)
        assertTrue(store.settings.value.enabled)
        // The service written while settings were damaged survived the clear.
        assertEquals(1, store.services.value.size)
    }

    @Test
    fun aSingleUndecodableServiceEntryDamagesTheDocument() {
        val storage = MemoryStorage()
        storage.putString(
            "services",
            """[{"id":"s1","name":"ok","pathSegment":"seg-ok","permission":{"kind":"template","templateId":"builtin-everyday"}},"not-an-object"]""",
        )
        val store = newStore(storage)
        assertTrue(store.storedServices.value is AccessStorageState.Damaged)
        try {
            store.addService("claude", everyday)
            fail("expected AccessStorageDamagedException")
        } catch (expected: AccessStorageDamagedException) {
        }
        assertTrue(storage.values["services"]!!.contains("seg-ok"))
    }

    @Test
    fun aTokenThatIsNotBase64DamagesTheDocument() {
        val storage = MemoryStorage()
        storage.putString(
            "services",
            """[{"id":"s1","name":"claude","pathSegment":"seg","permission":{"kind":"template","templateId":"builtin-everyday"},"token":"!!!not-base64!!!"}]""",
        )
        val store = newStore(storage)
        assertTrue(store.storedServices.value is AccessStorageState.Damaged)
        assertTrue(store.services.value.isEmpty())
        // The token was not half-loaded: nothing answers for the undecodable service.
        assertEquals(AccessTokenStatus.None, store.tokenStatus("s1"))
        assertNull(store.accessToken("s1"))
        store.clearDamagedServices()
        assertTrue(store.addService("claude", everyday).id.isNotBlank())
    }
}
