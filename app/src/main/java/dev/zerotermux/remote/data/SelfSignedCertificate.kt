package dev.zerotermux.remote.data

import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyPair
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.X509EncodedKeySpec
import java.util.Date

/**
 * Builds a self-signed X.509 certificate without a crypto library: the TBS fields go through
 * [Der] and the signature is `SHA256withRSA` or `SHA256withECDSA` over them. Callers re-parse
 * the result through `CertificateFactory` for metadata, which doubles as an encoding
 * self-check. RSA and EC keys on named curves are accepted; the generated-certificate path
 * mints RSA only, EC exists so tests and future callers can mint certificates too.
 *
 * Subject alternative names carry every LAN address the person might type into the browser:
 * [ipAddresses] become iPAddress entries and [dnsNames] dNSName entries. Without SANs modern
 * browsers refuse the certificate outright, so callers should pass at least the device's
 * addresses.
 */
internal object SelfSignedCertificate {

    fun generate(
        keyPair: KeyPair,
        commonName: String,
        ipAddresses: List<InetAddress>,
        dnsNames: List<String>,
        notBefore: Date,
        notAfter: Date,
        serial: BigInteger,
    ): ByteArray {
        val key = keyMaterial(keyPair)
        val name = distinguishedName(commonName)
        val tbs = Der.seq(
            Der.explicit(0, Der.integer(2)),
            Der.integer(serial),
            key.algorithm,
            name,
            Der.seq(Der.time(notBefore), Der.time(notAfter)),
            name,
            key.spki,
            Der.explicit(3, Der.seq(*extensions(ipAddresses, dnsNames, key.keyUsage))),
        )
        val signer = Signature.getInstance(key.signatureAlgorithm)
        signer.initSign(keyPair.private)
        signer.update(tbs)
        return Der.seq(tbs, key.algorithm, Der.bitString(signer.sign()))
    }

    /**
     * The algorithm-specific pieces of a certificate: signature OID, SPKI and keyUsage bits.
     * Dispatch is on the private key's algorithm string, not its interface: AndroidKeyStore
     * hands out opaque `PrivateKey`/`PublicKey` handles that implement neither
     * `RSAPrivateKey`/`RSAPublicKey` nor the EC counterparts, while `algorithm` and the
     * X.509 `encoded` form stay portable — the public half is re-parsed through
     * `KeyFactory` for its parameters. The private half never needs re-parsing:
     * `Signature.initSign` accepts the keystore handle directly.
     */
    private class KeyMaterial(
        val algorithm: ByteArray,
        val signatureAlgorithm: String,
        val spki: ByteArray,
        val keyUsage: ByteArray,
    )

    private fun keyMaterial(keyPair: KeyPair): KeyMaterial = when (keyPair.private?.algorithm) {
        "RSA" -> {
            val publicKey = KeyFactory.getInstance("RSA")
                .generatePublic(X509EncodedKeySpec(keyPair.public.encoded)) as RSAPublicKey
            val rsaPublicKey = Der.seq(
                Der.integer(publicKey.modulus),
                Der.integer(publicKey.publicExponent),
            )
            KeyMaterial(
                algorithm = algorithmIdentifier("1.2.840.113549.1.1.11", Der.nullValue()),
                signatureAlgorithm = "SHA256withRSA",
                spki = Der.seq(
                    algorithmIdentifier(EcPublicKey.RSA_ENCRYPTION_OID, Der.nullValue()),
                    Der.bitString(rsaPublicKey),
                ),
                // digitalSignature (bit 0) and keyEncipherment (bit 2): 0xA0, 5 bits unused.
                keyUsage = Der.tlv(Der.TAG_BIT_STRING, byteArrayOf(5, 0xA0.toByte())),
            )
        }
        "EC" -> {
            val publicKey = KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(keyPair.public.encoded)) as ECPublicKey
            val curveOid = EcPublicKey.namedCurveOid(publicKey.params)
                ?: throw IllegalArgumentException("EC certificate needs a named curve")
            KeyMaterial(
                // RFC 5758: the ECDSA algorithm identifier carries no parameters at all.
                algorithm = algorithmIdentifier(EcPublicKey.ECDSA_SHA256_OID),
                signatureAlgorithm = "SHA256withECDSA",
                spki = Der.seq(
                    Der.seq(Der.oid(EcPublicKey.EC_PUBLIC_KEY_OID), Der.oid(curveOid)),
                    Der.bitString(uncompressedPoint(publicKey)),
                ),
                // digitalSignature only: 0x80, 7 bits unused.
                keyUsage = Der.tlv(Der.TAG_BIT_STRING, byteArrayOf(7, 0x80.toByte())),
            )
        }
        else -> throw IllegalArgumentException("unsupported key algorithm")
    }

    /** `0x04 || X || Y`, each coordinate padded to the field size — the SEC1 uncompressed point. */
    private fun uncompressedPoint(publicKey: ECPublicKey): ByteArray {
        val field = publicKey.params.curve.field as? ECFieldFp
            ?: throw IllegalArgumentException("only prime-field EC curves are supported")
        val size = (field.p.bitLength() + 7) / 8
        return byteArrayOf(0x04) +
            padded(publicKey.w.affineX, size) +
            padded(publicKey.w.affineY, size)
    }

    private fun padded(value: BigInteger, size: Int): ByteArray {
        val bytes = value.toByteArray()
        val out = ByteArray(size)
        val copy = minOf(size, bytes.size)
        System.arraycopy(bytes, bytes.size - copy, out, size - copy, copy)
        return out
    }

    /** `CN=<commonName>` as an RDNSequence; the only attribute a self-signed LAN cert needs. */
    private fun distinguishedName(commonName: String): ByteArray = Der.seq(
        Der.setOf(
            Der.seq(Der.oid("2.5.4.3"), Der.utf8(commonName)),
        ),
    )

    /** AlgorithmIdentifier: OID plus whatever parameters the algorithm defines (often NULL). */
    private fun algorithmIdentifier(oid: String, vararg parameters: ByteArray): ByteArray =
        Der.seq(Der.oid(oid), *parameters)

    /** basicConstraints CA:false and keyUsage, plus SANs when given. */
    private fun extensions(
        ipAddresses: List<InetAddress>,
        dnsNames: List<String>,
        keyUsage: ByteArray,
    ): Array<ByteArray> {
        val basicConstraints = extension(
            "2.5.29.19",
            critical = true,
            value = Der.seq(),
        )
        val usage = extension(
            "2.5.29.15",
            critical = true,
            value = keyUsage,
        )
        val generalNames = buildList {
            ipAddresses.forEach { address ->
                add(Der.contextPrimitive(7, address.address))
            }
            dnsNames.forEach { name ->
                add(Der.contextPrimitive(2, name.toByteArray(Charsets.US_ASCII)))
            }
        }
        val subjectAltNames = if (generalNames.isEmpty()) {
            emptyList()
        } else {
            listOf(
                extension(
                    "2.5.29.17",
                    critical = false,
                    value = Der.seq(*generalNames.toTypedArray()),
                ),
            )
        }
        return (listOf(basicConstraints, usage) + subjectAltNames).toTypedArray()
    }

    /** One Extension: OID, optional critical flag, and the extnValue OCTET STRING. */
    private fun extension(oid: String, critical: Boolean, value: ByteArray): ByteArray {
        val flag = if (critical) arrayOf(Der.boolean(true)) else emptyArray()
        return Der.seq(Der.oid(oid), *flag, Der.octetString(value))
    }
}
