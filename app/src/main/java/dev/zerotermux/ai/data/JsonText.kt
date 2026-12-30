package dev.zerotermux.ai.data

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * The string at [key], or "" when it is absent, JSON null or not a string. org.json's optString
 * turns a JSON null into the text "null", and streaming services send `"content": null` in
 * every delta that carries only a tool call, which once filled the AI's reply with "null".
 */
internal fun JSONObject.text(key: String): String =
    if (isNull(key)) "" else (opt(key) as? String).orEmpty()

/**
 * Parses [raw] only when it is a single complete JSON object with only JSON whitespace
 * (space, tab, LF, CR) before or after it. Rejects any literal NUL before calling
 * `JSONTokener` because org.json conflates NUL with EOF (returning early with `more()`
 * false even when trailing bytes follow), while leaving valid `\u0000` JSON escapes
 * to decode normally for downstream command-character checks.
 */
internal fun parseStrictJsonObject(raw: String): JSONObject? {
    if (raw.indexOf('\u0000') >= 0) return null
    val trimmedStart = raw.trimStart { it == ' ' || it == '\t' || it == '\n' || it == '\r' }
    if (!trimmedStart.startsWith('{')) return null
    return try {
        val tokener = JSONTokener(trimmedStart)
        val value = tokener.nextValue()
        if (value !is JSONObject) return null
        while (tokener.more()) {
            val ch = tokener.next()
            if (ch != ' ' && ch != '\t' && ch != '\n' && ch != '\r') return null
        }
        value
    } catch (_: JSONException) {
        null
    }
}

/**
 * Returns the non-negative integer at [key], or null if absent, null, negative, fractional,
 * or non-numeric.
 */
internal fun JSONObject.nonNegativeInt(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    val value = opt(key) as? Number ?: return null
    if (value is Double || value is Float) {
        val d = value.toDouble()
        if (!d.isFinite() || d < 0.0 || d > Int.MAX_VALUE.toDouble() || d % 1.0 != 0.0) return null
        return d.toInt()
    }
    val l = value.toLong()
    return if (l in 0L..Int.MAX_VALUE.toLong()) l.toInt() else null
}
