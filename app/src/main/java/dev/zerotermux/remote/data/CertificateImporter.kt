package dev.zerotermux.remote.data

import dev.zerotermux.remote.CertificateImportError
import dev.zerotermux.remote.CertificateImportResult
import java.io.ByteArrayInputStream
import java.io.IOException
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECPrivateKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * Parses and validates the certificate material a person uploads for remote access: PEM files
 * (a certificate chain plus a PKCS#8, PKCS#1 or SEC1 private key) and PKCS#12 bundles. Every
 * refusal is a typed [CertificateImportResult.Failure]; nothing is stored here — the caller
 * persists a [CertificateImportResult.Success] through `RemoteAccessStore`.
 *
 * What "valid" means: the certificate parses, its validity window covers now, the private key
 * belongs to the leaf certificate's public key, and the key algorithm is one TLS can serve
 * (RSA or EC on a known curve). Chain signatures are not verified — the browser decides trust.
 */
internal class CertificateImporter(
    private val now: () -> Long = System::currentTimeMillis,
) {

    /**
     * Imports PEM text: [certificateText] must hold at least one `CERTIFICATE` block and may
     * also carry the private key (a single combined file); [keyText] is the optional separate
     * key file and wins when both are present. Chain order is the file's order — leaf first,
     * the convention every PEM export follows.
     */
    fun importPem(certificateText: String, keyText: String? = null): CertificateImportResult {
        val certBlocks = try {
            pemBlocks(certificateText).filter { it.label == "CERTIFICATE" }
        } catch (e: IllegalArgumentException) {
            return failure(CertificateImportError.Malformed, e.message)
        }
        if (certBlocks.isEmpty()) {
            return failure(CertificateImportError.Malformed, "no certificate block")
        }
        val certs = try {
            val factory = CertificateFactory.getInstance("X.509")
            certBlocks.map { block ->
                factory.generateCertificate(ByteArrayInputStream(block.der)) as X509Certificate
            }
        } catch (e: CertificateException) {
            return failure(CertificateImportError.Malformed, e.message)
        }
        val leafKey = certs.first().publicKey
        val parsed = keyText?.let { privateKeyFromPem(it, leafKey) }
            ?.takeIf { it !is PemKeyResult.NoKey }
            ?: privateKeyFromPem(certificateText, leafKey)
        val key = when (parsed) {
            PemKeyResult.NoKey -> return failure(CertificateImportError.Malformed, "no private key")
            is PemKeyResult.Failure -> return parsed.result
            is PemKeyResult.Success -> parsed
        }
        return validate(certs, key.pkcs8Der, key.privateKey)
    }

    /**
     * Imports a PKCS#12 bundle. [password] may be empty for bundles exported without one.
     * Every private-key entry is tried against every certificate chain until one pair
     * validates; a wrong password surfaces as [CertificateImportError.WrongPassword].
     */
    fun importPkcs12(bytes: ByteArray, password: String): CertificateImportResult {
        val store = try {
            loadPkcs12(bytes, password)
        } catch (e: IOException) {
            return failure(
                if (e.message?.contains("password", ignoreCase = true) == true) {
                    CertificateImportError.WrongPassword
                } else {
                    CertificateImportError.Malformed
                },
                e.message,
            )
        } catch (e: GeneralSecurityException) {
            return failure(CertificateImportError.Malformed, e.message)
        }
        val keys = mutableListOf<PrivateKey>()
        val chains = mutableListOf<List<X509Certificate>>()
        store.aliases().toList().forEach { alias ->
            try {
                if (store.isKeyEntry(alias)) {
                    (store.getKey(alias, password.toCharArray()) as? PrivateKey)?.let(keys::add)
                    store.getCertificateChain(alias)
                        ?.mapNotNull { it as? X509Certificate }
                        ?.takeIf { it.isNotEmpty() }
                        ?.let(chains::add)
                } else if (store.isCertificateEntry(alias)) {
                    (store.getCertificate(alias) as? X509Certificate)
                        ?.let { chains.add(listOf(it)) }
                }
            } catch (e: GeneralSecurityException) {
                return failure(CertificateImportError.WrongPassword, e.message)
            }
        }
        if (keys.isEmpty()) return failure(CertificateImportError.Malformed, "no private key")
        if (chains.isEmpty()) return failure(CertificateImportError.Malformed, "no certificate")
        var firstFailure: CertificateImportResult.Failure? = null
        keys.forEach { key ->
            val keyDer = pkcs8Der(key) ?: return failure(
                CertificateImportError.Malformed,
                "private key is not PKCS#8",
            )
            chains.forEach { chain ->
                when (val result = validate(chain, keyDer, key)) {
                    is CertificateImportResult.Success -> return result
                    is CertificateImportResult.Failure ->
                        if (firstFailure == null) firstFailure = result
                }
            }
        }
        return firstFailure ?: failure(CertificateImportError.Malformed, "no usable key pair")
    }

    /**
     * Loads the bundle; bundles exported with a null password carry no MAC, which a zero-length
     * password cannot verify, so an empty password retries once without one.
     */
    private fun loadPkcs12(bytes: ByteArray, password: String): KeyStore {
        val store = KeyStore.getInstance("PKCS12")
        try {
            store.load(ByteArrayInputStream(bytes), password.toCharArray())
        } catch (e: IOException) {
            if (password.isEmpty()) {
                store.load(ByteArrayInputStream(bytes), null)
            } else {
                throw e
            }
        }
        return store
    }

    // --- PEM ---------------------------------------------------------------

    private sealed interface PemKeyResult {
        data class Success(val pkcs8Der: ByteArray, val privateKey: PrivateKey) : PemKeyResult
        data class Failure(val result: CertificateImportResult.Failure) : PemKeyResult
        data object NoKey : PemKeyResult
    }

    /** One PEM armor block: its label, decoded DER, and whether traditional encryption headers were present. */
    private data class PemBlock(val label: String, val der: ByteArray, val encrypted: Boolean)

    private fun privateKeyFromPem(text: String, certificateKey: PublicKey): PemKeyResult {
        val blocks = try {
            pemBlocks(text)
        } catch (e: IllegalArgumentException) {
            return PemKeyResult.Failure(failure(CertificateImportError.Malformed, e.message))
        }
        val keyBlock = blocks.firstOrNull { it.label.endsWith("PRIVATE KEY") }
            ?: return PemKeyResult.NoKey
        if (keyBlock.encrypted || keyBlock.label == "ENCRYPTED PRIVATE KEY") {
            return PemKeyResult.Failure(failure(CertificateImportError.EncryptedPrivateKey))
        }
        return when (keyBlock.label) {
            "PRIVATE KEY" -> pkcs8Key(keyBlock.der)
            "RSA PRIVATE KEY" -> rsaPkcs1Key(keyBlock.der)
            "EC PRIVATE KEY" -> ecSec1Key(keyBlock.der, certificateKey)
            "DSA PRIVATE KEY" -> PemKeyResult.Failure(
                failure(CertificateImportError.UnsupportedAlgorithm, "DSA"),
            )
            else -> PemKeyResult.Failure(
                failure(CertificateImportError.Malformed, "unsupported key type ${keyBlock.label}"),
            )
        }
    }

    /** A PKCS#8 `PrivateKeyInfo` block: read the algorithm OID and let the JCA parse it. */
    private fun pkcs8Key(der: ByteArray): PemKeyResult {
        val oid = pkcs8AlgorithmOid(der)
            ?: return PemKeyResult.Failure(failure(CertificateImportError.Malformed, "bad PKCS#8"))
        val algorithm = when (oid) {
            EcPublicKey.RSA_ENCRYPTION_OID -> "RSA"
            EcPublicKey.EC_PUBLIC_KEY_OID -> "EC"
            else -> return PemKeyResult.Failure(
                failure(CertificateImportError.UnsupportedAlgorithm, oid),
            )
        }
        val key = try {
            KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(der))
        } catch (e: GeneralSecurityException) {
            return PemKeyResult.Failure(failure(CertificateImportError.Malformed, e.message))
        }
        return PemKeyResult.Success(der, key)
    }

    /** PKCS#1 `RSAPrivateKey` wrapped into PKCS#8 — the only encoding the store and TLS layer accept. */
    private fun rsaPkcs1Key(der: ByteArray): PemKeyResult {
        val pkcs8 = Der.seq(
            Der.integer(0),
            Der.seq(Der.oid(EcPublicKey.RSA_ENCRYPTION_OID), Der.nullValue()),
            Der.octetString(der),
        )
        val key = try {
            KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        } catch (e: GeneralSecurityException) {
            return PemKeyResult.Failure(failure(CertificateImportError.Malformed, e.message))
        }
        return PemKeyResult.Success(pkcs8, key)
    }

    /**
     * SEC1 `ECPrivateKey` wrapped into PKCS#8. The curve comes from the key's `[0]` parameters
     * when present, otherwise from the certificate's public key — the match check below
     * proves they agree anyway.
     */
    private fun ecSec1Key(der: ByteArray, certificateKey: PublicKey): PemKeyResult {
        val fields = try {
            Der.children(der)
        } catch (e: IllegalArgumentException) {
            return PemKeyResult.Failure(failure(CertificateImportError.Malformed, e.message))
        }
        if (fields.size < 2 || fields[0].tag != Der.TAG_INTEGER ||
            fields[1].tag != Der.TAG_OCTET_STRING
        ) {
            return PemKeyResult.Failure(failure(CertificateImportError.Malformed, "bad EC key"))
        }
        val secret = BigInteger(1, Der.content(der, fields[1].offset))
        val paramsOid = fields.drop(2).firstOrNull {
            it.tag == (Der.TAG_CONTEXT_CONSTRUCTED or 0)
        }?.let { tagged ->
            val inner = Der.readTlv(der, tagged.contentOffset)
            if (inner.tag == Der.TAG_OID) Der.oidString(Der.content(der, inner.offset)) else null
        }
        val params = ecParameters(paramsOid, certificateKey)
            ?: return PemKeyResult.Failure(
                failure(CertificateImportError.UnsupportedAlgorithm, paramsOid ?: "unknown curve"),
            )
        val key = try {
            KeyFactory.getInstance("EC")
                .generatePrivate(ECPrivateKeySpec(secret, params)) as ECPrivateKey
        } catch (e: GeneralSecurityException) {
            return PemKeyResult.Failure(failure(CertificateImportError.Malformed, e.message))
        }
        val curveOid = paramsOid ?: EcPublicKey.namedCurveOid(key.params)
            ?: return PemKeyResult.Failure(
                failure(CertificateImportError.UnsupportedAlgorithm, "unnamed curve"),
            )
        val pkcs8 = Der.seq(
            Der.integer(0),
            Der.seq(Der.oid(EcPublicKey.EC_PUBLIC_KEY_OID), Der.oid(curveOid)),
            Der.octetString(der),
        )
        return PemKeyResult.Success(pkcs8, key)
    }

    /**
     * The named curve's parameters: from the key's own `[0]` OID when it has one — an unknown
     * OID fails rather than silently borrowing the certificate's curve — otherwise from the
     * certificate's public key parameters.
     */
    private fun ecParameters(oid: String?, certificateKey: PublicKey): java.security.spec.ECParameterSpec? {
        val name = if (oid != null) {
            EcPublicKey.namedCurveName(oid) ?: return null
        } else {
            val public = certificateKey as? ECPublicKey ?: return null
            EcPublicKey.namedCurveOid(public.params)
                ?.let(EcPublicKey::namedCurveName) ?: return null
        }
        return EcPublicKey.namedCurveParams(name)
    }

    /** `key.encoded` re-checked as PKCS#8 with a servable algorithm — what the store seals. */
    private fun pkcs8Der(key: PrivateKey): ByteArray? {
        val der = key.encoded ?: return null
        return when (pkcs8AlgorithmOid(der)) {
            EcPublicKey.RSA_ENCRYPTION_OID, EcPublicKey.EC_PUBLIC_KEY_OID -> der
            else -> null
        }
    }

    // --- validation ---------------------------------------------------------

    private fun validate(
        certs: List<X509Certificate>,
        keyDer: ByteArray,
        key: PrivateKey,
    ): CertificateImportResult {
        val leaf = certs.first()
        val time = now()
        when {
            time >= leaf.notAfter.time ->
                return failure(CertificateImportError.Expired)
            leaf.notBefore.time > time ->
                return failure(CertificateImportError.NotYetValid)
        }
        val matches = when (key) {
            is RSAPrivateKey -> leaf.publicKey is RSAPublicKey &&
                (leaf.publicKey as RSAPublicKey).modulus == key.modulus
            is ECPrivateKey -> leaf.publicKey is ECPublicKey &&
                ecKeysMatch(key, leaf.publicKey as ECPublicKey)
            else -> return failure(CertificateImportError.UnsupportedAlgorithm, key.algorithm)
        }
        if (!matches) return failure(CertificateImportError.KeyMismatch, key.algorithm)
        return CertificateImportResult.Success(
            metadata = CertificateCodec.metadata(leaf),
            certificateData = CertificateCodec.pemData(certs),
            privateKeyDer = keyDer,
        )
    }

    /** The SEC1 scalar times the generator equals the certificate's public point on its curve. */
    private fun ecKeysMatch(privateKey: ECPrivateKey, publicKey: ECPublicKey): Boolean {
        val derived = EcPublicKey.derive(privateKey) ?: return false
        val derivedField = derived.params.curve.field as? ECFieldFp ?: return false
        val publicField = publicKey.params.curve.field as? ECFieldFp ?: return false
        return derivedField.p == publicField.p &&
            derived.params.curve.a == publicKey.params.curve.a &&
            derived.params.curve.b == publicKey.params.curve.b &&
            derived.w.affineX == publicKey.w.affineX &&
            derived.w.affineY == publicKey.w.affineY
    }

    private fun failure(error: CertificateImportError, detail: String? = null) =
        CertificateImportResult.Failure(error, detail)

    private companion object {
        /** Base64 body lines; anything else (armor headers, blanks) is not key material. */
        private val BASE64_LINE = Regex("""^[A-Za-z0-9+/=]+$""")

        /**
         * Every `-----BEGIN/END ...-----` block in [text]. Traditional OpenSSL encryption
         * headers (`Proc-Type`, `DEK-Info`) sit between the armor lines and the base64 body;
         * they mark the block encrypted and are not part of the DER. Throws
         * [IllegalArgumentException] when a block's body is not valid base64.
         */
        fun pemBlocks(text: String): List<PemBlock> {
            val blocks = mutableListOf<PemBlock>()
            val pattern = Regex(
                """-----BEGIN ([A-Z0-9 ]+)-----([\s\S]*?)-----END \1-----""",
            )
            pattern.findAll(text).forEach { match ->
                val body = match.groupValues[2]
                val encrypted = body.lineSequence().any {
                    val line = it.trim()
                    line.startsWith("Proc-Type:") || line.startsWith("DEK-Info:")
                }
                val base64 = body.lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && BASE64_LINE.matches(it) }
                    .joinToString("")
                val der = try {
                    Base64.getMimeDecoder().decode(base64)
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("bad base64 in ${match.groupValues[1]} block", e)
                }
                blocks += PemBlock(match.groupValues[1].trim(), der, encrypted)
            }
            return blocks
        }
    }
}

/** The algorithm OID inside a PKCS#8 `PrivateKeyInfo`, or null on malformed input. */
internal fun pkcs8AlgorithmOid(der: ByteArray): String? = try {
    val fields = Der.children(der)
    if (fields.size < 2 || fields[1].tag != Der.TAG_SEQUENCE) return null
    val algorithm = Der.children(der, fields[1].offset)
    val oidField = algorithm.firstOrNull { it.tag == Der.TAG_OID } ?: return null
    Der.oidString(Der.content(der, oidField.offset))
} catch (e: IllegalArgumentException) {
    null
}
