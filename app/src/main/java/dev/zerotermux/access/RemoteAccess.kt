package dev.zerotermux.access

/**
 * The single remote web access entry: browsers connect over HTTPS only, each paired once on
 * the phone. Everything here is local configuration — it never syncs, because the pairing
 * credentials and the private key must not leave the device.
 */
internal data class RemoteAccessConfig(
    val enabled: Boolean = false,
    val port: Int = DEFAULT_REMOTE_ACCESS_PORT,
    val permission: ServicePermission = ServicePermission.TemplateRef(BuiltInAccessTemplate.ReadOnly.id),
    /** Which certificate source the person picked; the certificate itself may still be absent. */
    val certificateSource: CertificateSource = CertificateSource.Generated,
    /** The certificate in use, once generated or imported; null before either happened. */
    val certificate: RemoteCertificate? = null,
    val pairedBrowsers: List<PairedBrowser> = emptyList(),
)

/** Where the remote access certificate and its private key come from. */
internal enum class CertificateSource {
    /**
     * A self-signed certificate generated on the device; its key is a software keypair
     * sealed at rest, since platform TLS cannot sign with non-exportable Keystore keys.
     */
    Generated,
    /** A certificate and private key the person imported from files. */
    Uploaded,
}

/**
 * What the certificate is, for display and expiry checks. [fingerprint] is the SHA-256
 * fingerprint people compare during pairing; [subject] and [issuer] are the certificate's
 * distinguished names as text; [notBefore] and [notAfter] are epoch millis.
 */
internal data class CertificateMetadata(
    val fingerprint: String,
    val subject: String,
    val issuer: String,
    val notBefore: Long,
    val notAfter: Long,
) {
    /** How the certificate stands at [now]; the interface colors [CertificateExpiry.Expired] and [CertificateExpiry.ExpiringSoon] as errors. */
    fun expiryState(now: Long): CertificateExpiry = when {
        now >= notAfter -> CertificateExpiry.Expired
        notAfter - now <= EXPIRING_SOON_MS -> CertificateExpiry.ExpiringSoon
        else -> CertificateExpiry.Valid
    }

    private companion object {
        /** Certificates inside this window of expiry are flagged before they actually lapse. */
        const val EXPIRING_SOON_MS = 30L * 24 * 60 * 60 * 1000
    }
}

internal enum class CertificateExpiry { Valid, ExpiringSoon, Expired }

/**
 * The certificate the remote access serves, in the form [RemoteAccessConfig.certificateSource]
 * implies. [data] is the certificate itself, base64-encoded, kept so the TLS layer can serve it
 * without asking for the file again. The private key is not here: for [Generated] it is a
 * non-exportable Keystore key the TLS layer will create under a fixed alias, and for [Uploaded]
 * it is sealed by `access/data/RemoteAccessStore` like SSH private-key material.
 */
internal sealed interface RemoteCertificate {
    val metadata: CertificateMetadata
    val data: String

    data class Generated(
        override val metadata: CertificateMetadata,
        override val data: String,
    ) : RemoteCertificate

    data class Uploaded(
        override val metadata: CertificateMetadata,
        override val data: String,
    ) : RemoteCertificate
}

/**
 * A browser that completed pairing on the phone. [credentialDigest] is the SHA-256 of the
 * credential the pairing issued — the credential itself is never stored, so a copied store
 * cannot impersonate the browser. [lastAccessAt] is the most recent authenticated request.
 */
internal data class PairedBrowser(
    val id: String,
    val displayName: String,
    val pairedAt: Long,
    val lastAccessAt: Long? = null,
    val credentialDigest: String,
)

/** The port remote access listens on when the person has not chosen one; HTTPS on the local network. */
internal const val DEFAULT_REMOTE_ACCESS_PORT = 8443
