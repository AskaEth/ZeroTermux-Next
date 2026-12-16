package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpSshHost
import dev.zerotermux.mcp.McpSshHostDraft
import dev.zerotermux.mcp.McpSshKey
import dev.zerotermux.mcp.McpSshKeyDraft
import dev.zerotermux.mcp.McpSshSession

/**
 * The SSH-side operations the `ssh/` tools call. Implemented in the `app`
 * layer over `ssh/data/RealSshBackend` (host records), `ssh/data/SshKeyStore`
 * (keys) and the SSH transport; the session it opens is then driven through
 * [McpSessionOps] like any other.
 */
internal interface McpSshOps {
    /** Every saved host. */
    suspend fun listHosts(): McpOpResult<List<McpSshHost>>

    /**
     * Opens a shell on [hostId] without user interaction. When the host needs a
     * password, key passphrase or host-key confirmation the app cannot supply
     * itself, the result is `McpFailReason.NeedsAuth` — the person completes
     * the sign-in on the device and retries.
     */
    suspend fun connect(hostId: String): McpOpResult<McpSshSession>

    /** Creates or updates a saved SSH host. */
    suspend fun saveHost(draft: McpSshHostDraft): McpOpResult<McpSshHost>

    /** Deletes a saved SSH host and closes any live sessions on it. */
    suspend fun deleteHost(hostId: String): McpOpResult<Unit>

    /** Lists saved SSH keys without ever returning private key material or passphrases. */
    suspend fun listKeys(): McpOpResult<List<McpSshKey>>

    /** Generates, imports or renames an SSH key; private material stays on the device. */
    suspend fun saveKey(draft: McpSshKeyDraft): McpOpResult<McpSshKey>

    /** Deletes an SSH key and clears any host references to it. */
    suspend fun deleteKey(keyId: String): McpOpResult<Unit>
}
