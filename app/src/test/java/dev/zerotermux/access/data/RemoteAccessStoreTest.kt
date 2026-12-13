package dev.zerotermux.access.data

import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessStorageDamagedException
import dev.zerotermux.access.AccessStorageState
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.CertificateExpiry
import dev.zerotermux.access.CertificateMetadata
import dev.zerotermux.access.CertificateSource
import dev.zerotermux.access.DEFAULT_REMOTE_ACCESS_PORT
import dev.zerotermux.access.RemoteAccessConfig
import dev.zerotermux.access.RemoteCertificate
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RemoteAccessStoreTest {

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
    ) = RemoteAccessStore(storage, AccessSealer(sealer))

    private val day = 24 * 60 * 60 * 1000L

    private fun metadata(notAfter: Long) = CertificateMetadata(
        fingerprint = "SHA256:abc",
        subject = "CN=phone.local",
        issuer = "CN=phone.local",
        notBefore = notAfter - 365 * day,
        notAfter = notAfter,
    )

    @Test
    fun defaultsAreOffWithReadOnlyTemplate() {
        val config = newStore().config.value
        assertFalse(config.enabled)
        assertEquals(DEFAULT_REMOTE_ACCESS_PORT, config.port)
        assertEquals(
            ServicePermission.TemplateRef(BuiltInAccessTemplate.ReadOnly.id),
            config.permission,
        )
        assertEquals(CertificateSource.Generated, config.certificateSource)
        assertNull(config.certificate)
        assertTrue(config.pairedBrowsers.isEmpty())
    }

    @Test
    fun switchesAndPermissionPersist() {
        val storage = MemoryStorage()
        val store = newStore(storage)
        store.setEnabled(true)
        store.setPort(9443)
        store.setPermission(
            ServicePermission.Custom(
                permission = AccessPermission(approval = AiApproval.None, fullAccess = true),
                basedOnTemplateId = BuiltInAccessTemplate.FullAccess.id,
                basedOnName = "完全访问",
            ),
        )

        val restarted = newStore(storage)
        val config = restarted.config.value
        assertTrue(config.enabled)
        assertEquals(9443, config.port)
        val permission = config.permission as ServicePermission.Custom
        assertTrue(permission.permission.fullAccess)
        assertEquals(BuiltInAccessTemplate.FullAccess.id, permission.basedOnTemplateId)
        assertEquals("完全访问", permission.basedOnName)
    }

    @Test
    fun generatedCertificateHasNoStoredKey() {
        val store = newStore()
        store.setGeneratedCertificate(metadata(System.currentTimeMillis() + 300 * day), "Y2VydA==")
        val certificate = store.config.value.certificate as RemoteCertificate.Generated
        assertEquals(CertificateSource.Generated, store.config.value.certificateSource)
        assertEquals("Y2VydA==", certificate.data)
        assertNull(store.privateKey())
    }

    @Test
    fun switchingSourceDiscardsTheCertificate() {
        val store = newStore()
        store.setGeneratedCertificate(metadata(System.currentTimeMillis() + 300 * day), "Y2VydA==")
        store.setCertificateSource(CertificateSource.Uploaded)
        assertNull(store.config.value.certificate)
        assertEquals(CertificateSource.Uploaded, store.config.value.certificateSource)
        // Switching back also starts clean.
        store.setCertificateSource(CertificateSource.Generated)
        assertNull(store.config.value.certificate)
    }

    @Test
    fun importedCertificateSealsItsKey() {
        val storage = MemoryStorage()
        val store = newStore(storage)
        val keyBytes = "PRIVATE-KEY-MATERIAL".toByteArray()
        store.importCertificate(
            metadata(System.currentTimeMillis() + 300 * day),
            "Y2VydA==",
            keyBytes,
        )
        val certificate = store.config.value.certificate as RemoteCertificate.Uploaded
        assertEquals(CertificateSource.Uploaded, store.config.value.certificateSource)
        assertEquals(keyBytes.toList(), store.privateKey()!!.toList())
        assertTrue(storage.values.values.none { it.contains("PRIVATE-KEY-MATERIAL") })

        // The sealed key survives a restart with the same storage and sealer.
        val restarted = newStore(storage)
        assertEquals(keyBytes.toList(), restarted.privateKey()!!.toList())
    }

    @Test
    fun clearCertificateDropsTheKey() {
        val store = newStore()
        store.importCertificate(metadata(System.currentTimeMillis() + 300 * day), "Y2VydA==", "k".toByteArray())
        store.clearCertificate()
        assertNull(store.config.value.certificate)
        assertNull(store.privateKey())
    }

    @Test
    fun pairedBrowserLifecycle() {
        val store = newStore()
        val credential = "pairing-credential-123"
        val browser = store.addPairedBrowser("Chrome on Android", credential)
        assertTrue(browser.id.isNotBlank())
        assertEquals("Chrome on Android", browser.displayName)
        assertNull(browser.lastAccessAt)
        assertEquals(64, browser.credentialDigest.length)
        assertFalse(browser.credentialDigest.contains(credential))

        // Only the digest is stored: the credential itself never reaches storage.
        val storage = MemoryStorage()
        val persisted = newStore(storage)
        persisted.addPairedBrowser("Edge", credential)
        assertTrue(storage.values.values.none { it.contains(credential) })

        assertEquals(browser.id, store.pairedBrowserForCredential(credential)?.id)
        assertNull(store.pairedBrowserForCredential("wrong"))
        // A different credential for the same browser name is a different browser.
        store.recordBrowserAccess(browser.id, at = 1234L)
        assertEquals(1234L, store.config.value.pairedBrowsers.single().lastAccessAt)
        store.removePairedBrowser(browser.id)
        assertTrue(store.config.value.pairedBrowsers.isEmpty())
        store.clearPairedBrowsers()
    }

    @Test
    fun pairedBrowsersPersistAcrossRestart() {
        val storage = MemoryStorage()
        val store = newStore(storage)
        store.addPairedBrowser("Safari", "cred-a")
        val restarted = newStore(storage)
        assertEquals(1, restarted.config.value.pairedBrowsers.size)
        assertNotNull(restarted.pairedBrowserForCredential("cred-a"))
    }

    @Test
    fun keystoreSealFailureChangesNothing() {
        val store = newStore(sealer = FailingSealSealer())
        try {
            store.importCertificate(
                metadata(System.currentTimeMillis() + 300 * day),
                "Y2VydA==",
                "k".toByteArray(),
            )
            fail("expected AccessSecretException")
        } catch (expected: AccessSecretException) {
        }
        assertNull(store.config.value.certificate)
        assertNull(store.privateKey())
    }

    @Test
    fun keystoreOpenFailureSurfacesAsException() {
        val storage = MemoryStorage()
        newStore(storage).importCertificate(
            metadata(System.currentTimeMillis() + 300 * day),
            "Y2VydA==",
            "k".toByteArray(),
        )
        val broken = newStore(storage, FailingOpenSealer())
        try {
            broken.privateKey()
            fail("expected AccessSecretException")
        } catch (expected: AccessSecretException) {
        }
    }

    @Test
    fun examplesShowStatesTheRealConfigCannot() {
        val store = newStore()
        assertNull(store.exampleConfig.value)
        store.setExamples(true)
        val example = store.exampleConfig.value!!
        // An expired uploaded certificate with several paired browsers.
        assertEquals(CertificateExpiry.Expired, example.certificate!!.metadata.expiryState(System.currentTimeMillis()))
        assertTrue(example.pairedBrowsers.size >= 3)
        // The real config is untouched and nothing is persisted.
        assertFalse(store.config.value.enabled)
        store.setExamples(false)
        assertNull(store.exampleConfig.value)
    }

    @Test
    fun certificateExpiryBoundaries() {
        val now = System.currentTimeMillis()
        assertEquals(
            CertificateExpiry.ExpiringSoon,
            metadata(now + 10 * day).expiryState(now),
        )
        assertEquals(
            CertificateExpiry.Valid,
            metadata(now + 300 * day).expiryState(now),
        )
        val expired = metadata(now - day)
        assertEquals(CertificateExpiry.Expired, expired.expiryState(now))
        assertEquals(CertificateExpiry.Expired, expired.expiryState(now + day))
    }

    @Test
    fun credentialDigestIsSha256Hex() {
        val store = newStore()
        val browser = store.addPairedBrowser("b", "cred")
        val expected = MessageDigest.getInstance("SHA-256")
            .digest("cred".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertEquals(expected, browser.credentialDigest)
    }

    @Test
    fun missingKeyReadsAsLoadedDefaults() {
        val store = newStore()
        assertEquals(
            AccessStorageState.Loaded(RemoteAccessConfig()),
            store.storedConfig.value,
        )
    }

    @Test
    fun damagedJsonIsReportedAndWritesAreBlocked() {
        val storage = MemoryStorage()
        storage.putString("config", "{not json")
        val store = newStore(storage)
        assertTrue(store.storedConfig.value is AccessStorageState.Damaged)
        // The flow falls back to defaults; the damage flag is what the interface reads.
        assertEquals(RemoteAccessConfig(), store.config.value)

        for (write in listOf<() -> Unit>(
            { store.setEnabled(true) },
            { store.setPort(9443) },
            { store.setPermission(ServicePermission.TemplateRef(BuiltInAccessTemplate.Everyday.id)) },
            { store.setCertificateSource(CertificateSource.Uploaded) },
            { store.setGeneratedCertificate(metadata(System.currentTimeMillis() + 300 * day), "Y2VydA==") },
            { store.importCertificate(metadata(System.currentTimeMillis() + 300 * day), "Y2VydA==", "k".toByteArray()) },
            { store.clearCertificate() },
            { store.addPairedBrowser("Chrome", "cred") },
            { store.recordBrowserAccess("b") },
            { store.removePairedBrowser("b") },
            { store.clearPairedBrowsers() },
        )) {
            try {
                write()
                fail("expected AccessStorageDamagedException")
            } catch (expected: AccessStorageDamagedException) {
            }
        }
        assertEquals("{not json", storage.values["config"])

        store.clearDamagedConfig()
        assertEquals(AccessStorageState.Loaded(RemoteAccessConfig()), store.storedConfig.value)
        assertFalse(storage.values.containsKey("config"))
        store.setEnabled(true)
        assertTrue(store.config.value.enabled)
    }

    @Test
    fun aKeyThatIsNotBase64DamagesTheDocument() {
        val storage = MemoryStorage()
        storage.putString(
            "config",
            """{"enabled":true,"port":8443,"certSource":"uploaded","certificate":{"kind":"uploaded","fingerprint":"fp","subject":"s","issuer":"i","notBefore":1,"notAfter":2,"data":"Y2VydA==","key":"!!!not-base64!!!"},"browsers":[]}""",
        )
        val store = newStore(storage)
        assertTrue(store.storedConfig.value is AccessStorageState.Damaged)
        // The sealed key was not half-loaded.
        assertNull(store.privateKey())
        store.clearDamagedConfig()
        assertEquals(AccessStorageState.Loaded(RemoteAccessConfig()), store.storedConfig.value)
    }

    @Test
    fun anUndecodableBrowserEntryDamagesTheDocument() {
        val storage = MemoryStorage()
        storage.putString(
            "config",
            """{"enabled":true,"browsers":[{"name":"no-id"}]}""",
        )
        val store = newStore(storage)
        assertTrue(store.storedConfig.value is AccessStorageState.Damaged)
        try {
            store.addPairedBrowser("Chrome", "cred")
            fail("expected AccessStorageDamagedException")
        } catch (expected: AccessStorageDamagedException) {
        }
        assertTrue(storage.values["config"]!!.contains("no-id"))
    }

    @Test
    fun anUnknownCertificateKindDamagesTheDocument() {
        val storage = MemoryStorage()
        storage.putString(
            "config",
            """{"certificate":{"kind":"mystery","fingerprint":"fp","subject":"s","issuer":"i","notBefore":1,"notAfter":2,"data":"Y2VydA=="}}""",
        )
        val store = newStore(storage)
        assertTrue(store.storedConfig.value is AccessStorageState.Damaged)
        // Without the damage report the certificate would have read as absent.
        assertNull(store.config.value.certificate)
    }
}
