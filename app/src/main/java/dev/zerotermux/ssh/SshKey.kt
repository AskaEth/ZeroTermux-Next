package dev.zerotermux.ssh

import android.net.Uri
import android.util.Base64
import dev.zerotermux.R
import java.security.MessageDigest
import kotlinx.coroutines.flow.StateFlow

internal enum class SshKeyType(val label: String, val algorithm: String) {
    EcdsaP384("ECDSA P-384", "ecdsa-sha2-nistp384"),
    Ed25519("Ed25519", "ssh-ed25519"),
    Rsa("RSA 4096", "ssh-rsa"),
}

internal enum class SshKeyOrigin(val label: Int) {
    Generated(R.string.ssh_key_generated),
    Imported(R.string.ssh_key_imported),
}

/**
 * A key the app keeps for SSH and SFTP. The private part never leaves the app; people see the
 * public key and its fingerprint, which is what a server's authorized_keys needs.
 * [passphrase]: the private key is encrypted and asks for it on use.
 */
internal data class SshKey(
    val id: String,
    val name: String,
    val type: SshKeyType,
    val origin: SshKeyOrigin,
    val passphrase: Boolean,
    val createdAt: Long,
    val blob: String,
) {
    val publicKey: String get() = "${type.algorithm} $blob $name"
    val fingerprint: String
        get() = "SHA256:" + Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(Base64.decode(blob, Base64.NO_WRAP)),
            Base64.NO_WRAP or Base64.NO_PADDING,
        )
}

/**
 * What importing a private key file answers: the stored key, a passphrase problem on an
 * encrypted file, a key type the store cannot represent, an ECDSA curve it does not sign
 * with, or bytes that are not a private key.
 */
internal sealed interface KeyImportResult {
    data class Imported(val key: SshKey) : KeyImportResult
    data object WrongPassphrase : KeyImportResult
    data object Unsupported : KeyImportResult
    data object UnsupportedCurve : KeyImportResult
    data object Unreadable : KeyImportResult
}

internal enum class KeyRequest { Generate, Import }

/**
 * Ways the key screens can add a key. The app layer connects them to the key store: [generate]
 * and [import] are suspending because real key generation and decoding take time, and [import]
 * reports a [KeyImportResult] so the screen can ask for a passphrase again or explain a failure.
 */
internal class SshKeyActions(
    val generate: suspend (name: String, type: SshKeyType, passphrase: String?) -> SshKey,
    val import: suspend (uri: Uri, passphrase: String?) -> KeyImportResult,
    /** True while the saved keys cannot be read; the store then takes no new key, so none is offered. */
    val storeUnreadable: StateFlow<Boolean>,
)
