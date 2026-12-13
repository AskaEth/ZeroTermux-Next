package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.entry.PluginEntryTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The single pending plugin entry a launcher shortcut asked for. The trampoline
 * activity offers the decoded target here and forwards to MainActivity; the interface
 * collects [pending], consumes it and dispatches on the resolved launch — mirroring how
 * `ShortcutRequest` reaches the app through `model.shortcutRequest`, except the payload
 * type lives in `plugins.entry` so the data layer shares it.
 */
internal object PluginEntryRequests {

    private val _pending = MutableStateFlow<PluginEntryTarget?>(null)

    /** The target waiting to be launched, or null. Collect and [consume] it. */
    val pending: StateFlow<PluginEntryTarget?> = _pending.asStateFlow()

    /** Queues [target] for the next launch dispatch. */
    fun offer(target: PluginEntryTarget) {
        _pending.value = target
    }

    /** Returns the waiting target and clears it; a second call yields null. */
    fun consume(): PluginEntryTarget? = _pending.value.also { _pending.value = null }
}
