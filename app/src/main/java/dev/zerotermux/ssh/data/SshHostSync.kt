package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.hasSameEndpointAs

/**
 * The host list's sync-file half, shared by [RealSshBackend] and the process-wide sync
 * service: export encodes the persisted hosts without their device fields, and import
 * decodes the remote array and merges it over the store atomically. Both callers then
 * drop the credentials of hosts whose endpoint changed or that are gone — the remembered
 * password here through the returned pair, the parked sign-in connection through the
 * backend's own watcher.
 */
internal object SshHostSync {

    /**
     * The persisted hosts as the sync file's `sshHosts` array; the probed remote system and
     * the last connect time stay local so they cannot mark the synced configuration as changed.
     */
    fun export(hosts: List<SshHost>, storedUnreadable: Boolean): String {
        // An unreadable store reads as no hosts; exporting that would sync a deletion.
        check(!storedUnreadable) { "the stored host list is unreadable" }
        return SshHostJson.encodeForSync(hosts)
    }

    /**
     * Replaces the host list with the synced [json]; the remote list wins for every configured
     * field, including each host's trusted host key — the same server presents the same key on
     * every device. The synced entries carry no device records, so a host keeps what this
     * device already recorded for the same id — but only while the endpoint is unchanged,
     * the same rule [RealSshBackend.save] applies: the probed system and last connect describe
     * the server they were read from, not the id. A synced `keyId` that names no key this device
     * holds is dropped: the reference would dangle while key sync is off or the key was
     * never exchanged.
     *
     * Returns the previous and the imported lists so the caller can clear credentials for
     * hosts the merge removed or whose endpoint changed.
     */
    fun import(
        hostStore: SshHostStore,
        keyStore: SshKeyStore,
        json: String,
    ): Pair<List<SshHost>, List<SshHost>> {
        val decoded = SshHostJson.decodeForSync(json)
        // A synced keyId resolves only while this device holds the key: key sync being off
        // or the key simply absent would leave a reference no sign-in can use, so it is
        // dropped and the host asks for a sign-in method again.
        val localKeyIds = keyStore.keys.value.mapTo(HashSet()) { it.id }
        var previousHosts: List<SshHost> = emptyList()
        var imported: List<SshHost> = emptyList()
        hostStore.update { current ->
            previousHosts = current
            val localById = current.associateBy { it.id }
            imported = decoded.map { entry ->
                val synced = if (entry.authentication.keyId != null &&
                    entry.authentication.keyId !in localKeyIds
                ) {
                    entry.copy(authentication = entry.authentication.copy(keyId = null))
                } else {
                    entry
                }
                localById[synced.id]?.let { local ->
                    if (local.address.equals(synced.address, ignoreCase = true) && local.port == synced.port) {
                        synced.copy(system = local.system, lastConnectedAt = local.lastConnectedAt)
                    } else {
                        synced
                    }
                } ?: synced
            }
            imported
        }
        return previousHosts to imported
    }
}
