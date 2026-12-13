package dev.zerotermux.plugins

import kotlinx.coroutines.flow.Flow

/**
 * The `ui.load` process of an open plugin page. The script may stay resident after its
 * answer and push `{"ui": ...}` lines; [updates] carries them until [close] ends the process,
 * which the page does when it leaves the screen (doc/plugins.md, "界面调用"). [close] returns
 * at once: the page may be leaving composition, so the owner ends the process on its own scope.
 */
internal interface PluginPageConnection {
    val updates: Flow<PluginUiUpdate>
    fun close()
}

/** What opening a plugin page produced: the parsed page with its `ui.load` answer, or why not. */
internal sealed interface PluginPageOpen {
    data class Ready(
        val page: PluginPage,
        /** `ui.load` values keyed by component id. */
        val values: Map<String, Any?>,
        /** Dynamic radio and multiselect options keyed by component id, replacing the file's. */
        val options: Map<String, List<PanelOption>>,
        /** Rows for the page's lists. */
        val items: List<PanelItem>,
        val message: String?,
        val connection: PluginPageConnection,
    ) : PluginPageOpen

    /** The environment cannot host the page's script right now. */
    data object Unsupported : PluginPageOpen

    /**
     * [message] is the script's own reason when it answered `ok: false`; [failure] names a
     * fault on the runtime's side (an unreadable page file, a crashed or timed-out script)
     * as a stable id for the problem report, and is null for the plugin's own refusal.
     */
    data class Failed(
        val message: String?,
        val failure: String?,
        /** The script's failure kind, for the reason text; null for a page file or a refusal. */
        val kind: ScriptFailureKind? = null,
    ) : PluginPageOpen
}

/** The only page action that reaches the script; the `event` field of `ui.event`. */
internal const val PLUGIN_PAGE_SUBMIT_EVENT = "submit"

/**
 * The `values` of a `ui.event` request: the component that submitted, the event kind, every
 * component's current value and, for a list row, that row's id as `item`.
 */
internal fun pluginPageEvent(component: String, values: Map<String, Any?>, item: String? = null): Map<String, Any?> =
    buildMap {
        put("component", component)
        put("event", PLUGIN_PAGE_SUBMIT_EVENT)
        put("values", values)
        if (item != null) put("item", item)
    }
