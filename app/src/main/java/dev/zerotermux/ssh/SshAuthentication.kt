package dev.zerotermux.ssh

import dev.zerotermux.R

internal enum class SshAuthMethod(val label: Int, val shortLabel: Int) {
    Password(R.string.ssh_auth_password, R.string.ssh_auth_password),
    Key(R.string.ssh_auth_key, R.string.ssh_auth_key),
}

internal data class SshAuthentication(
    val method: SshAuthMethod = SshAuthMethod.Password,
    /** The [SshKey] used for key sign-in. */
    val keyId: String? = null,
) {
    val isReady: Boolean get() = method == SshAuthMethod.Password || keyId != null
}

internal fun readSshAuthentication(methodName: String?, keyId: String?): SshAuthentication =
    SshAuthentication(
        method = SshAuthMethod.entries.firstOrNull { it.name == methodName } ?: SshAuthMethod.Password,
        keyId = keyId?.takeIf { it.isNotEmpty() },
    )

/**
 * The steps of connecting, in order: reaching the host and checking its host key, signing in with
 * the chosen method (a password or a passphrase for a protected key), then any questions the host
 * asks before it opens the session. [Failed] ends an attempt that could not finish; [Canceled]
 * ends one the person ended.
 */
internal enum class AuthStep {
    Connecting, HostKeyNew, HostKeyChanged, Password, Passphrase, SigningIn, Questions,
    Canceled, Failed,
}
