package dev.zerotermux.plugins.host

/**
 * The two reserved channel calls that are not phone capabilities. Both are interfaces
 * only in this round: the plugin-dependency task wires [PluginCallForwarder] and the
 * secrets task wires [PluginSecretProvider]. Until then the calls answer "not
 * available".
 */

/**
 * Handles a `call` request: runs [operationId] — a public operation another plugin
 * exposes — on behalf of the requesting plugin. [args] is the request's `args.args`
 * object (empty when absent). The return value is sent back as the call's `result`;
 * throw [HostCallException] for a refusal the script should see.
 */
internal fun interface PluginCallForwarder {
    suspend fun forward(pluginId: String, operationId: String, args: Map<String, Any?>): Any?
}

/**
 * Reads one secret by name for a `secret.get` request. Returns null when no such
 * secret exists; the value itself is sent back as the call's `result` and must never
 * be logged. Throw [HostCallException] when the read is refused.
 */
internal fun interface PluginSecretProvider {
    suspend fun secret(name: String): String?
}
