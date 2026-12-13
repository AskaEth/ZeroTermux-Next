package dev.zerotermux.remote.data

import dev.zerotermux.access.PairedBrowser
import dev.zerotermux.remote.RemoteEnvironment
import dev.zerotermux.remote.RemoteSession
import org.json.JSONObject

/**
 * The wire shape of the remote API: DTO fields travel under their Kotlin names, enums as
 * their `name` strings, absent values as JSON null. Field names are part of the interface
 * contract in doc/remote-access.md.
 */
internal object RemoteJson {

    fun environment(environment: RemoteEnvironment): JSONObject = JSONObject()
        .put("id", environment.id)
        .put("name", environment.name)
        .put("distribution", environment.distribution)
        .put("runtime", environment.runtime)
        .put("status", environment.status)
        .put("storage", environment.storage)
        .put("startedAt", environment.startedAt ?: JSONObject.NULL)
        .put("lastUsedAt", environment.lastUsedAt ?: JSONObject.NULL)
        .put("failure", environment.failure?.name ?: JSONObject.NULL)
        .put(
            "install",
            environment.install?.let { install ->
                JSONObject()
                    .put("state", install.state.name)
                    .put("phase", install.phase ?: JSONObject.NULL)
            } ?: JSONObject.NULL,
        )
        .put("filesReady", environment.filesReady)

    fun session(session: RemoteSession): JSONObject = JSONObject()
        .put("id", session.id)
        .put("environmentId", session.environmentId)
        .put("number", session.number)
        .put("directory", session.directory)
        .put("title", session.title ?: JSONObject.NULL)
        .put("lastCommand", session.lastCommand ?: JSONObject.NULL)
        .put("lastActiveAt", session.lastActiveAt)
        .put("runningProgram", session.runningProgram ?: JSONObject.NULL)
        .put("exitCode", session.exitCode ?: JSONObject.NULL)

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
