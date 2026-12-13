package dev.zerotermux.remote.data

import dev.zerotermux.access.CertificateMetadata
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Base64

/**
 * Certificate helpers shared by the generated-cert source and the importer: the SHA-256
 * fingerprint people compare against the browser's certificate page, the metadata the
 * remote access config stores, and PEM encoding for `RemoteCertificate.data`.
 */
internal object CertificateCodec {

    /**
     * `SHA256:` plus the fingerprint as colon-separated uppercase hex pairs — the format
     * browsers print on their certificate warning pages, which is what the pairing dialog
     * asks people to compare against.
     */
    fun fingerprint(certificate: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        return "SHA256:" + digest.joinToString(":") { "%02X".format(it) }
    }

    /** Display metadata for [certificate]: RFC 2253 names, validity as epoch millis. */
    fun metadata(certificate: X509Certificate): CertificateMetadata = CertificateMetadata(
        fingerprint = fingerprint(certificate),
        subject = certificate.subjectX500Principal.name,
        issuer = certificate.issuerX500Principal.name,
        notBefore = certificate.notBefore.time,
        notAfter = certificate.notAfter.time,
    )

    /**
     * The base64 text `RemoteCertificate.data` stores: PEM blocks for the whole chain,
     * leaf first, UTF-8 encoded then base64'd.
     */
    fun pemData(chain: List<X509Certificate>): String {
        val pem = chain.joinToString("") { certificate ->
            buildString {
                append("-----BEGIN CERTIFICATE-----\n")
                append(Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(certificate.encoded))
                append("\n-----END CERTIFICATE-----\n")
            }
        }
        return Base64.getEncoder().encodeToString(pem.toByteArray(Charsets.UTF_8))
    }

    /** Inverse of [pemData]: the PEM text back out of the stored base64. */
    fun pemText(data: String): String =
        String(Base64.getDecoder().decode(data), Charsets.UTF_8)

    /**
     * The certificate chain inside [data] — base64 PEM, leaf first — parsed back for the
     * TLS layer; throws [java.security.cert.CertificateException] on bad content.
     */
    fun chain(data: String): List<X509Certificate> {
        val factory = java.security.cert.CertificateFactory.getInstance("X.509")
        return factory.generateCertificates(
            pemText(data).byteInputStream(),
        ).map { it as X509Certificate }
    }
}
