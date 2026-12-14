package dev.zerotermux.verify

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * [runTestProcess]'s contract: streams and exit code come back whole, stdin is
 * closed so readers see end of file, an unstartable command is null, and a child
 * that outlives its deadline is killed into a test failure that still shows what
 * it printed.
 */
class TestProcessesTest {

    private fun assumeSh() {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
    }

    @Test(timeout = 30_000)
    fun resultCarriesExitCodeAndBothStreams() {
        assumeSh()
        val result = runTestProcess(
            listOf("/bin/sh", "-c", "printf 'out-line\\n'; printf 'err-line\\n' >&2; exit 3"),
        )
        assertEquals(3, result!!.exitCode)
        assertEquals("out-line\n", result.stdout)
        assertEquals("err-line\n", result.stderr)
    }

    @Test(timeout = 30_000)
    fun mergeStderrFoldsErrorIntoOutput() {
        assumeSh()
        val result = runTestProcess(
            listOf("/bin/sh", "-c", "printf 'out\\n'; printf 'err\\n' >&2"),
            mergeStderr = true,
        )
        assertEquals(0, result!!.exitCode)
        assertTrue(result.stdout.contains("out"))
        assertTrue(result.stdout.contains("err"))
        assertEquals("", result.stderr)
    }

    @Test(timeout = 30_000)
    fun standardInputIsClosedSoReadersSeeEof() {
        assumeSh()
        // cat exits at once on end of file; an open stdin pipe would hold it until
        // the deadline turned this into a failure instead of a quick exit 0.
        val result = runTestProcess(
            listOf("/bin/sh", "-c", "cat"),
            timeoutMs = 10_000,
        )
        assertEquals(0, result!!.exitCode)
    }

    @Test(timeout = 30_000)
    fun unstartableCommandReturnsNull() {
        assertNull(
            runTestProcess(listOf("zt-definitely-not-a-real-binary")),
        )
    }

    @Test(timeout = 30_000)
    fun timeoutKillsTheProcessAndFailsWithItsOutput() {
        assumeSh()
        val failure = assertThrows(AssertionError::class.java) {
            runTestProcess(
                // exec makes the sleep the direct child, so the kill reaches it.
                listOf("/bin/sh", "-c", "printf 'before-hang\\n'; exec sleep 30"),
                timeoutMs = 1_000,
            )
        }
        val message = failure.message.orEmpty()
        assertTrue(message.contains("did not finish"))
        assertTrue(message.contains("before-hang"))
    }
}
