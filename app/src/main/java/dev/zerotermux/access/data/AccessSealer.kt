package dev.zerotermux.access.data

import dev.zerotermux.ssh.data.PrivateKeySealer
import java.nio.charset.StandardCharsets

/**
 * A stored access secret — an MCP access token or the uploaded TLS private key — cannot be
 * opened. The Keystore key was lost or the stored copy is damaged; the value has to be
 * regenerated or imported again. Unlike the AI key store, which reads a lost key as "not
 * set", access secrets surface the failure so the interface can say the credential is broken
 * instead of silently acting like none was ever configured.
 */
internal class AccessSecretException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * Seals and opens the secrets access configs keep, through the same AES-GCM AndroidKeyStore
 * sealer SSH private keys and sync secrets use, under the caller's own alias. Failures are
 * never swallowed: a Keystore that cannot seal or open throws [AccessSecretException].
 */
internal class AccessSealer(private val sealer: PrivateKeySealer) {

    fun seal(text: String): ByteArray = seal(text.toByteArray(StandardCharsets.UTF_8))

    fun seal(bytes: ByteArray): ByteArray = try {
        sealer.seal(bytes)
    } catch (e: Exception) {
        throw AccessSecretException("a secret cannot be sealed", e)
    }

    fun openText(sealed: ByteArray): String =
        String(openBytes(sealed), StandardCharsets.UTF_8)

    fun openBytes(sealed: ByteArray): ByteArray = try {
        sealer.open(sealed)
    } catch (e: Exception) {
        throw AccessSecretException("a stored secret cannot be opened", e)
    }
}
