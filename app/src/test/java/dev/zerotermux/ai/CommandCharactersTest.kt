package dev.zerotermux.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The character rule every command gate asks for: what a command may never contain. */
class CommandCharactersTest {

    @Test
    fun unreadableCharactersAreForbidden() {
        // Written as escapes: the characters themselves have no glyph worth reading here.
        val forbidden = listOf(
            "\u0000", "\u001F",             // C0 controls
            "\u007F",                       // DEL
            "\u0085", "\u009F",             // C1 controls, U+0080–U+009F
            "\u200B", "\u200C", "\u200D",   // zero-width space, non-joiner, joiner
            "\u00AD", "\u200F",             // soft hyphen, right-to-left mark
            "\u202E", "\u2066",             // bidi override and isolate (Trojan Source)
            "\uFEFF", "\uE0001",            // byte-order mark, a tag character
            "\u0378",                       // unassigned
            "\uE000",                       // private use
            "\uD800", "\uDC00",             // unpaired surrogates
            "\u2028", "\u2029",             // line and paragraph separators
        )
        forbidden.forEach { char -> assertTrue("$char escaped the rule", containsForbiddenCommandChars(char)) }
        // The same characters hide inside longer commands, not only alone.
        assertTrue(containsForbiddenCommandChars("ls\u200B -la"))
        assertTrue(containsForbiddenCommandChars("echo done\u202E"))
    }

    @Test
    fun readableCharactersAndTheCarriageReturnAreAllowed() {
        val allowed = listOf(
            "ls -la",
            "\r",             // the one exception: the confirmation bar draws it
            "你好",
            "\u00E9\u0301",  // a letter and its combining mark
            "\uFE0F",         // a variation selector
            "\u00A0\u3000",  // visible blanks
            "\uD83D\uDE04",  // emoji: a surrogate pair is one readable code point
        )
        allowed.forEach { text -> assertFalse("$text was forbidden", containsForbiddenCommandChars(text)) }
    }

    @Test
    fun sharedRuleStillForbidsNewlineAndTabWhileScriptContractDistinguishesThem() {
        assertTrue(containsForbiddenCommandChars("echo a\necho b"))
        assertTrue(containsForbiddenCommandChars("echo\ta"))
        // Shared MCP/confirmation rule still allows CR on single line.
        assertFalse(containsForbiddenCommandChars("ls\rid_rsa"))

        assertEquals("echo a\necho b", normalizeAiCommandInput("echo a\necho b"))
        assertEquals("echo a\necho b", normalizeAiCommandInput("echo a\r\necho b"))
        assertEquals("cat <<'EOF'\n\t你好 😀\nEOF", normalizeAiCommandInput("cat <<'EOF'\r\n\t你好 😀\r\nEOF"))
        assertEquals("echo\thello", normalizeAiCommandInput("echo\thello"))

        assertTrue(requiresScriptSubmission("echo a\necho b"))
        assertTrue(requiresScriptSubmission("echo\thello"))
        assertFalse(requiresScriptSubmission("echo hello"))

        // Bare CR is rejected even on a single line so it never submits input early.
        assertEquals(null, normalizeAiCommandInput("ls\rid_rsa"))
        assertEquals(null, normalizeAiCommandInput("echo a\recho b\necho c"))
        assertEquals(null, normalizeAiCommandInput("echo a\necho b\u200B"))
        assertEquals(null, normalizeAiCommandInput("echo a\necho b\u202E"))
        assertEquals(null, normalizeAiCommandInput(""))
    }

    @Test
    fun posixScriptFrameEscapesControlCharsAndEnforcesByteBudget() {
        val script = "printf '%s\\t%s\\n' 'a' \"b\" '\$HOME' '你好'\t# c"
        val frameBytes = buildPosixScriptFrame(script, "1_tok_")!!
        val frame = String(frameBytes, Charsets.UTF_8)
        assertTrue(frameBytes.size <= MAX_PTY_SUBMISSION_BYTES)
        assertFalse("Physical frame must not contain literal LF", '\n' in frame)
        assertFalse("Physical frame must not contain literal TAB", '\t' in frame)
        assertTrue("Physical frame must end with CR", frame.endsWith("\r"))
        assertTrue(frame.contains("printf '%b'"))
        assertTrue(frame.contains("command eval"))

        // Single-quote expansion (each ' becomes '\'' = 4 bytes) triggers exact UTF-8 frame cap.
        val oversizedQuotes = "'".repeat(1000) + "\necho end"
        assertEquals(null, buildPosixScriptFrame(oversizedQuotes, "1_tok_"))
    }
}
