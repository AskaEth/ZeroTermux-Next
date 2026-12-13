package dev.zerotermux.mcp.data

import android.util.Log

/**
 * Where the protocol layer reports exceptions it deliberately answers with a
 * generic failure. The wire response stays vague on purpose — exception text can
 * carry paths and internals — but the failure must still reach logcat, so a
 * generic answer never means a silent one. Unit tests inject a recorder instead
 * of touching [Log].
 */
internal fun interface McpErrorLog {
    fun warn(message: String, error: Throwable)

    companion object {
        /** The production sink: one tag for everything the MCP layer reports. */
        val Logcat: McpErrorLog = McpErrorLog { message, error -> Log.w(TAG, message, error) }

        private const val TAG = "ZeroTermuxMcp"
    }
}
