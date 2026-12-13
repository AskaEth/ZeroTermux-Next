package dev.zerotermux.remote.data

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPrivateKey
import java.util.Base64
import java.util.Date

/** Shared certificate fixtures: real keys and self-signed certificates the importer tests feed it. */
internal object CertificateFixtures {

    private val certificateFactory = CertificateFactory.getInstance("X.509")

    fun rsaKeyPair(): KeyPair = KeyPairGenerator.getInstance("RSA")
        .apply { initialize(2048) }
        .generateKeyPair()

    fun ecKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC")
        .apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }
        .generateKeyPair()

    /** A self-signed certificate DER for [keyPair], valid between the given dates. */
    fun certificate(
        keyPair: KeyPair,
        notBefore: Date,
        notAfter: Date,
        commonName: String = "Fixture Cert",
    ): X509Certificate {
        val der = SelfSignedCertificate.generate(
            keyPair = keyPair,
            commonName = commonName,
            ipAddresses = emptyList(),
            dnsNames = emptyList(),
            notBefore = notBefore,
            notAfter = notAfter,
            serial = BigInteger.valueOf(42),
        )
        return certificateFactory.generateCertificate(der.inputStream()) as X509Certificate
    }

    fun certificatePem(certificate: X509Certificate): String =
        pem("CERTIFICATE", certificate.encoded)

    /** PKCS#8 `PRIVATE KEY` PEM for any JCA private key. */
    fun pkcs8Pem(privateKey: java.security.PrivateKey): String =
        pem("PRIVATE KEY", privateKey.encoded)

    /** PKCS#1 `RSA PRIVATE KEY` PEM built from an RSA-CRT key's fields. */
    fun pkcs1Pem(privateKey: RSAPrivateKey): String {
        require(privateKey is RSAPrivateCrtKey) { "fixture needs an RSA-CRT key" }
        val der = Der.seq(
            Der.integer(0),
            Der.integer(privateKey.modulus),
            Der.integer(privateKey.publicExponent),
            Der.integer(privateKey.privateExponent),
            Der.integer(privateKey.primeP),
            Der.integer(privateKey.primeQ),
            Der.integer(privateKey.primeExponentP),
            Der.integer(privateKey.primeExponentQ),
            Der.integer(privateKey.crtCoefficient),
        )
        return pem("RSA PRIVATE KEY", der)
    }

    /** SEC1 `EC PRIVATE KEY` PEM: version, scalar, `[0]` named-curve OID. */
    fun sec1Pem(privateKey: ECPrivateKey): String {
        val curveOid = EcPublicKey.namedCurveOid(privateKey.params)
            ?: error("fixture curve has no OID")
        val der = Der.seq(
            Der.integer(1),
            Der.octetString(privateKey.s.toByteArray()),
            Der.explicit(0, Der.oid(curveOid)),
        )
        return pem("EC PRIVATE KEY", der)
    }

    /** A PKCS#12 bundle holding [keyPair]'s private key and [certificate]'s chain. */
    fun pkcs12(
        keyPair: KeyPair,
        certificate: X509Certificate,
        password: String,
    ): ByteArray {
        val store = KeyStore.getInstance("PKCS12")
        store.load(null, null)
        store.setKeyEntry(
            "fixture",
            keyPair.private,
            password.toCharArray(),
            arrayOf(certificate),
        )
        return ByteArrayOutputStream().also { store.store(it, password.toCharArray()) }.toByteArray()
    }

    fun pem(label: String, der: ByteArray): String {
        val base64 = Base64.getMimeEncoder(64, "\n".toByteArray())
            .encodeToString(der)
        return "-----BEGIN $label-----\n$base64\n-----END $label-----\n"
    }
}
