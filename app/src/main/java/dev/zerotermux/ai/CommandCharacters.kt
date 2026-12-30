package dev.zerotermux.ai

/**
 * The characters no AI command may contain, as the one rule every gate asks for: the reply
 * parser in `ai/data/AiApi.kt` rejects a reply whose command carries them (the model then has
 * to write a readable command), and the checks in `ReadOnlyCommands.kt` count them like control
 * characters. The rule is Unicode's categories that render nothing a person could compare with
 * what would run: control (Cc, which includes C0, DEL and the C1 range U+0080–U+009F), format
 * (Cf: zero-width spaces and joiners, the bidi controls behind Trojan Source CVE-2021-42574,
 * the byte-order mark, tag characters), surrogate (Cs), private use (Co), unassigned (Cn), and
 * the line and paragraph separators (Zl, Zp), which break the displayed line while the shell
 * reads them as ordinary letters. A carriage return is the one exception: it is the only
 * control character the confirmation bar can show, as ␍, and every approval mode asks before
 * such a command runs. Readable text of every script, including emoji, stays allowed, and so
 * do visible blanks such as U+00A0: they cannot hide content — the shell treats them as part
 * of one word, so a command built on them fails loudly instead of running something else.
 */
internal fun containsForbiddenCommandChars(command: String): Boolean {
    var index = 0
    while (index < command.length) {
        val codePoint = command.codePointAt(index)
        if (isForbiddenCommandChar(codePoint)) return true
        index += Character.charCount(codePoint)
    }
    return false
}

/**
 * Judged by code point, not by UTF-16 unit: an emoji is a surrogate pair, and only the
 * unpaired halves — invalid alone, and silently typed as `?` — are category Cs.
 */
private fun isForbiddenCommandChar(codePoint: Int): Boolean =
    codePoint != 0x0D && Character.getType(codePoint) in FORBIDDEN_COMMAND_CATEGORIES

/**
 * Validates and normalizes an AI `run_command` input according to the script input contract
 * without relaxing [containsForbiddenCommandChars] for shared callers:
 * - `\r\n` (CRLF) is normalized to `\n` (LF).
 * - `\n` (LF) and `\t` (TAB) are allowed as script data characters (both are routed through
 *   single-unit POSIX script submission, never typed literally into the PTY).
 * - Any bare `\r` (CR) is rejected even on a single line so it can never be forwarded as a
 *   key press to submit input early.
 * - All other control, format, surrogate, private-use, unassigned, and line/paragraph
 *   separator characters remain forbidden.
 */
internal fun normalizeAiCommandInput(raw: String): String? {
    if (raw.isEmpty()) return null
    val normalized = if ("\r\n" in raw) raw.replace("\r\n", "\n") else raw
    var index = 0
    while (index < normalized.length) {
        val codePoint = normalized.codePointAt(index)
        val allowedControl = codePoint == 0x0A || codePoint == 0x09
        if (!allowedControl && Character.getType(codePoint) in FORBIDDEN_COMMAND_CATEGORIES) {
            return null
        }
        index += Character.charCount(codePoint)
    }
    return normalized
}

/**
 * Whether [command] carries LF or TAB and must therefore be submitted via the single-unit
 * encoded script path rather than typed character-by-character into the PTY.
 */
internal fun requiresScriptSubmission(command: String): Boolean =
    '\n' in command || '\t' in command

internal const val MAX_PTY_SUBMISSION_BYTES = 3840
internal const val SCRIPT_CAP_MARKER_PREFIX = "__ZT_AI_CAP_"
internal const val SCRIPT_BEGIN_MARKER_PREFIX = "__ZT_AI_BEGIN_"
internal const val SCRIPT_END_MARKER_PREFIX = "__ZT_AI_END_"

/**
 * Encodes [script] into a single-line POSIX shell submission frame using built-in
 * `printf '%b'` and `command eval`, returning its UTF-8 bytes or null if the encoded frame
 * exceeds [MAX_PTY_SUBMISSION_BYTES] (staying under the 4096-byte N_TTY canonical line buffer).
 *
 * Literal LF, TAB, and backslashes are escaped for `printf %b`, single quotes are escaped
 * for POSIX single-quoting, and a trailing LF is ensured so trailing comments or heredocs
 * never swallow the end marker. A trailing `x` sentinel around `$(...)` preserves the exact
 * trailing LF when passed to `command eval`.
 */
internal fun buildPosixScriptFrame(script: String, suffix: String): ByteArray? {
    val normalized = if (script.endsWith("\n")) script else "$script\n"
    val escaped = escapeForPrintfB(normalized)
    val varName = scriptFrameVarName(suffix)
    val line = "printf '%s%s\\n' '$SCRIPT_BEGIN_MARKER_PREFIX' '$suffix'; " +
        "$varName=\$(printf '%b' '${escaped}x'); " +
        "command eval \"\${$varName%x}\"; " +
        "printf '\\n%s%s%d\\n' '$SCRIPT_END_MARKER_PREFIX' '$suffix' \"\$?\"; " +
        "unset -v $varName\r"
    val bytes = line.toByteArray(Charsets.UTF_8)
    return bytes.takeIf { it.size <= MAX_PTY_SUBMISSION_BYTES }
}

private fun scriptFrameVarName(suffix: String): String {
    val safe = buildString(suffix.length) {
        for (ch in suffix) {
            append(if (ch.isLetterOrDigit() || ch == '_') ch else '_')
        }
    }
    return "__zt_s_$safe"
}

private fun escapeForPrintfB(text: String): String = buildString(text.length + 16) {
    for (ch in text) {
        when (ch) {
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\t' -> append("\\t")
            '\'' -> append("'\\''")
            else -> append(ch)
        }
    }
}

private val FORBIDDEN_COMMAND_CATEGORIES = setOf(
    Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE,
    Character.UNASSIGNED, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
).map { it.toInt() }
