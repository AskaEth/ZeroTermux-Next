package dev.zerotermux.plugins.host.data

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Encoding, limits and decoding of the host-call wire format: one JSON request object
 * per line in, one JSON response object per line out. Requests are
 * `{"id", "call", "args"}`; responses are `{"id", "ok", "result" | "error"}`. The `id`
 * is echoed verbatim so concurrent calls can be matched; it may be a string, a number
 * or a boolean. Lines are capped at [MAX_LINE_BYTES] in both directions — the
 * transport truncates longer requests and reports them, and the channel checks the
 * encoded response size before writing.
 */
internal object PluginHostProtocol {

    /** Bytes one request or response line may occupy, newline excluded. */
    const val MAX_LINE_BYTES = 256 * 1024

    /**
     * Deepest request nesting allowed; org.json parses recursively, so an unbounded
     * document could overflow the stack. Same bound plugins' own parser uses.
     */
    private const val MAX_JSON_DEPTH = 100

    /** A decoded request line. */
    internal data class HostRequest(
        /** The echoed id: a string, number or boolean, null when the request carried none usable. */
        val id: Any?,
        val call: String,
        val args: Map<String, Any?>,
    )

    /** The outcome of [decodeRequest]. */
    internal sealed interface HostDecode {
        data class Request(val request: HostRequest) : HostDecode

        /** Not a usable request; [id] is echoed back when it could be recovered. */
        data class Invalid(val id: Any?, val detail: String) : HostDecode
    }

    /**
     * Decodes one request line. The `call` must be a non-empty string and `args` an
     * object when present; unknown fields are ignored. A line that is not a JSON
     * object, or whose `args` is not an object, is [HostDecode.Invalid].
     */
    fun decodeRequest(line: String): HostDecode {
        // plugins.data's parseJsonDocument is off-limits to this package (it is the
        // plugins feature's data layer), so the same strictness is kept locally: one
        // JSON value, bounded nesting, nothing around it.
        if (exceedsJsonDepth(line, MAX_JSON_DEPTH)) {
            return HostDecode.Invalid(null, "request nested too deeply")
        }
        val json = try {
            val tokener = JSONTokener(line)
            val value = tokener.nextValue()
            // JSONTokener.more() does not skip whitespace on Android, so the end of
            // input is probed with nextClean() like plugins.data's parser does.
            if (tokener.nextClean() != '\u0000') {
                return HostDecode.Invalid(null, "malformed request")
            }
            value
        } catch (e: Exception) {
            return HostDecode.Invalid(null, "malformed request")
        }
        if (json !is JSONObject) return HostDecode.Invalid(null, "malformed request")
        val id = scalarId(json)
        val call = json.opt("call") as? String
            ?: return HostDecode.Invalid(id, "missing call")
        if (call.isBlank()) return HostDecode.Invalid(id, "missing call")
        val argsValue = json.opt("args")
        val args = when {
            argsValue == null || argsValue == JSONObject.NULL -> emptyMap()
            argsValue is JSONObject -> argsValue.toStringMap()
            else -> return HostDecode.Invalid(id, "args is not an object")
        }
        return HostDecode.Request(HostRequest(id = id, call = call, args = args))
    }

    /** `{"id":…, "ok":true, "result":…}`; [result] must be a JSON-safe Kotlin value. */
    fun encodeResponse(id: Any?, result: Any?): String =
        JSONObject()
            .put("id", JSONObject.wrap(id))
            .put("ok", true)
            .put("result", JSONObject.wrap(result))
            .toString()

    /** `{"id":…, "ok":false, "error":…}`. */
    fun encodeError(id: Any?, message: String): String =
        JSONObject()
            .put("id", JSONObject.wrap(id))
            .put("ok", false)
            .put("error", message)
            .toString()

    /** The request's `id` when it is a string, number or boolean; anything else reads as absent. */
    private fun scalarId(json: JSONObject): Any? {
        val value = json.opt("id")
        return when (value) {
            null, JSONObject.NULL -> null
            is String, is Number, is Boolean -> value
            else -> null
        }
    }

    private fun JSONObject.toStringMap(): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        val keys = keys()
        while (keys.hasNext()) {
            val key = keys.next()
            map[key] = jsonToKotlin(get(key))
        }
        return map
    }

    private fun jsonToKotlin(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> value.toStringMap()
        is JSONArray -> (0 until value.length()).map { jsonToKotlin(value.get(it)) }
        else -> value
    }

    /**
     * Whether [text] nests `{`/`[` deeper than [maxDepth]. Brackets inside strings do
     * not count; the scan is a plain character pass, so it never recurses. Mirrors
     * plugins.data's exceedsJsonDepth, kept local because that helper is internal to
     * the plugins feature's data layer.
     */
    private fun exceedsJsonDepth(text: String, maxDepth: Int): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in text) {
            when {
                inString -> when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                c == '"' -> inString = true
                c == '{' || c == '[' -> {
                    depth++
                    if (depth > maxDepth) return true
                }
                c == '}' || c == ']' -> depth--
            }
        }
        return false
    }
}
