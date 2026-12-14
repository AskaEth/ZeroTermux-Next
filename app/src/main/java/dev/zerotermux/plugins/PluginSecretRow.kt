package dev.zerotermux.plugins

/** Whether a declared plugin secret has a usable stored value. */
internal enum class PluginSecretState { Saved, NotSet, Unreadable }

/**
 * One `contributes.secrets` declaration as the detail page lists it. The value itself never
 * reaches the interface; only [state] does.
 */
internal data class PluginSecretRow(
    val name: String,
    val description: LocalizedText,
    val state: PluginSecretState,
)
