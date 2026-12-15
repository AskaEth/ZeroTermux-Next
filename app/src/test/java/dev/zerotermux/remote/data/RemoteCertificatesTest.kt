package dev.zerotermux.remote.data

import dev.zerotermux.access.CertificateSource
import dev.zerotermux.access.RemoteCertificate
import dev.zerotermux.access.data.AccessSealer
import dev.zerotermux.access.data.RemoteAccessStore
import dev.zerotermux.remote.CertificateImportResult
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteCertificatesTest {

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

    /** Seals fine, then "loses" the Keystore entry — every open fails. */
    private class FailingOpenSealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
        override fun open(sealed: ByteArray): ByteArray =
            throw IllegalStateException("keystore key lost")
    }

    private fun newStore(
        storage: MemoryStorage = MemoryStorage(),
        sealer: PrivateKeySealer = ReversingSealer(),
    ) = RemoteAccessStore(storage, AccessSealer(sealer))

    private fun newCertificates(store: RemoteAccessStore) =
        RemoteCertificates(store, now = { FIXED_NOW })

    @Test
    fun generatesSelfSignedCertificateIntoStore() {
        val store = newStore()
        val certificates = newCertificates(store)

        val certificate = certificates.generateSelfSigned(
            ipAddresses = listOf(java.net.InetAddress.getByName("192.168.1.20")),
            dnsNames = listOf("phone.local"),
        )

        assertTrue(certificate is RemoteCertificate.Generated)
        val config = store.config.value
        assertEquals(CertificateSource.Generated, config.certificateSource)
        assertEquals(certificate.metadata, config.certificate!!.metadata)
        // The metadata describes a parseable certificate with SANs and a sane window.
        val parsed = CertificateCodec.chain(certificate.data).single()
        assertEquals(certificate.metadata.fingerprint, CertificateCodec.metadata(parsed).fingerprint)
        assertTrue(certificate.metadata.notBefore <= FIXED_NOW)
        assertTrue(certificate.metadata.notAfter > FIXED_NOW)
        // The generated keypair is sealed into the store like an imported key, and the
        // sealed private key is the one the certificate was signed with.
        val privateKey = store.privateKey() ?: error("generated certificate stored no key")
        val rsaPrivate = KeyFactory.getInstance("RSA")
            .generatePrivate(PKCS8EncodedKeySpec(privateKey)) as RSAPrivateCrtKey
        val rsaPublic = KeyFactory.getInstance("RSA")
            .generatePublic(
                RSAPublicKeySpec(rsaPrivate.modulus, rsaPrivate.publicExponent),
            )
        parsed.verify(rsaPublic)
        // SANs made it into the certificate: [type, value] pairs, 7 = iPAddress, 2 = dNSName.
        val sans = parsed.subjectAlternativeNames
        assertNotNull(sans)
        assertTrue(sans.any { it.size == 2 && it[0] == 7 && it[1] == "192.168.1.20" })
        assertTrue(sans.any { it.size == 2 && it[0] == 2 && it[1] == "phone.local" })
    }

    @Test
    fun tlsMaterialServesGeneratedCertificate() {
        val store = newStore()
        newCertificates(store).generateSelfSigned()

        val manager = RemoteTls.keyManager(store)
        assertNotNull(manager)
        manager!!
        assertNotNull(
            manager.chooseServerAlias(
                "RSA",
                emptyArray<java.security.Principal>(),
                null,
            ),
        )
        // Conscrypt passes null issuers when the client sends no CA list; the
        // alias must still resolve — a non-null parameter crashes the handshake.
        assertNotNull(manager.chooseServerAlias("RSA", null, null))
        // An algorithm the RSA key cannot serve declines instead of being picked.
        assertNull(manager.chooseServerAlias("EC", null, null))
        assertTrue(manager.getServerAliases("RSA", null).isNotEmpty())
        assertTrue(manager.getServerAliases("EC", null).isEmpty())
        assertNotNull(manager.getCertificateChain("remote"))
        assertNotNull(manager.getPrivateKey("remote"))
        assertNotNull(RemoteTls.sslContext(store))
    }

    @Test
    fun tlsMaterialIsNullWithoutCertificate() {
        val store = newStore()
        assertNull(RemoteTls.keyManager(store))
        assertNull(RemoteTls.sslContext(store))
    }

    @Test
    fun tlsMaterialIsNullWhenSealedKeyCannotBeOpened() {
        val store = newStore(sealer = FailingOpenSealer())
        newCertificates(store).generateSelfSigned()
        // The certificate survives but its key does not: the same "no usable
        // certificate" state as none configured, which the listener reports.
        assertNull(RemoteTls.keyManager(store))
        assertNull(RemoteTls.sslContext(store))
    }

    @Test
    fun regeneratingReplacesSealedPrivateKey() {
        val store = newStore()
        val certificates = newCertificates(store)
        certificates.generateSelfSigned()
        val firstKeyBytes = store.privateKey() ?: error("first generation stored no key")
        val firstRsa = KeyFactory.getInstance("RSA")
            .generatePrivate(PKCS8EncodedKeySpec(firstKeyBytes)) as RSAPrivateCrtKey
        val firstPublic = KeyFactory.getInstance("RSA")
            .generatePublic(RSAPublicKeySpec(firstRsa.modulus, firstRsa.publicExponent))

        val second = certificates.generateSelfSigned()
        val secondKeyBytes = store.privateKey() ?: error("second generation stored no key")
        assertTrue(!firstKeyBytes.contentEquals(secondKeyBytes))

        val secondRsa = KeyFactory.getInstance("RSA")
            .generatePrivate(PKCS8EncodedKeySpec(secondKeyBytes)) as RSAPrivateCrtKey
        val secondPublic = KeyFactory.getInstance("RSA")
            .generatePublic(RSAPublicKeySpec(secondRsa.modulus, secondRsa.publicExponent))
        val parsedSecond = CertificateCodec.chain(second.data).single()
        parsedSecond.verify(secondPublic)
        var verifiedWithOldKey = false
        try {
            parsedSecond.verify(firstPublic)
            verifiedWithOldKey = true
        } catch (_: GeneralSecurityException) {
        }
        assertTrue(!verifiedWithOldKey)
        assertNotNull(RemoteTls.sslContext(store))
    }

    @Test
    fun importedPemCertificateServesTls() {
        val store = newStore()
        val certificates = newCertificates(store)
        val pair = CertificateFixtures.rsaKeyPair()
        val cert = CertificateFixtures.certificate(
            pair,
            Date(FIXED_NOW - 1000),
            Date(FIXED_NOW + 100_000_000),
        )
        val pem = CertificateFixtures.certificatePem(cert) +
            CertificateFixtures.pkcs8Pem(pair.private)

        val result = certificates.importPem(pem)
        assertTrue(result is CertificateImportResult.Success)

        val config = store.config.value
        assertEquals(CertificateSource.Uploaded, config.certificateSource)
        assertTrue(config.certificate is RemoteCertificate.Uploaded)
        // The sealed key round-trips and the TLS layer can use it.
        assertNotNull(store.privateKey())
        assertNotNull(RemoteTls.keyManager(store))
        assertNotNull(RemoteTls.sslContext(store))
    }

    @Test
    fun failedImportChangesNothing() {
        val store = newStore()
        val certificates = newCertificates(store)
        certificates.importPem("garbage")
        assertNull(store.config.value.certificate)
        assertNull(store.privateKey())
    }

    private companion object {
        const val FIXED_NOW = 1_760_000_000_000L
    }
}
