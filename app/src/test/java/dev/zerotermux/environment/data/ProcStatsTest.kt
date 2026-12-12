package dev.zerotermux.environment.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProcStatsTest {

    @Test
    fun `proc stat parses pid fields after a comm containing spaces and parens`() {
        // comm "(my proc)" contains a space and parens; the real fields follow the last ')'.
        val line = "1234 (my proc) S 1 1234 1234 0 -1 4194304 100 0 0 0 30 20 0 0 20 0 1 0 987654 " +
            "0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0"
        val entry = parseProcStat(line)
        assertEquals(1, entry?.ppid)
        // utime=30, stime=20 -> 50 jiffies
        assertEquals(50L, entry?.cpuJiffies)
    }

    @Test
    fun `proc stat rejects truncated lines`() {
        assertNull(parseProcStat("12 (sh) S 1 2"))
        assertNull(parseProcStat("not a stat line"))
    }

    @Test
    fun `vm rss parses kilobytes into bytes`() {
        val status = "Name:\tbash\nState:\tS\nVmRSS:\t  1234 kB\nThreads:\t1\n"
        assertEquals(1234L * 1024, parseVmRssBytes(status))
        assertNull(parseVmRssBytes("Name:\tbash\n"))
    }

    @Test
    fun `process tree collects descendants and roots`() {
        // 100 is the session shell; 200/201 its children; 300 unrelated.
        val table = mapOf(
            100 to ProcEntry(ppid = 1, cpuJiffies = 0, comm = "bash", state = 'S'),
            200 to ProcEntry(ppid = 100, cpuJiffies = 0, comm = "apt", state = 'S'),
            201 to ProcEntry(ppid = 200, cpuJiffies = 0, comm = "http", state = 'S'),
            300 to ProcEntry(ppid = 1, cpuJiffies = 0, comm = "sshd", state = 'S'),
        )
        assertEquals(setOf(100, 200, 201), processTree(setOf(100), table))
        assertEquals(setOf(100, 200, 201, 300), processTree(setOf(100, 300), table))
        assertEquals(emptySet<Int>(), processTree(emptySet(), table))
    }

    /** A /proc/<pid>/stat line with just enough fields for the parser; the pid leads the line. */
    private fun stat(pid: Int, ppid: Int, comm: String, state: Char = 'S'): String =
        "$pid ($comm) $state $ppid 0 0 0 0 0 0 0 0 0 5 2"

    /** The pid-to-entry table [stat] lines describe; the line's leading pid is the key. */
    private fun procTable(vararg lines: String): Map<Int, ProcEntry> =
        lines.mapNotNull { line ->
            val pid = line.substringBefore(' ').toIntOrNull() ?: return@mapNotNull null
            parseProcStat(line)?.let { pid to it }
        }.toMap()

    @Test
    fun `session running program is null for an idle login shell`() {
        // proot -> bash sitting at the prompt.
        val proot = procTable(
            stat(100, 1, "libproot.so"),
            stat(101, 100, "bash"),
        )
        assertNull(sessionRunningProgram(100, proot))
        // su -> libruri -> ash, the chroot launch chain.
        val chroot = procTable(
            stat(200, 1, "su"),
            stat(201, 200, "libruri.so"),
            stat(202, 201, "ash"),
        )
        assertNull(sessionRunningProgram(200, chroot))
        // chroot-ng -> sh.
        val chrootNg = procTable(
            stat(300, 1, "libchrootng.so"),
            stat(301, 300, "sh"),
        )
        assertNull(sessionRunningProgram(300, chrootNg))
        // busybox as the top-level login shell is still just a shell.
        val busybox = procTable(
            stat(400, 1, "libproot.so"),
            stat(401, 400, "busybox"),
        )
        assertNull(sessionRunningProgram(400, busybox))
    }

    @Test
    fun `session running program names the deepest live child`() {
        val proot = procTable(
            stat(100, 1, "libproot.so"),
            stat(101, 100, "bash"),
            stat(102, 101, "apt"),
        )
        assertEquals("apt", sessionRunningProgram(100, proot))
        val chroot = procTable(
            stat(200, 1, "su"),
            stat(201, 200, "libruri.so"),
            stat(202, 201, "ash"),
            stat(203, 202, "make"),
            stat(204, 203, "cc1"),
        )
        assertEquals("cc1", sessionRunningProgram(200, chroot))
        val zsh = procTable(
            stat(300, 1, "libproot.so"),
            stat(301, 300, "zsh"),
            stat(302, 301, "vim"),
        )
        assertEquals("vim", sessionRunningProgram(300, zsh))
    }

    @Test
    fun `session running program names a session launched straight into a program`() {
        // No shell in the chain: the first non-wrapper process is the program itself.
        val table = procTable(
            stat(100, 1, "libproot.so"),
            stat(101, 100, "httpd"),
        )
        assertEquals("httpd", sessionRunningProgram(100, table))
    }

    @Test
    fun `session running program counts a nested shell as work`() {
        val table = procTable(
            stat(100, 1, "libproot.so"),
            stat(101, 100, "bash"),
            stat(102, 101, "bash"),
        )
        assertEquals("bash", sessionRunningProgram(100, table))
    }

    @Test
    fun `session running program ignores zombies and dead entries`() {
        val table = procTable(
            stat(100, 1, "libproot.so"),
            stat(101, 100, "bash"),
            stat(102, 101, "apt", state = 'Z'),
            stat(103, 101, "wget"),
        )
        assertEquals("wget", sessionRunningProgram(100, table))
        // Only a zombie left under the shell: nothing is actually running.
        val onlyZombie = procTable(
            stat(100, 1, "libproot.so"),
            stat(101, 100, "bash"),
            stat(102, 101, "apt", state = 'Z'),
        )
        assertNull(sessionRunningProgram(100, onlyZombie))
    }

    @Test
    fun `session running program returns comm verbatim including spaces and parens`() {
        val table = procTable(
            stat(100, 1, "libproot.so"),
            stat(101, 100, "bash"),
            stat(102, 101, "my (odd) proc"),
        )
        assertEquals("my (odd) proc", sessionRunningProgram(100, table))
    }

    @Test
    fun `session running program is null without a live session process`() {
        // The root pid is not in the table: the session's process is gone.
        assertNull(sessionRunningProgram(999, procTable(stat(100, 1, "libproot.so"))))
        // A zombie root means the session already ended even if children linger.
        val dead = procTable(
            stat(100, 1, "libproot.so", state = 'Z'),
            stat(101, 100, "bash"),
        )
        assertNull(sessionRunningProgram(100, dead))
        assertNull(sessionRunningProgram(100, emptyMap()))
    }

    @Test
    fun `cpu percent divides jiffies by wall time`() {
        // 100 jiffies = 1 second of CPU over a 2 second wall window -> 50% of one core.
        assertEquals(50f, cpuPercent(0, 100, 2000), 0.01f)
        assertEquals(0f, cpuPercent(100, 100, 2000), 0.01f)
        assertEquals(0f, cpuPercent(200, 100, 2000), 0.01f)
        assertEquals(0f, cpuPercent(0, 100, 0), 0.01f)
    }
}
