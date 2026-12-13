package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpSshHost
import dev.zerotermux.mcp.McpSshSession

/**
 * The SSH-side operations the `ssh/` tools call. Implemented in the `app`
 * layer over `ssh/data/SshBackends` (host records) and the SSH transport; the
 * session it opens is then driven through [McpSessionOps] like any other.
 */
internal interface McpSshOps {
    /** Every saved host, including the read-only example entries the app shows. */
    suspend fun listHosts(): McpOpResult<List<McpSshHost>>

    /**
     * Opens a shell on [hostId] without user interaction. When the host needs a
     * password, key passphrase or host-key confirmation the app cannot supply
     * itself, the result is `McpFailReason.NeedsAuth` — the person completes
     * the sign-in on the device and retries.
     */
    suspend fun connect(hostId: String): McpOpResult<McpSshSession>
}
