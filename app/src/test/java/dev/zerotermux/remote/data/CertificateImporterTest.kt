package dev.zerotermux.remote.data

import dev.zerotermux.remote.CertificateImportError
import dev.zerotermux.remote.CertificateImportResult
import java.security.KeyPair
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.RSAPrivateKey
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CertificateImporterTest {

    private val now = System.currentTimeMillis()
    private val importer = CertificateImporter(now = { now })

    private lateinit var rsaPair: KeyPair
    private lateinit var ecPair: KeyPair
    private lateinit var validCert: java.security.cert.X509Certificate
    private lateinit var validFrom: Date
    private lateinit var validUntil: Date

    @Before
    fun setUp() {
        rsaPair = CertificateFixtures.rsaKeyPair()
        ecPair = CertificateFixtures.ecKeyPair()
        validFrom = Date(now - 24 * 60 * 60 * 1000)
        validUntil = Date(now + 365L * 24 * 60 * 60 * 1000)
        validCert = CertificateFixtures.certificate(rsaPair, validFrom, validUntil)
    }

    private fun certPem(pair: KeyPair = rsaPair, from: Date = validFrom, until: Date = validUntil) =
        CertificateFixtures.certificatePem(CertificateFixtures.certificate(pair, from, until))

    private fun assertSuccess(result: CertificateImportResult): CertificateImportResult.Success =
        result as? CertificateImportResult.Success
            ?: throw AssertionError("expected Success, got $result")

    private fun assertFailure(result: CertificateImportResult, error: CertificateImportError) {
        val failure = result as? CertificateImportResult.Failure
            ?: throw AssertionError("expected Failure, got $result")
        assertEquals(error, failure.error)
    }

    // --- PEM, good -----------------------------------------------------------

    @Test
    fun importsPkcs8PemCombinedFile() {
        val pem = certPem() + CertificateFixtures.pkcs8Pem(rsaPair.private)
        val success = assertSuccess(importer.importPem(pem))
        assertTrue(success.certificateData.isNotBlank())
        assertTrue(success.privateKeyDer.isNotEmpty())
        assertTrue(success.metadata.fingerprint.startsWith("SHA256:"))
        assertEquals(validCert.subjectX500Principal.name, success.metadata.subject)
    }

    @Test
    fun importsSeparateCertAndKeyFiles() {
        val result = importer.importPem(certPem(), CertificateFixtures.pkcs8Pem(rsaPair.private))
        assertSuccess(result)
    }

    @Test
    fun importsRsaPkcs1Key() {
        val pem = certPem() + CertificateFixtures.pkcs1Pem(rsaPair.private as RSAPrivateKey)
        assertSuccess(importer.importPem(pem))
    }

    @Test
    fun importsEcPkcs8Key() {
        val pem = certPem(ecPair) + CertificateFixtures.pkcs8Pem(ecPair.private)
        assertSuccess(importer.importPem(pem))
    }

    @Test
    fun importsEcSec1Key() {
        val pem = certPem(ecPair) + CertificateFixtures.sec1Pem(ecPair.private as ECPrivateKey)
        val success = assertSuccess(importer.importPem(pem))
        // The wrapped PKCS#8 must parse back as an EC key for the TLS layer.
        assertEquals(
            EcPublicKey.EC_PUBLIC_KEY_OID,
            pkcs8AlgorithmOid(success.privateKeyDer),
        )
    }

    // --- PEM, refused ---------------------------------------------------------

    @Test
    fun refusesPemWithoutCertificate() {
        assertFailure(
            importer.importPem(CertificateFixtures.pkcs8Pem(rsaPair.private)),
            CertificateImportError.Malformed,
        )
    }

    @Test
    fun refusesCertificateWithoutKey() {
        assertFailure(importer.importPem(certPem()), CertificateImportError.Malformed)
    }

    @Test
    fun refusesGarbage() {
        assertFailure(importer.importPem("not a pem at all"), CertificateImportError.Malformed)
    }

    @Test
    fun refusesEncryptedPrivateKey() {
        val encrypted = """
            -----BEGIN RSA PRIVATE KEY-----
            Proc-Type: 4,ENCRYPTED
            DEK-Info: AES-128-CBC,0123456789ABCDEF0123456789ABCDEF

            ${java.util.Base64.getMimeEncoder(64, "\n".toByteArray())
                .encodeToString(ByteArray(64) { 7 })}
            -----END RSA PRIVATE KEY-----
        """.trimIndent()
        assertFailure(
            importer.importPem(certPem() + encrypted),
            CertificateImportError.EncryptedPrivateKey,
        )
    }

    @Test
    fun refusesEncryptedPkcs8Label() {
        val encrypted = CertificateFixtures.pem(
            "ENCRYPTED PRIVATE KEY",
            ByteArray(32) { 1 },
        )
        assertFailure(
            importer.importPem(certPem() + encrypted),
            CertificateImportError.EncryptedPrivateKey,
        )
    }

    @Test
    fun refusesMismatchedKey() {
        val other = CertificateFixtures.rsaKeyPair()
        val pem = certPem() + CertificateFixtures.pkcs8Pem(other.private)
        assertFailure(importer.importPem(pem), CertificateImportError.KeyMismatch)
    }

    @Test
    fun refusesExpiredCertificate() {
        val pem = certPem(
            from = Date(now - 400L * 24 * 60 * 60 * 1000),
            until = Date(now - 24 * 60 * 60 * 1000),
        ) + CertificateFixtures.pkcs8Pem(rsaPair.private)
        assertFailure(importer.importPem(pem), CertificateImportError.Expired)
    }

    @Test
    fun refusesNotYetValidCertificate() {
        val pem = certPem(
            from = Date(now + 24 * 60 * 60 * 1000),
            until = Date(now + 400L * 24 * 60 * 60 * 1000),
        ) + CertificateFixtures.pkcs8Pem(rsaPair.private)
        assertFailure(importer.importPem(pem), CertificateImportError.NotYetValid)
    }

    // --- PKCS#12 ---------------------------------------------------------------

    @Test
    fun importsPkcs12() {
        val bytes = CertificateFixtures.pkcs12(rsaPair, validCert, "s3cret")
        val success = assertSuccess(importer.importPkcs12(bytes, "s3cret"))
        assertTrue(success.privateKeyDer.isNotEmpty())
    }

    @Test
    fun refusesPkcs12WrongPassword() {
        val bytes = CertificateFixtures.pkcs12(rsaPair, validCert, "s3cret")
        assertFailure(
            importer.importPkcs12(bytes, "wrong"),
            CertificateImportError.WrongPassword,
        )
    }

    @Test
    fun refusesPkcs12Garbage() {
        assertFailure(
            importer.importPkcs12("not a p12".toByteArray(), ""),
            CertificateImportError.Malformed,
        )
    }

    @Test
    fun refusesPkcs12MismatchedKey() {
        // A bundle whose key does not match its certificate chain.
        val other = CertificateFixtures.rsaKeyPair()
        val otherCert = CertificateFixtures.certificate(other, validFrom, validUntil)
        val bytes = CertificateFixtures.pkcs12(rsaPair, otherCert, "pw")
        assertFailure(
            importer.importPkcs12(bytes, "pw"),
            CertificateImportError.KeyMismatch,
        )
    }
}
