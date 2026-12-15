package dev.zerotermux.plugins.data

import android.content.SharedPreferences
import androidx.core.content.edit
import dev.zerotermux.plugins.CONTRIBUTION_ID
import dev.zerotermux.plugins.isPluginId
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.Base64

/**
 * Per-plugin secret storage: every installed plugin gets its own keyspace of named string
 * values (API keys, passwords) that its scripts read through the host channel's
 * `secret.get` while the interface only ever reports "set" or "not set" to the UI.
 *
 * Values are sealed with [PluginSecretSealer] — in production the Android Keystore sealer
 * the SSH private keys and the AI key use — so the stored copy is useless outside this
 * app. Names follow the contribution-id rule and entries are keyed by plugin id, so a
 * plugin update keeps its secrets while [deletePlugin] removes the whole keyspace when
 * the plugin is uninstalled.
 *
 * Secrets never enter sync files, logs or problem reports. [read] serves the host
 * channel only; when the Keystore key is gone it throws [PluginSecretUnreadable] rather
 * than reporting the secret as unset.
 */
internal interface PluginSecrets {
    /** Names of [pluginId]'s secrets whose stored value opens — the "set" names the UI lists. */
    fun names(pluginId: String): Set<String>

    /** Names stored for [pluginId] that can no longer be opened; they need to be entered again. */
    fun unreadable(pluginId: String): Set<String>

    /** Whether a readable value is stored under [name]; stored-but-broken counts as not set. */
    fun has(pluginId: String, name: String): Boolean

    /**
     * The secret's value, or null when none is stored.
     *
     * @throws PluginSecretUnreadable when a value is stored but cannot be opened — the
     * Keystore key was lost or the stored copy is damaged. Callers must not treat that
     * as "not set".
     */
    fun read(pluginId: String, name: String): String?

    /** Stores [value] under [name]; null or empty removes it. A sealing failure propagates. */
    fun write(pluginId: String, name: String, value: String?)

    /** Removes [name] from [pluginId]'s keyspace; an absent name is a no-op. */
    fun delete(pluginId: String, name: String)

    /**
     * Removes [pluginId]'s whole keyspace — the entry point the uninstall flow calls once
     * the plugin's files are gone. Plugin updates never call it: secrets are keyed by
     * plugin id, not version, so they survive an update.
     */
    fun deletePlugin(pluginId: String)
}

/** A stored plugin secret cannot be opened; it has to be entered again before use. */
internal class PluginSecretUnreadable(pluginId: String, name: String, cause: Throwable) :
    Exception("plugin '$pluginId' secret '$name' cannot be opened", cause)

/**
 * Seals secret bytes so the stored copy is useless outside this app. Production wires the
 * Android Keystore sealer the SSH and AI keys use (`ssh/data/AndroidKeyStoreSealer`,
 * under [AndroidPluginSecrets.SECRETS_ALIAS]) through the app layer: plugins cannot
 * reference ssh types (doc/ARCHITECTURE.md, constraint 4), so the composition root adapts
 * it to this shape. Unit tests substitute an in-memory implementation.
 */
internal interface PluginSecretSealer {
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray
}

/** String storage [AndroidPluginSecrets] persists through, so tests can substitute memory. */
internal interface PluginSecretStorage {
    /** Every entry; the backing file holds only the `<pluginId>/<name>` strings this class wrote. */
    fun all(): Map<String, String>
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

internal class PreferencesPluginSecretStorage(
    private val preferences: SharedPreferences,
) : PluginSecretStorage {
    override fun all(): Map<String, String> =
        preferences.all.mapNotNull { (key, value) -> (value as? String)?.let { key to it } }.toMap()

    override fun get(key: String): String? = preferences.getString(key, null)

    override fun put(key: String, value: String) {
        preferences.edit { putString(key, value) }
    }

    override fun remove(key: String) {
        preferences.edit { remove(key) }
    }
}

internal class AndroidPluginSecrets(
    private val storage: PluginSecretStorage,
    private val sealer: PluginSecretSealer,
) : PluginSecrets {
    constructor(preferences: SharedPreferences, sealer: PluginSecretSealer) : this(
        PreferencesPluginSecretStorage(preferences),
        sealer,
    )

    override fun names(pluginId: String): Set<String> {
        checkPluginId(pluginId)
        return stored(pluginId).filterValues { opens(it) }.keys
    }

    override fun unreadable(pluginId: String): Set<String> {
        checkPluginId(pluginId)
        return stored(pluginId).filterValues { !opens(it) }.keys
    }

    override fun has(pluginId: String, name: String): Boolean {
        check(pluginId, name)
        val encoded = storage.get(key(pluginId, name)) ?: return false
        return opens(encoded)
    }

    override fun read(pluginId: String, name: String): String? {
        check(pluginId, name)
        val encoded = storage.get(key(pluginId, name)) ?: return null
        val sealed = try {
            Base64.getDecoder().decode(encoded)
        } catch (e: IllegalArgumentException) {
            throw PluginSecretUnreadable(pluginId, name, e)
        }
        val plain = try {
            sealer.open(sealed)
        } catch (e: Exception) {
            throw PluginSecretUnreadable(pluginId, name, e)
        }
        return String(plain, Charsets.UTF_8)
    }

    override fun write(pluginId: String, name: String, value: String?) {
        check(pluginId, name)
        if (value.isNullOrEmpty()) {
            storage.remove(key(pluginId, name))
            return
        }
        val sealed = Base64.getEncoder().encodeToString(
            sealer.seal(value.toByteArray(Charsets.UTF_8)),
        )
        storage.put(key(pluginId, name), sealed)
    }

    override fun delete(pluginId: String, name: String) {
        check(pluginId, name)
        storage.remove(key(pluginId, name))
    }

    override fun deletePlugin(pluginId: String) {
        checkPluginId(pluginId)
        val prefix = "$pluginId/"
        storage.all().keys.filter { it.startsWith(prefix) }.forEach { storage.remove(it) }
    }

    /**
     * The plugin's stored entries as name → encoded blob. Only well-formed secret names
     * count, so a foreign key that happens to share the plugin's prefix is never listed.
     */
    private fun stored(pluginId: String): Map<String, String> {
        val prefix = "$pluginId/"
        val result = LinkedHashMap<String, String>()
        storage.all().forEach { (key, value) ->
            if (key.startsWith(prefix)) {
                val name = key.removePrefix(prefix)
                if (CONTRIBUTION_ID.matches(name)) result[name] = value
            }
        }
        return result
    }

    private fun opens(encoded: String): Boolean {
        val sealed = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return try {
            sealer.open(sealed)
            true
        } catch (_: GeneralSecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: IllegalStateException) {
            false
        } catch (_: IOException) {
            false
        } catch (_: ProviderException) {
            false
        }
    }

    private fun key(pluginId: String, name: String) = "$pluginId/$name"

    private fun check(pluginId: String, name: String) {
        checkPluginId(pluginId)
        checkSecretName(name)
    }

    private fun checkPluginId(pluginId: String) {
        require(isPluginId(pluginId)) { "not a plugin id: $pluginId" }
    }

    private fun checkSecretName(name: String) {
        require(CONTRIBUTION_ID.matches(name)) { "not a secret name: $name" }
    }

    companion object {
        /** The SharedPreferences file the app layer opens for [AndroidPluginSecrets]. */
        const val PREFERENCES = "plugin_secrets"

        /** The Android Keystore alias the app layer's sealer seals plugin secrets under. */
        const val SECRETS_ALIAS = "dev.zerotermux.plugins.secrets"
    }
}
