package dev.zerotermux.ssh.data

import android.content.Context
import dev.zerotermux.ssh.SshHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONException

/**
 * The persisted SSH host list: the state flow the UI reads and the JSON in preferences.
 * Every write goes through [update], which applies its change to the latest list inside one
 * atomic step — callers on the main thread, connector callbacks and Default must not lose
 * each other's edits to a read-modify-write race.
 *
 * Hosts the retired prototype backend saved under its own storage migrate here once, on the
 * first read.
 */
internal class SshHostStore(
    private val storage: KeyValueStorage,
    private val legacyStorage: KeyValueStorage,
) {
    private val unreadableFlag = MutableStateFlow(false)
    private val state = MutableStateFlow(readHosts())
    private val lock = Any()

    /** The hosts as last read or written; safe to read from any thread. */
    val hosts: StateFlow<List<SshHost>> = state.asStateFlow()

    /**
     * True when the stored host JSON could not be decoded — corrupt data, not an empty
     * list. The in-memory hosts still work, but [update] stops persisting while it is
     * set: writing the loaded list would replace the unreadable data with whatever
     * happens to be in memory.
     */
    val storedHostsUnreadable: StateFlow<Boolean> = unreadableFlag.asStateFlow()

    /** Applies [change] to the latest list atomically and persists the result. */
    fun update(change: (List<SshHost>) -> List<SshHost>) {
        // A lock, not StateFlow.update: the persist must land inside the same atomic step as
        // the state write, or a losing CAS retry could store a list the flow never published.
        synchronized(lock) {
            val updated = change(state.value)
            if (updated != state.value) {
                state.value = updated
                if (!unreadableFlag.value) {
                    storage.putString(KEY_HOSTS, SshHostJson.encode(updated))
                }
            }
        }
    }

    /**
     * Points [hostId]'s key sign-in at [keyId]: when a fallback key was the one the server
     * accepted, it becomes the host's key so later connects try it first.
     */
    fun adoptKey(hostId: String, keyId: String) {
        update { list ->
            list.map {
                if (it.id == hostId && it.authentication.keyId != keyId) {
                    it.copy(authentication = it.authentication.copy(keyId = keyId))
                } else {
                    it
                }
            }
        }
    }

    private fun readHosts(): List<SshHost> {
        val saved = storage.getString(KEY_HOSTS)
        if (saved.isNullOrBlank()) return migrateLegacyHosts()
        return try {
            SshHostJson.decode(saved)
        } catch (e: JSONException) {
            // Corrupt, not absent: the flag reports it and the stored bytes stay put.
            unreadableFlag.value = true
            emptyList()
        }
    }

    private fun migrateLegacyHosts(): List<SshHost> {
        // The legacy file is disposable: unreadable content migrates as no hosts.
        val hosts = try {
            SshHostJson.decode(legacyStorage.getString(KEY_HOSTS))
        } catch (e: JSONException) {
            emptyList()
        }
            .filterNot { it.id.startsWith(EXAMPLE_PREFIX) }
            // The prototype's host keys were fabricated; carrying them over would make the
            // first real connection report a changed key instead of first trust.
            .map { it.copy(hostKey = null) }
        if (hosts.isEmpty()) return emptyList()
        storage.putString(KEY_HOSTS, SshHostJson.encode(hosts))
        return hosts
    }

    companion object {
        /** The preferences file the host list persists to. */
        const val PREFERENCES_NAME = "ssh_hosts"

        /** The retired prototype backend's preferences file, read once for migration. */
        const val LEGACY_PREFERENCES = "mock_ssh"

        private const val KEY_HOSTS = "hosts"
        private const val EXAMPLE_PREFIX = "example-"

        /**
         * A store over the app's persisted preferences. Each call reads the file once at
         * construction and never refreshes, so a caller wanting a current view builds one
         * per read — what the MCP server's host listing does. Writers that must stay
         * coherent with the interface's store use [shared] instead.
         */
        fun create(context: Context): SshHostStore = SshHostStore(
            PreferencesKeyValueStorage(
                context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
            ),
            PreferencesKeyValueStorage(
                context.applicationContext.getSharedPreferences(LEGACY_PREFERENCES, Context.MODE_PRIVATE),
            ),
        )

        @Volatile
        private var instance: SshHostStore? = null

        /**
         * The process-wide store: the SSH backend and the sync engine's host import share
         * one instance, so a synced host list is never stale for — or overwritten by — the
         * other writer's in-memory copy.
         */
        fun shared(context: Context): SshHostStore =
            instance ?: synchronized(this) {
                instance ?: create(context.applicationContext).also { instance = it }
            }
    }
}
