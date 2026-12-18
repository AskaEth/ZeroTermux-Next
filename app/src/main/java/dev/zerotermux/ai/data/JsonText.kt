package dev.zerotermux.ai.data

import org.json.JSONObject

/**
 * The string at [key], or "" when it is absent, JSON null or not a string. org.json's optString
 * turns a JSON null into the text "null", and streaming services send `"content": null` in
 * every delta that carries only a tool call, which once filled the AI's reply with "null".
 */
internal fun JSONObject.text(key: String): String =
    if (isNull(key)) "" else (opt(key) as? String).orEmpty()
