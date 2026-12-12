package dev.zerotermux.environment.data

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import dev.zerotermux.runtime.LaunchSpec

/**
 * [runLaunchSpec] against a script that leaves a grandchild holding the pipe: the
 * output a failed run reports must still contain the last line even when it has no
 * trailing newline — a line reader only emits it once the stream ends, which a
 * held-open pipe may never reach.
 */
class RunLaunchSpecTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `output survives a grandchild holding the pipe open`() = runBlocking {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val spec = LaunchSpec(
            executable = "/bin/sh",
            arguments = listOf(
                "-c",
                // The grandchild spawns first: forked right before `exit` it can lose
                // the race to inherit the pipes and the test would not exercise the bug.
                """(sleep 30) & printf 'last-line-without-newline'; exit 0""",
            ),
            environment = emptyMap(),
            workingDirectory = System.getProperty("java.io.tmpdir"),
        )
        // repeat: whether the grandchild ends up holding our end of the pipe is
        // itself racy — roughly half the spawns deliver an early EOF anyway — so
        // one pass may not exercise the held-pipe path at all.
        repeat(16) {
            val outcome = runLaunchSpec(spec, timeoutMs = 10_000)
            assertTrue(outcome.ok)
            assertTrue(outcome.output.orEmpty().contains("last-line-without-newline"))
        }
    }

    @Test
    fun `jiffies sum only the script tree and skip the watchdog subtree`() {
        val table = """
            100 1 10
            101 100 20
            102 101 30
            103 102 40
            200 100 7
            201 200 5
            300 1 99
            bad line
            104 xx 4
        """.trimIndent()
        // root=100, watcher=200: the 100-tree sums 10+20+30+40; the watchdog's own
        // subtree (200, 201) is excluded, 300 is unrelated, malformed rows are skipped.
        assertEquals(100L, launchProgressJiffies(table, 100, 200))
    }

    @Test
    fun `a launch that never reports progress dies on the fixed timeout`() = runBlocking {
        assumeTrue("sleep is required", File("/bin/sleep").canExecute())
        val dir = temporaryFolder.newFolder("progress")
        val process = ProcessBuilder("sleep", "30").redirectErrorStream(true).start()
        try {
            val start = System.currentTimeMillis()
            val finished = awaitLaunchProgress(
                process,
                File(dir, "meta"),
                File(dir, "table"),
                timeoutMs = 400,
                pollMs = 50,
            )
            assertFalse(finished)
            assertTrue(System.currentTimeMillis() - start < 10_000)
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun `fresh jiffies readings extend the deadline until the work goes quiet`() = runBlocking {
        assumeTrue("sleep is required", File("/bin/sleep").canExecute())
        val dir = temporaryFolder.newFolder("progress")
        val meta = File(dir, "meta")
        val table = File(dir, "table")
        meta.writeText("100 200")
        val process = ProcessBuilder("sleep", "30").redirectErrorStream(true).start()
        // The writer keeps bumping the jiffies total well past the timeout; only
        // when it stops does the deadline start counting down again.
        val stop = AtomicBoolean(false)
        val writer = Thread {
            var jiffies = 0L
            while (!stop.get()) {
                jiffies++
                // One `pid ppid jiffies` row, pid matching the meta's root pid.
                table.writeText("100 1 $jiffies")
                Thread.sleep(50)
            }
        }
        writer.isDaemon = true
        val finished = AtomicReference<Boolean?>()
        val done = CountDownLatch(1)
        val waiter = Thread {
            runBlocking {
                finished.set(
                    awaitLaunchProgress(process, meta, table, 800, pollMs = 50),
                )
            }
            done.countDown()
        }
        try {
            writer.start()
            waiter.start()
            // 1200ms > 800ms timeout, but readings keep arriving every 50ms.
            assertFalse("still waiting while progress flows", done.await(1_200, TimeUnit.MILLISECONDS))
            stop.set(true)
            writer.join(5_000)
            assertTrue(done.await(5_000, TimeUnit.MILLISECONDS))
            assertEquals(false, finished.get())
        } finally {
            stop.set(true)
            process.destroyForcibly()
        }
    }

    @Test
    fun `a finished launch reports success through the progress wait`() = runBlocking {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val dir = temporaryFolder.newFolder("progress")
        val process = ProcessBuilder("/bin/sh", "-c", "exit 0").start()
        val finished = awaitLaunchProgress(
            process,
            File(dir, "meta"),
            File(dir, "table"),
            timeoutMs = 10_000,
            pollMs = 50,
        )
        assertTrue(finished)
    }

    @Test
    fun `stdin script specs still run with the progress preamble`() = runBlocking {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val dir = temporaryFolder.newFolder("launch")
        val spec = LaunchSpec(
            executable = "/bin/sh",
            arguments = emptyList(),
            environment = emptyMap(),
            workingDirectory = dir.absolutePath,
            stdinScript = "echo preamble-ok\nexit 0\n",
        )
        val outcome = runLaunchSpec(spec, timeoutMs = 10_000)
        assertTrue(outcome.ok)
        assertTrue(outcome.output.orEmpty().contains("preamble-ok"))
        assertTrue(
            "progress files are cleaned up",
            dir.listFiles()?.none { it.name.startsWith("zt-launch-") } == true,
        )
    }

    @Test
    fun `a busy stdin script is not cut off at the fixed timeout`() = runBlocking {
        // The progress watchdog reads /proc, so this only runs where /proc exists —
        // the Linux CI and devices, not macOS or Windows.
        assumeTrue("/proc is required for progress readings", File("/proc/self/stat").isFile)
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val dir = temporaryFolder.newFolder("launch")
        val spec = LaunchSpec(
            executable = "/bin/sh",
            arguments = emptyList(),
            environment = emptyMap(),
            workingDirectory = dir.absolutePath,
            // Spins on the CPU for about twelve seconds — well past the timeout — then
            // exits. The fixed wait would kill it at the deadline; jiffies readings keep
            // arriving while it burns CPU, so the wait rides out the spin.
            stdinScript = "end=$(( $(date +%s) + 12 ))\n" +
                "while [ \"$(date +%s)\" -lt \"${'$'}end\" ]; do :; done\n" +
                "echo spin-done\n",
        )
        val outcome = runLaunchSpec(spec, timeoutMs = 8_000)
        assertTrue(outcome.ok)
        assertTrue(outcome.output.orEmpty().contains("spin-done"))
    }

    @Test
    fun `a silent stdin script still hits the timeout without proc`() = runBlocking {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val dir = temporaryFolder.newFolder("launch")
        val spec = LaunchSpec(
            executable = "/bin/sh",
            arguments = emptyList(),
            environment = emptyMap(),
            workingDirectory = dir.absolutePath,
            stdinScript = "sleep 30\n",
        )
        val outcome = runLaunchSpec(spec, timeoutMs = 500)
        assertTrue(outcome.timedOut)
        assertTrue(
            "progress files are cleaned up",
            dir.listFiles()?.none { it.name.startsWith("zt-launch-") } == true,
        )
    }
}
