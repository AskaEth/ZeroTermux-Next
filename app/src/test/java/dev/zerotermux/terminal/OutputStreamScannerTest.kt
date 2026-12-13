package dev.zerotermux.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The scanner only answers two questions — is the stream on a clean boundary, and where
 * did the last full reset land — so these tests pin exactly that: every sequence family a
 * terminal emits must leave [OutputStreamScanner.isClean] honest, and only a bare `ESC c`
 * or `CSI ! p` may count as a reset.
 */
class OutputStreamScannerTest {

    private fun bytes(text: String) = text.toByteArray(Charsets.UTF_8)

    private fun resetsOf(vararg chunks: String): List<Int> {
        val scanner = OutputStreamScanner()
        val resets = mutableListOf<Int>()
        var base = 0
        for (chunk in chunks) {
            val data = bytes(chunk)
            scanner.feed(data) { resets += base + it }
            base += data.size
        }
        return resets
    }

    @Test
    fun plainTextStaysClean() {
        val scanner = OutputStreamScanner()
        assertTrue(scanner.isClean)
        scanner.feed(bytes("hello world\r\n"))
        assertTrue(scanner.isClean)
    }

    @Test
    fun anOpenEscapeSequenceIsNotCleanUntilItsFinalByte() {
        val scanner = OutputStreamScanner()
        scanner.feed(bytes("abc\u001b[31"))
        assertFalse(scanner.isClean)
        scanner.feed(bytes("mred"))
        assertTrue(scanner.isClean)
    }

    @Test
    fun sequencesSplitAcrossFeedsStillParse() {
        val scanner = OutputStreamScanner()
        scanner.feed(bytes("a\u001b"))
        assertFalse(scanner.isClean)
        scanner.feed(bytes("[1;2H"))
        assertTrue(scanner.isClean)
    }

    @Test
    fun aSplitUtf8CharacterIsNotACleanBoundary() {
        val scanner = OutputStreamScanner()
        val char = "界".toByteArray(Charsets.UTF_8) // three bytes
        scanner.feed(char.copyOf(1))
        assertFalse(scanner.isClean)
        scanner.feed(char.copyOfRange(1, 3))
        assertTrue(scanner.isClean)
    }

    @Test
    fun risResetsAndTheOffsetSitsPastIt() {
        // "ab" + ESC c + "cd": the reset covers offsets 2..4, so the floor is 4.
        assertEquals(listOf(4), resetsOf("ab\u001bc", "cd"))
    }

    @Test
    fun decstrResets() {
        // "ab" + CSI ! p: the 'p' final sits at offset 5, so the floor is 6.
        assertEquals(listOf(6), resetsOf("ab\u001b[!pcd"))
    }

    @Test
    fun charsetDesignationIsNotARis() {
        // ESC ( c and ESC ) 0 are how vim and htop switch character sets — not resets.
        assertTrue(resetsOf("\u001b(0\u001b(B").isEmpty())
        assertTrue(resetsOf("\u001b)c").isEmpty())
    }

    @Test
    fun csiLookalikesAreNotDecstr() {
        // '!' with parameters, with two intermediates, or a different final is not DECSTR.
        assertTrue(resetsOf("\u001b[1!p").isEmpty())
        assertTrue(resetsOf("\u001b[!!p").isEmpty())
        assertTrue(resetsOf("\u001b[!P").isEmpty())
        assertTrue(resetsOf("\u001b[?1!p").isEmpty())
    }

    @Test
    fun oscStringsDoNotLeakTheirContentIntoTheParser() {
        val scanner = OutputStreamScanner()
        // An OSC title containing what looks like a reset must not count.
        scanner.feed(bytes("\u001b]2;fake\u001bc title\u0007after"))
        assertTrue(scanner.isClean)
    }

    @Test
    fun oscEndedByStringTerminatorIsClean() {
        val scanner = OutputStreamScanner()
        scanner.feed(bytes("\u001b]0;title\u001b\\next"))
        assertTrue(scanner.isClean)
    }

    @Test
    fun anUnterminatedStringStaysUnclean() {
        val scanner = OutputStreamScanner()
        scanner.feed(bytes("\u001b]0;title"))
        assertFalse(scanner.isClean)
        scanner.feed(bytes("more\u0007"))
        assertTrue(scanner.isClean)
    }

    @Test
    fun dcsAndApcStringsAreSkippedWhole() {
        val scanner = OutputStreamScanner()
        scanner.feed(bytes("\u001bPq\u001bcpayload\u001b\\"))
        assertTrue(scanner.isClean)
        scanner.feed(bytes("\u001b_apayload\u001b\\"))
        assertTrue(scanner.isClean)
    }

    @Test
    fun aResetInsideAStringDoesNotCount() {
        // DCS payloads can carry anything, including bytes that look like RIS.
        assertTrue(resetsOf("\u001bP\u001bc\u001b\\").isEmpty())
        assertTrue(resetsOf("\u001b]0;\u001bc\u0007").isEmpty())
    }

    @Test
    fun canAndSubAbortSequences() {
        val scanner = OutputStreamScanner()
        scanner.feed(bytes("\u001b[31\u0018"))
        assertTrue(scanner.isClean)
        scanner.feed(bytes("\u001b[31\u001a"))
        assertTrue(scanner.isClean)
    }

    @Test
    fun consecutiveResetsReportEachOffset() {
        assertEquals(listOf(2, 4), resetsOf("\u001bc\u001bc"))
    }

    @Test
    fun multibyteTextAroundAResetKeepsOffsetsExact() {
        // "界" is three UTF-8 bytes; the reset must still land at its byte offset.
        val prefix = "界".toByteArray(Charsets.UTF_8).size
        assertEquals(listOf(prefix + 2), resetsOf("界\u001bc"))
    }
}
