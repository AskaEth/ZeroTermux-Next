package dev.zerotermux.mcp

import org.json.JSONObject

/**
 * What a tool call produced. [Ok] maps to a `tools/call` result with `isError`
 * absent/false; [Err] maps to `isError: true` plus a structured error object so
 * clients can branch on [McpToolError.kind] without parsing prose. Tool-level
 * failures never surface as JSON-RPC errors — those are reserved for malformed
 * requests, unknown methods and unknown tool names.
 */
internal sealed interface McpToolResult {
    data class Ok(
        /** One-line human-readable summary for the `content` text block. */
        val text: String,
        /** Optional structured payload echoed as `structuredContent`. */
        val structured: JSONObject? = null,
    ) : McpToolResult

    data class Err(val error: McpToolError) : McpToolResult
}

/**
 * The four failure categories the task fixes for tool results. [Failed] carries a
 * [McpFailReason] so callers can tell "busy" from "unsupported" without reading text;
 * [detail] is an optional operator-facing sentence and must never contain exception
 * text, stack traces, file paths or secrets — operation implementations write it for
 * people, like the plugin protocol's own `error` field.
 */
internal sealed interface McpToolError {
    /** The service's permission does not cover this operation or target. */
    data object PermissionDenied : McpToolError

    /** The addressed object (environment, session, host, plugin, …) does not exist. */
    data class NotFound(val what: String) : McpToolError

    /** The person declined the confirmation the operation was waiting on. */
    data object UserDenied : McpToolError

    data class Failed(val reason: McpFailReason, val detail: String? = null) : McpToolError
}

/** Why an operation failed, coarse enough for a client to react to. */
internal enum class McpFailReason(val wireName: String) {
    /** The arguments themselves were wrong (bad path, unknown enum value, missing field). */
    InvalidArgument("invalid-argument"),

    /** The feature exists but this build or target cannot do it (e.g. env clone pending). */
    Unsupported("unsupported"),

    /** The object is busy: a session already runs a command, an install is in flight. */
    Busy("busy"),

    /** A prerequisite is missing: environment not running, catalog unreachable, not configured. */
    Unavailable("unavailable"),

    /** The operation did not finish inside its deadline. */
    Timeout("timeout"),

    /** Reading or writing device state failed. */
    Io("io"),

    /** The operation needs a sign-in or other input only the person can give on the device. */
    NeedsAuth("needs-auth"),

    /** Anything else; [McpToolError.Failed.detail] may say more. */
    Unknown("unknown"),
    ;
}

/** The wire form of [McpToolError] inside `structuredContent.error`. */
internal fun McpToolError.toJson(): JSONObject = when (this) {
    McpToolError.PermissionDenied -> JSONObject()
        .put("kind", "permission_denied")
    is McpToolError.NotFound -> JSONObject()
        .put("kind", "not_found")
        .put("what", what)
    McpToolError.UserDenied -> JSONObject()
        .put("kind", "user_denied")
    is McpToolError.Failed -> JSONObject()
        .put("kind", "failed")
        .put("reason", reason.wireName)
        .put("detail", detail ?: JSONObject.NULL)
}

/**
 * Result of an operation-interface call; the tool layer turns [Failed] into
 * [McpToolResult.Err] unchanged, so operation implementations answer in the same
 * vocabulary clients see.
 */
internal sealed interface McpOpResult<out T> {
    data class Ok<T>(val value: T) : McpOpResult<T>
    data class Failed(val error: McpToolError) : McpOpResult<Nothing>
}
