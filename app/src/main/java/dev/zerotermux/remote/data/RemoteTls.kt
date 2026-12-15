package dev.zerotermux.remote.data

import dev.zerotermux.access.data.AccessSecretException
import dev.zerotermux.access.data.RemoteAccessStore
import java.net.Socket
import java.security.KeyFactory
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.X509KeyManager

/**
 * The TLS material the remote server needs, derived from `RemoteAccessStore`'s current
 * certificate: an [X509KeyManager] serving exactly one alias, and an [SSLContext] built on
 * it. The private key always comes from the store's sealed copy — generated and uploaded
 * certificates share that custody. Returns null whenever the configured certificate or
 * its private key is unavailable — no certificate, sealed material that cannot be opened,
 * a PKCS#8 the JCA cannot parse — so the server can report "no usable certificate"
 * instead of failing mid-handshake.
 */
internal object RemoteTls {

    private const val ALIAS = "remote"

    /** A key manager for the configured certificate, or null when it cannot serve TLS. */
    fun keyManager(store: RemoteAccessStore): X509KeyManager? {
        val certificate = store.config.value.certificate ?: return null
        val chain = try {
            CertificateCodec.chain(certificate.data)
        } catch (e: CertificateException) {
            return null
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (chain.isEmpty()) return null
        val privateKey = try {
            store.privateKey()?.let(::privateKeyFromPkcs8)
        } catch (e: AccessSecretException) {
            // The sealed key exists but the Keystore lost it — the same "no usable
            // certificate" state as none configured, which the listener reports.
            null
        } ?: return null
        return SingleKeyManager(ALIAS, chain.toTypedArray(), privateKey)
    }

    /** An `SSLContext` initialized with [keyManager]'s result; null under the same conditions. */
    fun sslContext(store: RemoteAccessStore): SSLContext? {
        val manager = keyManager(store) ?: return null
        return SSLContext.getInstance("TLS").apply {
            init(arrayOf<KeyManager>(manager), null, SecureRandom())
        }
    }

    /**
     * The certificate's sealed PKCS#8 bytes back into a [PrivateKey]; the algorithm
     * comes from the PKCS#8 algorithm identifier so RSA and EC both work. Null on anything
     * the JCA cannot parse or an algorithm TLS cannot serve here.
     */
    private fun privateKeyFromPkcs8(der: ByteArray): PrivateKey? {
        val algorithm = when (pkcs8AlgorithmOid(der)) {
            EcPublicKey.RSA_ENCRYPTION_OID -> "RSA"
            EcPublicKey.EC_PUBLIC_KEY_OID -> "EC"
            else -> return null
        }
        return try {
            KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(der))
        } catch (e: java.security.GeneralSecurityException) {
            null
        }
    }

    /**
     * Serves one certificate chain and its key; client-alias selection always declines.
     * Android's `X509KeyManager` differs from the JDK's (`chooseClientAlias` takes the
     * key-type list, `getCertificateChain` returns `X509Certificate[]`), so this manager is
     * for the on-device TLS stack; JVM unit tests call the methods directly rather than
     * handshaking.
     *
     * `issuers` is nullable: Conscrypt passes null when the client sends no CA list,
     * and a non-null Kotlin parameter turns that into a handshake failure. `keyType`
     * is honoured the way `X509KeyManager` intends — an alias that cannot serve the
     * requested algorithm answers null instead of letting the handshake pick it anyway.
     */
    private class SingleKeyManager(
        private val alias: String,
        private val chain: Array<X509Certificate>,
        private val privateKey: PrivateKey,
    ) : X509KeyManager {
        override fun chooseServerAlias(
            keyType: String,
            issuers: Array<Principal>?,
            socket: Socket?,
        ): String? = alias.takeIf { supports(keyType) }

        // Android's interface is asymmetric here: the client alias takes the key-type
        // list, the server alias a single type — both differ from the JDK's uniform shape.
        override fun chooseClientAlias(
            keyTypes: Array<String>,
            issuers: Array<Principal>?,
            socket: Socket?,
        ): String? = null

        override fun getCertificateChain(alias: String): Array<X509Certificate>? =
            if (alias == this.alias) chain else null

        override fun getPrivateKey(alias: String): PrivateKey? =
            if (alias == this.alias) privateKey else null

        override fun getServerAliases(keyType: String, issuers: Array<Principal>?): Array<String> =
            if (supports(keyType)) arrayOf(alias) else emptyArray()

        override fun getClientAliases(keyType: String, issuers: Array<Principal>?): Array<String> =
            emptyArray()

        /** Whether the private key can serve [keyType]; unknown algorithms match exactly. */
        private fun supports(keyType: String): Boolean = when (privateKey.algorithm) {
            "RSA" -> keyType == "RSA" || keyType == "EC_RSA"
            "EC" -> keyType == "EC" || keyType == "EC_EC"
            else -> keyType == privateKey.algorithm
        }
    }
}
