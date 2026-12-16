package dev.zerotermux.mcp

/** One saved SSH host as `ssh/list` and `ssh/save` report it. */
internal data class McpSshHost(
    val id: String,
    val name: String,
    val address: String,
    val username: String,
    val port: Int,
    /** "password" or "key". */
    val authMethod: String = "password",
    /** Selected [McpSshKey.id] when [authMethod] is "key"; null otherwise. */
    val keyId: String? = null,
    /** The host's system name once known, e.g. "Ubuntu 24.04"; null before first connect. */
    val systemPrettyName: String?,
    val lastConnectedAt: Long?,
)

/** Input for creating or updating an SSH host via `ssh/save`. */
internal data class McpSshHostDraft(
    /** Existing host id to update, or null to create a new host. */
    val id: String? = null,
    val name: String? = null,
    val address: String,
    val username: String,
    val port: Int = 22,
    /** "password" or "key". */
    val authMethod: String = "password",
    val keyId: String? = null,
)

/**
 * One saved SSH key as `ssh/keys` and `ssh/save-key` report it.
 * Private key material and passphrases never leave the device.
 */
internal data class McpSshKey(
    val id: String,
    val name: String,
    /** "ed25519", "ecdsa-p384" or "rsa". */
    val type: String,
    /** "generated" or "imported". */
    val origin: String,
    val hasPassphrase: Boolean,
    val publicKey: String,
    val fingerprint: String,
    val usedBy: List<String>,
    val createdAt: Long,
)

/** Input for generating, importing or renaming an SSH key via `ssh/save-key`. */
internal data class McpSshKeyDraft(
    /** Existing key id to rename, or null to generate/import a new key. */
    val id: String? = null,
    val name: String,
    /** Algorithm when generating: "ed25519", "ecdsa-p384" or "rsa". */
    val type: String? = null,
    /** OpenSSH or PEM private key text when importing; null to generate. */
    val privateKey: String? = null,
    val passphrase: String? = null,
)

/** One open SSH shell; [sessionKey] is the workspace key `sessions/` tools use. */
internal data class McpSshSession(
    val sessionKey: String,
    val hostId: String,
    val number: Int,
    /** "connected", "reconnecting", "disconnected" or "ended". */
    val connection: String,
    val openedAt: Long,
)
