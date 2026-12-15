package dev.zerotermux.remote.data

import dev.zerotermux.access.PairedBrowser
import org.json.JSONObject

/**
 * The wire shape of the remote API: DTO fields travel under their Kotlin names, enums as
 * their `name` strings, absent values as JSON null. Field names are part of the interface
 * contract in doc/remote-access.md.
 */
internal object RemoteJson {

    fun browser(browser: PairedBrowser): JSONObject = JSONObject()
        .put("id", browser.id)
        .put("name", browser.displayName)
        .put("pairedAt", browser.pairedAt)
        .put("lastAccessAt", browser.lastAccessAt ?: JSONObject.NULL)

    /** `{"error":{"kind": ...}}` plus any endpoint-specific extras inside `error`. */
    fun error(kind: String, detail: JSONObject.() -> Unit = {}): JSONObject =
        JSONObject().put(
            "error",
            JSONObject().put("kind", kind).also(detail),
        )
}
