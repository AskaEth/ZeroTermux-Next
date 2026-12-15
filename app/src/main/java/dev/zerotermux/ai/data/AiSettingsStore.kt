package dev.zerotermux.ai.data

import android.content.SharedPreferences
import androidx.core.content.edit
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.ai.AiConnection
import dev.zerotermux.ai.AiFormat
import dev.zerotermux.ai.AiSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class AiSettingsStore(
    private val preferences: SharedPreferences,
    private val keys: AiKeyStore,
) {
    private val state = MutableStateFlow(read())
    val settings: StateFlow<AiSettings> = state.asStateFlow()

    fun setEnabled(enabled: Boolean) {
        preferences.edit { putBoolean("enabled", enabled) }
        state.value = state.value.copy(enabled = enabled)
    }

    fun setSendContext(send: Boolean) {
        preferences.edit { putBoolean("send_context", send) }
        state.value = state.value.copy(sendContext = send)
    }

    fun setApproval(approval: AiApproval) {
        preferences.edit { putString("approval", approval.name) }
        state.value = state.value.copy(approval = approval)
    }

    fun removeConnection() {
        preferences.edit {
            remove("format")
            remove("address")
            remove("model")
            remove("api_key_set")
            remove("context_length")
        }
        keys.clear()
        state.value = state.value.copy(connection = null)
    }

    /**
     * Saves the connection; [apiKey] replaces the stored key when given, and an empty field keeps
     * the stored one. [AiConnection.apiKeySet] is re-derived from the key store, not trusted.
     * A null [AiConnection.contextLength] keeps the learned length while format, address and
     * model are unchanged — the length belongs to the model, so any of them changing drops it.
     */
    fun saveConnection(connection: AiConnection, apiKey: String?) {
        if (!apiKey.isNullOrBlank()) keys.save(apiKey)
        val prior = state.value.connection
        val learned = connection.contextLength ?: prior?.contextLength?.takeIf {
            prior.format == connection.format &&
                prior.address == connection.address &&
                prior.model == connection.model
        }
        val effective = connection.copy(contextLength = learned)
        preferences.edit {
            putString("format", connection.format.name)
            putString("address", connection.address)
            putString("model", connection.model)
            remove("api_key_set")
            if (learned != null) putInt("context_length", learned) else remove("context_length")
        }
        state.value = state.value.copy(connection = effective.copy(apiKeySet = keys.hasStoredKey()))
    }

    /**
     * Records a context length the service reported for [connection]'s model — called by the
     * real backend once per model. It only lands while the saved connection still is that
     * model: a length learned for a session's own model switch must not leak into settings.
     */
    fun learnContextLength(connection: AiConnection, limit: Int) {
        val current = state.value.connection ?: return
        if (current.format != connection.format ||
            current.address != connection.address ||
            current.model != connection.model ||
            current.contextLength == limit
        ) {
            return
        }
        preferences.edit { putInt("context_length", limit) }
        state.value = state.value.copy(connection = current.copy(contextLength = limit))
    }

    private fun read(): AiSettings {
        val format = AiFormat.entries.firstOrNull { it.name == preferences.getString("format", null) }
        val address = preferences.getString("address", null)
        val connection = if (format != null && address != null) {
            AiConnection(
                format = format,
                address = address,
                model = preferences.getString("model", "").orEmpty(),
                apiKeySet = keys.hasStoredKey(),
                contextLength = preferences.getInt("context_length", -1).takeIf { it > 0 },
            )
        } else {
            null
        }
        return AiSettings(
            enabled = preferences.getBoolean("enabled", false),
            connection = connection,
            sendContext = preferences.getBoolean("send_context", true),
            approval = AiApproval.entries.firstOrNull { it.name == preferences.getString("approval", null) }
                ?: AiApproval.ReadOnly,
        )
    }
}
