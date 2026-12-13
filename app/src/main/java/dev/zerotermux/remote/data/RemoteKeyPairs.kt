package dev.zerotermux.remote.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey

/**
 * Where the generated certificate's keypair lives. The generated certificate's private key
 * must not be exportable, so production keeps it inside AndroidKeystore under a fixed alias;
 * unit tests substitute an in-memory implementation. Only RSA is produced — it is what the
 * self-signed certificate builder and every TLS stack accept without negotiation.
 */
internal interface RemoteKeyPairSource {
    /** The private key under the alias, or null before the first generation. */
    fun privateKey(): PrivateKey?

    /**
     * Generates a fresh RSA-2048 keypair under the alias, replacing any previous entry, and
     * returns its public key. Keystore-backed implementations never export the private half;
     * callers recover it through [privateKey].
     */
    fun generateKeyPair(): PublicKey
}

/** The alias the generated certificate's keypair occupies inside AndroidKeyStore. */
internal const val GENERATED_KEY_ALIAS = "dev.zerotermux.access.remote-tls"

/** RSA-2048 keypairs generated straight into AndroidKeyStore; the private key never leaves it. */
internal class AndroidRemoteKeyPairs(
    private val alias: String = GENERATED_KEY_ALIAS,
) : RemoteKeyPairSource {
    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
    }

    override fun privateKey(): PrivateKey? = keyStore.getKey(alias, null) as? PrivateKey

    override fun generateKeyPair(): PublicKey {
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        val generator = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_RSA,
            ANDROID_KEY_STORE,
        )
        generator.initialize(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            )
                .setKeySize(KEY_SIZE)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .build(),
        )
        return generator.generateKeyPair().public
    }

    private companion object {
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val KEY_SIZE = 2048
    }
}
