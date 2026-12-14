package dev.zerotermux.remote.data

import java.security.KeyPair
import java.security.PublicKey
import java.util.Date
import org.junit.Assert.assertArrayEquals
import org.junit.Test

/**
 * `SelfSignedCertificate` against key shapes the JDK's own generators never produce:
 * AndroidKeyStore returns opaque `PublicKey`/`PrivateKey` handles that implement only
 * the base interfaces, so the builder must not rely on `RSAPublicKey` and friends.
 */
class SelfSignedCertificateTest {

    /** An X.509-exportable public key that is deliberately not an `RSAPublicKey`. */
    private class OpaquePublicKey(private val delegate: PublicKey) : PublicKey {
        override fun getAlgorithm(): String = delegate.algorithm
        override fun getFormat(): String = delegate.format
        override fun getEncoded(): ByteArray = delegate.encoded
    }

    @Test
    fun signsWithOpaquePublicKeyLikeAndroidKeyStore() {
        val pair = CertificateFixtures.rsaKeyPair()
        val opaquePair = KeyPair(OpaquePublicKey(pair.public), pair.private)
        val certificate = CertificateFixtures.certificate(
            keyPair = opaquePair,
            notBefore = Date(System.currentTimeMillis() - 1000),
            notAfter = Date(System.currentTimeMillis() + 60_000),
        )
        // Parsing already proved the DER; verifying proves the SPKI came from the
        // re-encoded public parameters and the signature covers them.
        certificate.verify(pair.public)
        assertArrayEquals(pair.public.encoded, certificate.publicKey.encoded)
    }
}
