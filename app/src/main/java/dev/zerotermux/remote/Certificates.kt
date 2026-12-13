package dev.zerotermux.remote

import dev.zerotermux.access.CertificateMetadata

/**
 * What importing an uploaded certificate produced. [Success] carries everything
 * `RemoteAccessStore.importCertificate` needs: [metadata] for display and expiry checks,
 * [certificateData] — base64 of the PEM certificate chain, leaf first — for the config, and
 * [privateKeyDer] — the private key re-encoded as PKCS#8 DER — which the store seals.
 */
internal sealed interface CertificateImportResult {
    data class Success(
        val metadata: CertificateMetadata,
        val certificateData: String,
        val privateKeyDer: ByteArray,
    ) : CertificateImportResult

    /** Why the import was refused; [detail] names the algorithm or step when it helps. */
    data class Failure(val error: CertificateImportError, val detail: String? = null) : CertificateImportResult
}

/**
 * Why an uploaded certificate was refused. Each kind maps to its own wording on the
 * certificate row; nothing falls back to a generic "import failed".
 */
internal enum class CertificateImportError {
    /** Not parseable, or a required part is missing: no certificate, no key, or bad PEM. */
    Malformed,

    /** The PKCS#12 password did not open the file. */
    WrongPassword,

    /** The private key does not belong to the certificate's public key. */
    KeyMismatch,

    /** The certificate's validity window does not cover now (already lapsed). */
    Expired,

    /** The certificate is not valid yet. */
    NotYetValid,

    /** The key algorithm is recognized but not supported for serving (e.g. DSA, Ed25519). */
    UnsupportedAlgorithm,

    /** The private key is encrypted (PEM encryption or an encrypted PKCS#8 block). */
    EncryptedPrivateKey,
}
