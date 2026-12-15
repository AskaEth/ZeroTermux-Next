package dev.zerotermux.environment.data

import java.io.File
import java.io.IOException

/**
 * Reads the process facts an environment's activity panel needs from /proc. The parsing is pure
 * so JVM tests cover it; [ProcSampler] is the thin file-IO layer on top.
 *
 * Android kernels report times in USER_HZ ticks, which is 100 on every Android kernel; the
 * constant is named so a platform that ever differs is a one-line change.
 */
internal const val PROC_CLOCK_TICK = 100L

/**
 * The fields of /proc/<pid>/stat the sampler uses, pulled out of the line. [cpuJiffies] is
 * utime + stime: the process's own CPU time, not its children's — the process tree walk adds
 * those separately. [comm] is the parenthesized name (it may itself contain spaces and
 * parentheses) and [state] the single-letter proc(5) state, 'Z'/'X' for the dead.
 */
internal data class ProcEntry(
    val ppid: Int,
    val cpuJiffies: Long,
    val comm: String,
    val state: Char,
)

/**
 * Parses one /proc/<pid>/stat line. The comm field is wrapped in parentheses and may itself
 * contain spaces and parentheses, so it is everything between the FIRST '(' and the LAST ')'
 * and the real fields follow that ')'. Returns null for anything that does not have the
 * expected shape.
 */
internal fun parseProcStat(text: String): ProcEntry? {
    val open = text.indexOf('(')
    val close = text.lastIndexOf(')')
    if (open < 0 || close <= open) return null
    val comm = text.substring(open + 1, close)
    val fields = text.substring(close + 1).trim().split(' ')
    // fields[0] is state; ppid is field 2 of stat (index 1 here), utime/stime are fields 14/15
    // (indexes 11/12 here) — see proc(5).
    if (fields.size <= 12) return null
    val state = fields[0].firstOrNull() ?: return null
    val ppid = fields[1].toIntOrNull() ?: return null
    val utime = fields[11].toLongOrNull() ?: return null
    val stime = fields[12].toLongOrNull() ?: return null
    return ProcEntry(ppid = ppid, cpuJiffies = utime + stime, comm = comm, state = state)
}

/** VmRSS from /proc/<pid>/status text, in bytes; null when the line is absent or unreadable. */
internal fun parseVmRssBytes(statusText: String): Long? {
    val kb = statusText.lineSequence()
        .firstOrNull { it.startsWith("VmRSS:") }
        ?.substringAfter(':')
        ?.trim()
        ?.substringBefore(' ')
        ?.toLongOrNull()
        ?: return null
    return kb * 1024
}

/**
 * The pids that belong to the trees rooted at [rootPids], roots included. [table] maps every
 * live pid to its parent; a pid whose parent is missing (kernel threads, races) simply attaches
 * nowhere.
 */
internal fun processTree(rootPids: Set<Int>, table: Map<Int, ProcEntry>): Set<Int> {
    if (rootPids.isEmpty()) return emptySet()
    val children = HashMap<Int, MutableList<Int>>()
    table.forEach { (pid, entry) -> children.getOrPut(entry.ppid) { mutableListOf() } += pid }
    val result = HashSet<Int>(rootPids.size * 2)
    val queue = ArrayDeque(rootPids)
    while (queue.isNotEmpty()) {
        val pid = queue.removeFirst()
        if (!result.add(pid)) continue
        children[pid]?.let(queue::addAll)
    }
    return result
}

/**
 * The process names a session launch chain is made of: the container engines and the
 * privilege helpers above them, plus `env` — every launch spec runs the guest program
 * through `env -i`, which execs into it a moment later. They belong to the launch,
 * never to the work the session is doing.
 */
private val SESSION_WRAPPER_NAMES = setOf(
    "libproot.so", "proot", "libchrootng.so", "chroot-ng", "libruri.so", "ruri",
    "su", "env",
)

/**
 * The interactive shells a session can sit at: the ones the shell pickers offer plus the
 * extras a rootfs /etc/shells or ~/.termux/shell can name. When the first non-wrapper
 * process under a session root is one of these, it is the login shell itself.
 */
private val LOGIN_SHELL_NAMES = setOf(
    "sh", "ash", "bash", "dash", "zsh", "fish", "ksh", "mksh", "csh", "tcsh",
    "busybox", "nu", "posh", "yash", "xonsh", "elvish", "es", "osh",
)

/** proc(5) states that mean the process is gone: zombie awaiting reap, or dead. */
private val ENDED_PROCESS_STATES = setOf('Z', 'X')

/**
 * The program [rootPid]'s session is running, or null at an idle prompt. [rootPid] is the
 * session's top process — the engine or su wrapper its launch spec started — and [table]
 * one /proc pass ([ProcSampler.processTable]). Breadth-first, the first non-wrapper
 * process is the login shell — or, for a session launched straight into a program, the
 * program itself. Every other live process under the root is work in progress; the answer
 * is the deepest one, the command actually executing. Zombie and dead entries never
 * count, and a session whose root is gone or already dead has nothing running.
 */
internal fun sessionRunningProgram(rootPid: Int, table: Map<Int, ProcEntry>): String? {
    val root = table[rootPid] ?: return null
    if (root.state in ENDED_PROCESS_STATES) return null
    val children = HashMap<Int, MutableList<Int>>()
    table.forEach { (pid, entry) -> children.getOrPut(entry.ppid) { mutableListOf() } += pid }
    children.values.forEach { it.sort() }

    val queue = ArrayDeque<Int>()
    val depth = HashMap<Int, Int>()
    queue += rootPid
    depth[rootPid] = 0
    val order = ArrayList<Int>()
    var shell = -1
    while (queue.isNotEmpty()) {
        val pid = queue.removeFirst()
        order += pid
        val entry = table[pid] ?: continue
        if (shell < 0 && entry.comm !in SESSION_WRAPPER_NAMES) shell = pid
        for (child in children[pid].orEmpty()) {
            if (child !in depth) {
                depth[child] = depth.getValue(pid) + 1
                queue += child
            }
        }
    }
    if (shell < 0) return null
    val shellEntry = table.getValue(shell)
    if (shellEntry.comm !in LOGIN_SHELL_NAMES) return shellEntry.comm
    var running: Int? = null
    for (pid in order) {
        if (pid == shell) continue
        val entry = table[pid] ?: continue
        if (entry.comm in SESSION_WRAPPER_NAMES || entry.state in ENDED_PROCESS_STATES) continue
        if (running == null || depth.getValue(pid) >= depth.getValue(running)) running = pid
    }
    return running?.let { table.getValue(it).comm }
}

/**
 * CPU percent of one core between two jiffies readings [wallDeltaMs] apart:
 * proc-seconds / wall-seconds * 100. A single saturated core reads ~100; two read ~200.
 */
internal fun cpuPercent(prevJiffies: Long, curJiffies: Long, wallDeltaMs: Long): Float {
    if (wallDeltaMs <= 0 || curJiffies < prevJiffies) return 0f
    val procSeconds = (curJiffies - prevJiffies).toDouble() / PROC_CLOCK_TICK
    val wallSeconds = wallDeltaMs / 1000.0
    return (procSeconds / wallSeconds * 100.0).toFloat()
}

/**
 * The /proc file-IO side of the sampler. One [processTable] pass reads every live process's
 * stat — a few hundred small files, a few tens of milliseconds on device — which is cheap
 * enough for the two-second activity cadence.
 */
internal class ProcSampler(private val procDir: File = File("/proc")) {

    /** pid → entry for every process whose stat could be read; zombies and races drop out. */
    fun processTable(): Map<Int, ProcEntry> {
        val table = HashMap<Int, ProcEntry>()
        val dirs = procDir.listFiles() ?: return table
        for (dir in dirs) {
            val pid = dir.name.toIntOrNull() ?: continue
            val stat = readProcFile(File(dir, "stat")) ?: continue
            val entry = parseProcStat(stat) ?: continue
            table[pid] = entry
        }
        return table
    }

    /** Resident memory of [pid] in bytes; null when its status cannot be read. */
    fun rssBytes(pid: Int): Long? =
        readProcFile(File(procDir, "$pid/status"))?.let(::parseVmRssBytes)

    private fun readProcFile(file: File): String? =
        try {
            file.readText()
        } catch (_: IOException) {
            // /proc/<pid> entries vanish as processes exit or may be unreadable under SELinux.
            null
        }
}
