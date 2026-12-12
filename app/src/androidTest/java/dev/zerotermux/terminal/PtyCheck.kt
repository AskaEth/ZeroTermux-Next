package dev.zerotermux.terminal

import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.terminal.data.PtyProcess
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Check that [PtyProcess] spawns a shell whose output and exit status come
 * back through the transport, run by [NativeChecksInstrumentation].
 */
object PtyCheck {

    fun run() {
        val spec = LaunchSpec(
            executable = "/system/bin/sh",
            arguments = listOf("-c", "echo hi; stty size"),
            environment = mapOf("TERM" to "xterm-256color"),
            workingDirectory = "/",
        )
        val transport = PtyProcess.start(spec, TerminalSize(columns = 80, rows = 24))
        try {
            val text = runBlocking {
                withTimeout(TIMEOUT_MS) {
                    val out = StringBuilder()
                    transport.output.collect { out.append(String(it, Charsets.UTF_8)) }
                    // The output flow completes at hangup; wait for the reaper too.
                    transport.exitStatus.first { it != null }
                    out.toString()
                }
            }
            check("hi" in text) { "pty output is missing 'hi': $text" }
            check("24 80" in text) { "stty size did not report rows=24 cols=80: $text" }
            check(transport.exitStatus.value == 0) {
                "unexpected exit status: ${transport.exitStatus.value}"
            }
        } finally {
            transport.close()
        }
    }

    private const val TIMEOUT_MS = 10_000L
}
