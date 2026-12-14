package dev.zerotermux.verify

import dev.zerotermux.runtime.data.OutputBuffer
import dev.zerotermux.runtime.data.ProcessOutputDrain
import java.util.concurrent.TimeUnit

/**
 * What [runTestProcess] collected: the exit code and the child's standard output and
 * error decoded as UTF-8. With `mergeStderr` the error text is empty — it all arrived
 * merged into [stdout].
 */
internal class TestProcessResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

/**
 * Runs [command] as a child process and waits for it with a hard deadline, for tests
 * that drive real processes (shell scripts, python3, kill probes).
 *
 * Standard input is closed before the wait starts, so a child that reads it sees end
 * of file instead of blocking on the pipe. Output drains on [ProcessOutputDrain]s —
 * the same non-blocking drain the production process calls use — so a full pipe or a
 * descendant holding it open cannot stall the wait, and both streams are read at once,
 * which the old read-stdout-then-stderr shape could deadlock on.
 *
 * A child still running at [timeoutMs] is killed and the test fails with an
 * [AssertionError] carrying the output read so far: a hang becomes a failure instead
 * of an endless wait. Returns null only when the process cannot be started at all —
 * the binary is absent or not executable — which capability probes read as "not
 * available". Anything the child did is reported through the result or the timeout
 * failure, never swallowed.
 */
internal fun runTestProcess(
    command: List<String>,
    timeoutMs: Long = TEST_PROCESS_TIMEOUT_MS,
    mergeStderr: Boolean = false,
    environment: Map<String, String> = emptyMap(),
): TestProcessResult? {
    val process = try {
        ProcessBuilder(command).apply {
            environment().putAll(environment)
            if (mergeStderr) redirectErrorStream(true)
        }.start()
    } catch (e: java.io.IOException) {
        return null
    }
    // A child reading stdin must see end of file; a child that outlives the close
    // anyway is still bounded by the deadline below.
    runCatching { process.outputStream.close() }
    val stdout = OutputBuffer(TEST_PROCESS_OUTPUT_LIMIT)
    val stderr = OutputBuffer(TEST_PROCESS_OUTPUT_LIMIT, keepTail = true)
    val outDrain = ProcessOutputDrain(process.inputStream, stdout::accept).also { it.start() }
    val errDrain = if (mergeStderr) {
        null
    } else {
        ProcessOutputDrain(process.errorStream, stderr::accept).also { it.start() }
    }
    val finished = try {
        process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        process.destroyForcibly()
        outDrain.finish()
        errDrain?.finish()
        throw e
    }
    if (!finished) {
        process.destroyForcibly()
        process.waitFor(TEST_PROCESS_KILL_GRACE_MS, TimeUnit.MILLISECONDS)
        outDrain.finish()
        errDrain?.finish()
        throw AssertionError(
            "process did not finish within ${timeoutMs}ms: ${command.joinToString(" ")}\n" +
                "stdout:\n${stdout.text()}\nstderr:\n${stderr.text()}",
        )
    }
    outDrain.finish()
    errDrain?.finish()
    return TestProcessResult(
        exitCode = process.exitValue(),
        stdout = stdout.text(),
        stderr = if (mergeStderr) "" else stderr.text(),
    )
}

private const val TEST_PROCESS_TIMEOUT_MS = 30_000L
private const val TEST_PROCESS_KILL_GRACE_MS = 5_000L
private const val TEST_PROCESS_OUTPUT_LIMIT = 64 * 1024
