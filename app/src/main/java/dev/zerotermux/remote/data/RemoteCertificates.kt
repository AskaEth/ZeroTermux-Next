package dev.zerotermux.remote.data

import dev.zerotermux.access.RemoteCertificate
import dev.zerotermux.access.data.RemoteAccessStore
import dev.zerotermux.remote.CertificateImportResult
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyPair
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date

/**
 * The certificate side of remote access, on top of `RemoteAccessStore`: self-signed
 * generation through [RemoteKeyPairSource] (AndroidKeystore in production) and PEM/PKCS#12
 * import through [CertificateImporter]. Both paths end in the store — a successful import
 * seals its private key there, a generated certificate keeps its key in the Keystore under
 * [GENERATED_KEY_ALIAS] and stores only metadata plus PEM here.
 */
internal class RemoteCertificates(
    private val store: RemoteAccessStore,
    private val keyPairs: RemoteKeyPairSource,
    private val now: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    private val importer = CertificateImporter(now)

    /**
     * Issues a fresh self-signed certificate — new Keystore keypair included — and stores it.
     * [ipAddresses] and [dnsNames] become the certificate's subject alternative names, the
     * addresses a browser may type; pass the device's LAN addresses. Regenerating replaces
     * the keypair, so paired browsers keep working (pairing is credential-based) but must
     * re-trust the new certificate fingerprint.
     */
    fun generateSelfSigned(
        commonName: String = DEFAULT_COMMON_NAME,
        ipAddresses: List<InetAddress> = emptyList(),
        dnsNames: List<String> = emptyList(),
    ): RemoteCertificate.Generated {
        val publicKey = keyPairs.generateKeyPair()
        val privateKey = keyPairs.privateKey()
            ?: throw IllegalStateException("the keystore lost the just-generated key")
        val der = SelfSignedCertificate.generate(
            keyPair = KeyPair(publicKey, privateKey),
            commonName = commonName,
            ipAddresses = ipAddresses,
            dnsNames = dnsNames,
            notBefore = Date(now() - NOT_BEFORE_SKEW_MS),
            notAfter = Date(now() + VALIDITY_MS),
            // A fixed top bit keeps the serial positive and well inside 159 bits.
            serial = BigInteger(127, random).setBit(126),
        )
        val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        val metadata = CertificateCodec.metadata(certificate)
        val data = CertificateCodec.pemData(listOf(certificate))
        store.setGeneratedCertificate(metadata, data)
        return RemoteCertificate.Generated(metadata, data)
    }

    /**
     * Imports a PEM certificate bundle; on success the certificate and sealed key land in the
     * store. See [CertificateImporter.importPem] for the accepted shapes.
     */
    fun importPem(certificateText: String, keyText: String? = null): CertificateImportResult {
        val result = importer.importPem(certificateText, keyText)
        if (result is CertificateImportResult.Success) {
            store.importCertificate(result.metadata, result.certificateData, result.privateKeyDer)
        }
        return result
    }

    /** Imports a PKCS#12 bundle; same store contract as [importPem]. */
    fun importPkcs12(bytes: ByteArray, password: String): CertificateImportResult {
        val result = importer.importPkcs12(bytes, password)
        if (result is CertificateImportResult.Success) {
            store.importCertificate(result.metadata, result.certificateData, result.privateKeyDer)
        }
        return result
    }

    private companion object {
        const val DEFAULT_COMMON_NAME = "ZeroTermux Next"

        /** Backdating covers phones whose clock runs ahead of the browser's. */
        const val NOT_BEFORE_SKEW_MS = 24L * 60 * 60 * 1000

        /** Two years: long enough to be forgettable, short enough to rotate deliberately. */
        const val VALIDITY_MS = 730L * 24 * 60 * 60 * 1000
    }
}
