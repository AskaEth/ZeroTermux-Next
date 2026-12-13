package dev.zerotermux.remote.data

import java.math.BigInteger
import java.security.KeyFactory
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec

/**
 * EC helpers certificate import needs and the JDK does not offer: deriving the public key
 * from an [ECPrivateKey] (the standard API cannot — [java.security.KeyAgreement] proves
 * curve equality, not key correspondence) and naming the curve so a SEC1 key can be wrapped
 * into PKCS#8. Only prime-field Weierstrass curves are handled; everything else reports null
 * and the caller answers UnsupportedAlgorithm.
 */
internal object EcPublicKey {

    /**
     * The public key belonging to [privateKey], computed as `s·G` on its own curve, or null
     * when the curve is not a supported prime-field one.
     */
    fun derive(privateKey: ECPrivateKey): ECPublicKey? {
        val params = privateKey.params
        val field = params.curve.field as? ECFieldFp ?: return null
        val p = field.p
        val a = params.curve.a
        val g = params.generator
        val point = scalarMultiply(privateKey.s, g, a, p) ?: return null
        return try {
            KeyFactory.getInstance("EC")
                .generatePublic(ECPublicKeySpec(point, params)) as ECPublicKey
        } catch (e: java.security.GeneralSecurityException) {
            null
        }
    }

    /**
     * The named-curve OID for [params], matched against the standard curves by their field
     * parameters — an explicit-parameter key still gets its OID when it is a known curve.
     * Null when the curve is unknown or binary-field.
     */
    fun namedCurveOid(params: ECParameterSpec): String? {
        if (params.curve.field !is ECFieldFp) return null
        return NAMED_CURVES.entries.firstOrNull { (name, _) ->
            namedCurveParams(name)?.let { sameCurve(it, params) } == true
        }?.value
    }

    private fun sameCurve(reference: ECParameterSpec, candidate: ECParameterSpec): Boolean =
        reference.curve.field == candidate.curve.field &&
            reference.curve.a == candidate.curve.a &&
            reference.curve.b == candidate.curve.b &&
            reference.generator.affineX == candidate.generator.affineX &&
            reference.generator.affineY == candidate.generator.affineY &&
            reference.order == candidate.order &&
            reference.cofactor == candidate.cofactor

    /** The JCA parameters of a named curve, or null when the name is unknown to this runtime. */
    fun namedCurveParams(name: String): ECParameterSpec? = try {
        val parameters = java.security.AlgorithmParameters.getInstance("EC")
        parameters.init(ECGenParameterSpec(name))
        parameters.getParameterSpec(ECParameterSpec::class.java)
    } catch (e: java.security.GeneralSecurityException) {
        null
    }

    /** Curve OID for the parameters inside a SEC1 `ECPrivateKey`'s `[0]` slot, when present. */
    fun sec1ParametersOid(sec1: ByteArray): String? {
        return try {
            // ECPrivateKey ::= SEQUENCE { version, privateKey OCTET STRING,
            //   parameters [0] ECParameters OPTIONAL, publicKey [1] OPTIONAL }
            val fields = Der.children(sec1)
            val tagged = fields.firstOrNull {
                it.tag == (Der.TAG_CONTEXT_CONSTRUCTED or 0)
            } ?: return null
            val inner = Der.readTlv(sec1, tagged.contentOffset)
            if (inner.tag == Der.TAG_OID) {
                Der.oidString(Der.content(sec1, tagged.contentOffset))
            } else {
                null
            }
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    // --- short Weierstrass arithmetic over Fp -------------------------------

    private data class FpPoint(val x: BigInteger, val y: BigInteger)

    private fun mod(value: BigInteger, p: BigInteger): BigInteger = value.mod(p)

    private fun modInverse(value: BigInteger, p: BigInteger): BigInteger =
        value.modPow(p.subtract(BigInteger.valueOf(2)), p)

    private fun pointAdd(p1: FpPoint?, p2: FpPoint, a: BigInteger, p: BigInteger): FpPoint? {
        if (p1 == null) return p2
        val (x1, y1) = p1
        val (x2, y2) = p2
        if (x1 == x2) {
            if (mod(y1.add(y2), p) == BigInteger.ZERO) return null
            return pointDouble(p1, a, p)
        }
        val lambda = mod(y2.subtract(y1).multiply(modInverse(x2.subtract(x1), p)), p)
        val x3 = mod(lambda.multiply(lambda).subtract(x1).subtract(x2), p)
        val y3 = mod(lambda.multiply(x1.subtract(x3)).subtract(y1), p)
        return FpPoint(x3, y3)
    }

    private fun pointDouble(point: FpPoint, a: BigInteger, p: BigInteger): FpPoint? {
        val (x, y) = point
        if (y == BigInteger.ZERO) return null
        val lambda = mod(
            BigInteger.valueOf(3).multiply(x).multiply(x).add(a)
                .multiply(modInverse(BigInteger.valueOf(2).multiply(y), p)),
            p,
        )
        val x3 = mod(lambda.multiply(lambda).subtract(BigInteger.valueOf(2).multiply(x)), p)
        val y3 = mod(lambda.multiply(x.subtract(x3)).subtract(y), p)
        return FpPoint(x3, y3)
    }

    private fun scalarMultiply(
        scalar: BigInteger,
        generator: ECPoint,
        a: BigInteger,
        p: BigInteger,
    ): ECPoint? {
        var result: FpPoint? = null
        var addend = FpPoint(generator.affineX, generator.affineY)
        for (bit in scalar.bitLength() - 1 downTo 0) {
            result = result?.let { pointDouble(it, a, p) }
            if (scalar.testBit(bit)) {
                result = pointAdd(result, addend, a, p)
            }
        }
        return result?.let { ECPoint(it.x, it.y) }
    }

    /** The standard curve name for [oid], or null when the OID is not a curve we know. */
    fun namedCurveName(oid: String): String? =
        NAMED_CURVES.entries.firstOrNull { it.value == oid }?.key

    /** id-ecPublicKey: the algorithm OID every EC private key algorithm identifier carries. */
    const val EC_PUBLIC_KEY_OID = "1.2.840.10045.2.1"

    /** rsaEncryption: the algorithm OID every RSA private key algorithm identifier carries. */
    const val RSA_ENCRYPTION_OID = "1.2.840.113549.1.1.1"

    /** ecdsa-with-SHA256: the signature algorithm OID EC certificates carry. */
    const val ECDSA_SHA256_OID = "1.2.840.10045.4.3.2"

    private val NAMED_CURVES = linkedMapOf(
        "secp256r1" to "1.2.840.10045.3.1.7",
        "secp384r1" to "1.3.132.0.34",
        "secp521r1" to "1.3.132.0.35",
        "secp256k1" to "1.3.132.0.10",
        "brainpoolP256r1" to "1.3.36.3.3.2.8.1.1.7",
        "brainpoolP384r1" to "1.3.36.3.3.2.8.1.1.11",
        "brainpoolP512r1" to "1.3.36.3.3.2.8.1.1.13",
    )
}
