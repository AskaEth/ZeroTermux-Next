package dev.zerotermux.app

import dev.zerotermux.fullbackup.data.DataSwap
import dev.zerotermux.fullbackup.data.SwapRoot
import java.io.IOException
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The one-shot "the restore finished" claim [FullBackupStartup.consumeCompletedRestore]
 * hands the home page. The journal lifecycle runs for real through [DataSwap] on temp
 * directories; the Keystore and context steps are the lambda the tests stand in for.
 */
class FullBackupStartupTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Before
    fun drainClaim() {
        FullBackupStartup.consumeCompletedRestore()
    }

    @After
    fun drainClaimAfter() {
        FullBackupStartup.consumeCompletedRestore()
    }

    private fun staged(name: String): Pair<SwapRoot, DataSwap> {
        val root = SwapRoot(temp.newFolder(name).toPath())
        Files.createDirectories(root.staging.resolve("files"))
        Files.write(root.staging.resolve("files/new.txt"), "new".toByteArray())
        return root to DataSwap(listOf(root))
    }

    @Test
    fun `an ordinary start with no journal claims nothing`() {
        val swap = DataSwap(listOf(SwapRoot(temp.newFolder("plain").toPath())))
        var rebinds = 0
        assertFalse(FullBackupStartup.completeRestore(swap, switched = true) { rebinds++; true })
        assertEquals(0, rebinds)
        assertFalse(FullBackupStartup.consumeCompletedRestore())
    }

    @Test
    fun `a journal still owed its switch claims nothing and never rebinds the secrets`() {
        val data = SwapRoot(temp.newFolder("jd").toPath())
        val external = SwapRoot(temp.newFolder("je").toPath())
        Files.createDirectories(data.staging.resolve("files"))
        Files.write(data.staging.resolve("files/d.txt"), "d".toByteArray())
        Files.createDirectories(external.staging.resolve("files"))
        Files.write(external.staging.resolve("files/e.txt"), "e".toByteArray())
        val swap = DataSwap(listOf(data, external))
        swap.writeJournal()
        // The external volume was missing at this start, so its part stays in the journal
        // and the switch is not finished — the same state an interrupted switchData leaves.
        assertFalse(swap.run(available = { it == 0 }))
        assertTrue(swap.hasJournal())

        var rebinds = 0
        assertFalse(FullBackupStartup.completeRestore(swap, switched = false) { rebinds++; true })
        assertEquals("secrets are rebound only into a fully switched tree", 0, rebinds)
        assertTrue(swap.hasJournal())
        assertFalse(FullBackupStartup.consumeCompletedRestore())
    }

    @Test
    fun `a secrets rebind that fails keeps the journal and claims nothing`() {
        val (_, swap) = staged("rebind")
        swap.writeJournal()
        assertTrue(swap.run())

        var rebinds = 0
        assertFalse(FullBackupStartup.completeRestore(swap, switched = true) { rebinds++; false })
        assertEquals(1, rebinds)
        assertTrue("the journal stays for the next start's retry", swap.hasJournal())
        assertFalse(FullBackupStartup.consumeCompletedRestore())

        // The next start retries the rebind; only its success ends the journal, and the
        // claim is then handed out exactly once.
        assertTrue(FullBackupStartup.completeRestore(swap, switched = true) { true })
        assertFalse(swap.hasJournal())
        assertTrue(FullBackupStartup.consumeCompletedRestore())
        assertFalse("a second claim finds nothing", FullBackupStartup.consumeCompletedRestore())
    }

    @Test
    fun `a journal that cannot be removed claims nothing`() {
        val (root, swap) = staged("stuck")
        swap.writeJournal()
        assertTrue(swap.run())
        // The journal path itself is a non-empty directory, so its removal fails the way a
        // sick filesystem would; the claim must wait for a removal that really happened.
        val journal = root.control.resolve(DataSwap.JOURNAL)
        Files.delete(journal)
        Files.createDirectories(journal)
        Files.write(journal.resolve("stuck"), "x".toByteArray())

        try {
            FullBackupStartup.completeRestore(swap, switched = true) { true }
            fail("expected the removal to fail")
        } catch (_: IOException) {
            // Expected: complete() propagates so finish() logs it and the journal stays.
        }
        assertTrue(swap.hasJournal())
        assertFalse(FullBackupStartup.consumeCompletedRestore())
    }
}
