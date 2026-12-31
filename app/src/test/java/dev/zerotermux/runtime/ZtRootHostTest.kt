package dev.zerotermux.runtime

import java.io.IOException
import java.util.concurrent.ExecutionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ZtRootHostTest {
    // stat never reads stdin. Exceed pipe capacity so the writer cannot finish before exit.
    private val unreadInput = ByteArray(4 * 1024 * 1024)

    @Test(timeout = 20_000)
    fun successfulCommandReportsAnIncompleteWrite() {
        val args = listOf("stat", "/")
        assertEquals(0, ZtRootHost.run(args).exitCode)
        val failure = assertThrows(ExecutionException::class.java) {
            ZtRootHost.run(args, stdin = unreadInput)
        }
        assertTrue(failure.cause is IOException)
    }

    @Test(timeout = 20_000)
    fun rejectedCommandPreservesItsOriginalError() {
        val args = listOf("read", "/missing-ztroot-test-directory/input")
        val original = ZtRootHost.run(args)
        assertEquals(1, original.exitCode)
        assertTrue(original.stderr.isNotBlank())
        val rejected = ZtRootHost.run(args, stdin = unreadInput)
        assertEquals(original.exitCode, rejected.exitCode)
        assertEquals(original.stderr, rejected.stderr)
    }
}
