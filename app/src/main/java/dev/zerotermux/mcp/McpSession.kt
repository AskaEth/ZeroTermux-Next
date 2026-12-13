package dev.zerotermux.mcp

import dev.zerotermux.access.AccessTarget

/** Which kind of session a [McpSession] is: a local environment shell or an SSH shell. */
internal enum class McpSessionKind(val wireName: String) {
    Environment("environment"),
    Ssh("ssh"),
    ;

    companion object {
        fun parse(value: String): McpSessionKind? = entries.firstOrNull { it.wireName == value }
    }
}

/**
 * One open terminal session as `sessions/list` reports it. [id] is the workspace key:
 * the environment session's numeric id or the SSH session's own id — the same key the
 * terminal workspace and the app layer use, so `sessions/` tools take it verbatim.
 * Exactly one of [environmentId] and [sshHostId] is set, matching [kind]; permission
 * checks resolve the target through them.
 */
internal data class McpSession(
    val id: String,
    val kind: McpSessionKind,
    val environmentId: Long?,
    val sshHostId: String?,
    val number: Int,
    val directory: String?,
    val title: String?,
    val lastCommand: String?,
    /** A foreground program still holding the terminal, such as an editor. */
    val runningProgram: String?,
    /** The exit status once the process ended; null while it runs. */
    val exitCode: Int?,
    /** SSH sessions only: "connected", "reconnecting", "disconnected" or "ended". */
    val connection: String?,
    val openedAt: Long?,
    val lastActiveAt: Long?,
) {
    /** The `AccessTarget` this session's operations are checked against. */
    val target: AccessTarget
        get() = when (kind) {
            McpSessionKind.Environment -> environmentId
                ?.let { AccessTarget.Environment(it) }
                ?: AccessTarget.None
            McpSessionKind.Ssh -> sshHostId
                ?.let { AccessTarget.SshHost(it) }
                ?: AccessTarget.None
        }
}

/**
 * What `sessions/run-command` returns once the command's end marker came back (or the
 * wait gave up). [output] is the lines the command added to the screen, like the
 * built-in AI's step output; [exitCode] is the status the marker's `$?` printed, null
 * when the marker never arrived.
 */
internal data class McpCommandResult(
    val exitCode: Int?,
    val output: List<String>,
    val timedOut: Boolean,
)

/**
 * Which MCP service a command runs for. Implementations mark it on screen the
 * same way the built-in AI marks its own commands, so the person can tell an
 * MCP-originated command from one they typed.
 */
internal data class McpCommandSource(
    val serviceId: String,
    val serviceName: String,
)

/** One stroke of `sessions/send-keys`: literal text or a named special key. */
internal sealed interface McpKeyStroke {
    data class Text(val text: String) : McpKeyStroke
    data class Key(val key: McpSpecialKey) : McpKeyStroke
}

/** The non-text keys `sessions/send-keys` understands, in their wire spelling. */
internal enum class McpSpecialKey(val wireName: String) {
    Enter("enter"),
    Escape("escape"),
    Tab("tab"),
    Backspace("backspace"),
    Delete("delete"),
    Up("up"),
    Down("down"),
    Left("left"),
    Right("right"),
    PageUp("page-up"),
    PageDown("page-down"),
    Home("home"),
    End("end"),
    CtrlC("ctrl-c"),
    CtrlD("ctrl-d"),
    CtrlZ("ctrl-z"),
    CtrlL("ctrl-l"),
    ;

    companion object {
        fun parse(value: String): McpSpecialKey? = entries.firstOrNull { it.wireName == value }
    }
}
