package dev.zerotermux.app

import dev.zerotermux.fullbackup.data.DataSwap
import dev.zerotermux.fullbackup.data.SwapRoot
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The pending-restore check behind `ZeroTermuxApplication.restorePending`: only a journal
 * that is definitely gone lets the process start its services; anything else keeps it
 * isolated until the switch can finish.
 */
class UnfinishedRestoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `no journal means the switch ended`() {
        assertFalse(unfinishedRestore(temp.root))
    }

    @Test
    fun `a standing journal keeps the restore pending`() {
        val control = temp.root.toPath().resolve(SwapRoot.CONTROL_NAME)
        Files.createDirectories(control)
        Files.write(control.resolve(DataSwap.JOURNAL), "{}".toByteArray())
        assertTrue(unfinishedRestore(temp.root))
    }

    @Test
    fun `a journal outside the control directory does not count`() {
        Files.write(temp.root.toPath().resolve(DataSwap.JOURNAL), "{}".toByteArray())
        assertFalse(unfinishedRestore(temp.root))
    }

    @Test
    fun `a journal temporary file alone does not keep the restore pending`() {
        val control = temp.root.toPath().resolve(SwapRoot.CONTROL_NAME)
        Files.createDirectories(control)
        Files.write(control.resolve("${DataSwap.JOURNAL}.tmp"), "{}".toByteArray())
        assertFalse(unfinishedRestore(temp.root))
    }
}
