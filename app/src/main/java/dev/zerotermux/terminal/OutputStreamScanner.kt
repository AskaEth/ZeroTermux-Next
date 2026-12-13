package dev.zerotermux.terminal

/**
 * Scans a terminal output stream just far enough to answer the two questions the session
 * fan-out asks of it: whether the stream sits on a clean unit boundary right now — a
 * position a replayed snapshot may safely start from — and where the full resets (RIS,
 * DECSTR) land, so history older than the last reset can be dropped without losing state.
 *
 * It is a state machine over the byte stream, not a terminal emulator: it tracks only
 * which construct the parser is inside — ground, an escape sequence, a CSI, or a string
 * sequence (OSC, DCS, SOS, PM, APC) — plus how many UTF-8 continuation bytes are still
 * owed, so a multi-byte character is never split at a boundary. 8-bit C1 controls are
 * treated as UTF-8 text, matching UTF-8-mode terminals; a session that emits raw C1
 * controls may get a slightly conservative boundary answer, which only ever shortens
 * retained history, never corrupts the stream itself.
 *
 * The scanner never alters or delays the bytes it sees; it only informs journal trimming.
 */
internal class OutputStreamScanner {

    private enum class Mode { Ground, Escape, Csi, String }

    private enum class StringKind { Osc, Dcs, Sos, Pm, Apc }

    private var mode = Mode.Ground
    private var stringKind = StringKind.Osc
    private var stringEsc = false
    private var escapeIntermediate = false
    private var csiHasParams = false
    private var csiIntermediate = 0
    private var csiIntermediateCount = 0
    private var utf8Left = 0

    /**
     * True when the next byte starts a fresh unit: no escape sequence or string is open
     * and no UTF-8 character is half consumed. Journal entries record this at their start
     * so a snapshot's head can be aligned to a real boundary.
     */
    val isClean: Boolean get() = mode == Mode.Ground && utf8Left == 0

    /**
     * Feeds [bytes], advancing the parser. [onReset] fires with the offset just past each
     * complete RIS (`ESC c`) or DECSTR (`CSI ! p`) — positions where a brand-new emulator
     * holds exactly the session's state, making everything before them dead history.
     */
    fun feed(bytes: ByteArray, onReset: (Int) -> Unit = {}) {
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i].toInt() and 0xFF
            when (mode) {
                Mode.Ground -> when {
                    utf8Left > 0 -> {
                        if (b in 0x80..0xBF) {
                            utf8Left--
                            i++
                        } else {
                            // A non-continuation byte ends the character early; reprocess it.
                            utf8Left = 0
                        }
                    }
                    b == ESC -> {
                        mode = Mode.Escape
                        escapeIntermediate = false
                        i++
                    }
                    b < 0x80 -> i++ // C0 controls, DEL and printable ASCII are all ground-safe.
                    b <= 0xDF -> {
                        utf8Left = 1
                        i++
                    }
                    b <= 0xEF -> {
                        utf8Left = 2
                        i++
                    }
                    b <= 0xF4 -> {
                        utf8Left = 3
                        i++
                    }
                    else -> i++ // 0xF5-0xFF and stray continuations are just text.
                }
                Mode.Escape -> when {
                    b == ESC -> {
                        i++
                    }
                    b in 0x20..0x2F -> {
                        // Intermediates mean this is not bare `ESC c` — `ESC ( c` designates
                        // a charset and must not count as a reset.
                        escapeIntermediate = true
                        i++
                    }
                    b == LEFT_BRACKET -> {
                        mode = Mode.Csi
                        csiHasParams = false
                        csiIntermediate = 0
                        csiIntermediateCount = 0
                        i++
                    }
                    b == RIGHT_BRACKET -> {
                        enterString(StringKind.Osc)
                        i++
                    }
                    b == 'P'.code -> {
                        enterString(StringKind.Dcs)
                        i++
                    }
                    b == 'X'.code -> {
                        enterString(StringKind.Sos)
                        i++
                    }
                    b == CARET -> {
                        enterString(StringKind.Pm)
                        i++
                    }
                    b == UNDERSCORE -> {
                        enterString(StringKind.Apc)
                        i++
                    }
                    b in 0x30..0x7E -> {
                        i++
                        // RIS is exactly `ESC c` with no intermediates.
                        if (b == 'c'.code && !escapeIntermediate) onReset(i)
                        mode = Mode.Ground
                    }
                    b == CAN || b == SUB -> {
                        mode = Mode.Ground
                        i++
                    }
                    b < 0x20 -> i++ // C0 inside an escape executes and the sequence continues.
                    else -> {
                        mode = Mode.Ground
                        i++
                    }
                }
                Mode.Csi -> when {
                    b == ESC -> {
                        mode = Mode.Escape
                        escapeIntermediate = false
                        i++
                    }
                    b == CAN || b == SUB -> {
                        mode = Mode.Ground
                        csiHasParams = false
                        csiIntermediate = 0
                        csiIntermediateCount = 0
                        i++
                    }
                    b in 0x30..0x3F -> {
                        csiHasParams = true
                        i++
                    }
                    b in 0x20..0x2F -> {
                        csiIntermediate = b
                        csiIntermediateCount++
                        i++
                    }
                    b in 0x40..0x7E -> {
                        i++
                        // DECSTR is exactly CSI ! p: no parameters, one '!' intermediate, 'p' final.
                        if (b == 'p'.code && !csiHasParams &&
                            csiIntermediateCount == 1 && csiIntermediate == '!'.code
                        ) {
                            onReset(i)
                        }
                        mode = Mode.Ground
                        csiHasParams = false
                        csiIntermediate = 0
                        csiIntermediateCount = 0
                    }
                    b < 0x20 -> i++
                    else -> {
                        mode = Mode.Ground
                        csiHasParams = false
                        csiIntermediate = 0
                        csiIntermediateCount = 0
                        i++
                    }
                }
                Mode.String -> when {
                    stringEsc -> {
                        stringEsc = false
                        if (b == BACKSLASH) {
                            mode = Mode.Ground
                        }
                        i++
                    }
                    b == ESC -> {
                        stringEsc = true
                        i++
                    }
                    stringKind == StringKind.Osc && b == BEL -> {
                        mode = Mode.Ground
                        i++
                    }
                    else -> i++
                }
            }
        }
    }

    private fun enterString(kind: StringKind) {
        mode = Mode.String
        stringKind = kind
        stringEsc = false
    }

    private companion object {
        const val ESC = 0x1B
        const val CAN = 0x18
        const val SUB = 0x1A
        const val BEL = 0x07
        const val LEFT_BRACKET = 0x5B // '['
        const val RIGHT_BRACKET = 0x5D // ']'
        const val CARET = 0x5E // '^'
        const val UNDERSCORE = 0x5F // '_'
        const val BACKSLASH = 0x5C // '\'
    }
}
