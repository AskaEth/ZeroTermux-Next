package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.RemoteSystem
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.readSshAuthentication
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The saved-hosts JSON the SSH backend reads and writes. Older builds also persisted hosts
 * under the same entry shape, including `example-` ids the prototype used; decoding still
 * accepts them so old files keep working.
 *
 * Two forms share the entry shape: [encode]/[decode] persist everything this device recorded,
 * while [encodeForSync]/[decodeForSync] carry only what the person configured. The remote
 * system and the last connect time are per-device records — they never travel, so connecting
 * to a host cannot mark the synced configuration as changed, and a sync file written before
 * this split cannot smuggle its writer's records onto another device.
 */
internal object SshHostJson {

    fun encode(hosts: List<SshHost>): String = encode(hosts, deviceFields = true)

    /** The sync file's form: configured fields only, no per-device records. */
    fun encodeForSync(hosts: List<SshHost>): String = encode(hosts, deviceFields = false)

    private fun encode(hosts: List<SshHost>, deviceFields: Boolean): String {
        val data = JSONArray()
        hosts.forEach { entry ->
            val obj = JSONObject()
                .put("id", entry.id)
                .put("name", entry.name)
                .put("address", entry.address)
                .put("username", entry.username)
                .put("port", entry.port)
                .put("authentication", entry.authentication.method.name)
                .put("keyId", entry.authentication.keyId)
            if (deviceFields) {
                obj.put("systemId", entry.system?.id)
                    .put("systemName", entry.system?.prettyName)
                    .put("lastConnectedAt", entry.lastConnectedAt ?: JSONObject.NULL)
            }
            obj.put("hostKeyAlgorithm", entry.hostKey?.algorithm)
                .put("hostKeyFingerprint", entry.hostKey?.fingerprint)
            data.put(obj)
        }
        return data.toString()
    }

    /**
     * The stored or synced host list. A missing value reads as no hosts; text that is not
     * a JSON array throws [JSONException] so the caller can tell an empty store from an
     * unreadable one — answering corrupt data with an empty list would let the next save
     * overwrite it. Entries that are not usable hosts are still skipped one by one.
     */
    fun decode(text: String?): List<SshHost> = decode(text, deviceFields = true)

    /** Sync import reads only the configured fields; device records in the file are ignored. */
    fun decodeForSync(text: String?): List<SshHost> = decode(text, deviceFields = false)

    private fun decode(text: String?, deviceFields: Boolean): List<SshHost> {
        val data = JSONArray(text ?: "[]")
        return (0 until data.length()).mapNotNull { index ->
            val entry = data.optJSONObject(index) ?: return@mapNotNull null
            val id = entry.optString("id")
            val address = entry.optString("address")
            val username = entry.optString("username")
            val port = entry.optInt("port")
            if (id.isBlank() || address.isBlank() || username.isBlank() || port !in 1..65535) {
                return@mapNotNull null
            }
            SshHost(
                id,
                entry.optString("name", address),
                address,
                username,
                port,
                readSshAuthentication(
                    entry.optString("authentication"),
                    // Prototype example keys were never persisted; a saved reference is dead.
                    entry.optString("keyId").takeUnless { it.startsWith(EXAMPLE_PREFIX) },
                ),
                system = if (deviceFields) {
                    entry.optString("systemId").takeIf { it.isNotBlank() }
                        ?.let { RemoteSystem(it, entry.optString("systemName", it)) }
                } else {
                    null
                },
                lastConnectedAt = if (deviceFields) {
                    entry.optLong("lastConnectedAt", 0L).takeIf { it > 0L }
                } else {
                    null
                },
                hostKey = entry.optString("hostKeyFingerprint").takeIf { it.isNotBlank() }
                    ?.let { HostKey(entry.optString("hostKeyAlgorithm"), it) },
            )
        }
    }

    private const val EXAMPLE_PREFIX = "example-"
}
