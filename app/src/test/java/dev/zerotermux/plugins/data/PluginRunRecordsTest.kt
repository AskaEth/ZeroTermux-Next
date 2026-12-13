package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.runs.PluginRunOutcome
import dev.zerotermux.plugins.runs.PluginRunRecord
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginRunRecordsTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var store: PluginRunRecords

    /** (message, error) pairs the store logged; the tag is always PluginRunRecords'. */
    private val warnings = mutableListOf<Pair<String, Throwable?>>()

    private fun newStore(dir: File, recordBodies: Boolean) =
        PluginRunRecords(dir, recordBodies) { _, message, error ->
            warnings += message to error
        }

    @Before
    fun setUp() {
        dir = File(temporaryFolder.root, "runs")
        store = newStore(dir, recordBodies = true)
    }

    private fun record(
        pluginId: String = "plugin.a",
        kind: PluginKind = PluginKind.Info,
        contributionId: String? = "row",
        environmentId: Long = 1,
        startedAt: Long = 1_000,
        durationMs: Long = 10,
        outcome: PluginRunOutcome = PluginRunOutcome.Succeeded,
        failureKind: ScriptFailureKind? = null,
        exitCode: Int? = null,
        error: String? = null,
        stderrTail: String = "",
        request: String? = null,
        response: String? = null,
    ) = PluginRunRecord(
        pluginId, kind, contributionId, environmentId, startedAt, durationMs,
        outcome, failureKind, exitCode, error, stderrTail, request, response,
    )

    private fun appendAll(vararg records: PluginRunRecord) {
        records.forEach { store.append(it).let { job -> runBlocking { job.join() } } }
    }

    @Test
    fun `appends accumulate newest first up to the cap`() {
        val total = PluginRunRecords.MAX_RECORDS + 5
        // Joining each write keeps the file order equal to the call order.
        for (i in 0 until total) {
            runBlocking { store.append(record(startedAt = i.toLong(), environmentId = i.toLong())).join() }
        }
        val list = runBlocking { store.list("plugin.a") }
        assertEquals(PluginRunRecords.MAX_RECORDS, list.size)
        assertEquals((total - 1).toLong(), list.first().startedAt)
        assertEquals((total - PluginRunRecords.MAX_RECORDS).toLong(), list.last().startedAt)
        assertTrue(list.zipWithNext().all { (newer, older) -> newer.startedAt > older.startedAt })
    }

    @Test
    fun `concurrent appends do not lose records`() {
        val threads = 8
        val perThread = 4
        val workers = (0 until threads).map { t ->
            thread {
                repeat(perThread) { j ->
                    store.append(
                        record(environmentId = (t * perThread + j).toLong()),
                    )
                }
            }
        }
        workers.forEach { it.join() }
        runBlocking { store.awaitIdle() }
        val list = runBlocking { store.list("plugin.a") }
        assertEquals(threads * perThread, list.size)
        assertEquals(
            (0 until threads * perThread).map { it.toLong() }.toSet(),
            list.map { it.environmentId }.toSet(),
        )
    }

    @Test
    fun `instances sharing a directory serialize writes`() {
        val other = newStore(dir, recordBodies = false)
        for (i in 0 until 10) {
            store.append(record(startedAt = (i * 2).toLong()))
            other.append(record(pluginId = "plugin.b", startedAt = (i * 2 + 1).toLong()))
        }
        // Both stores write on the same process-wide lane, so one barrier covers both.
        runBlocking { store.awaitIdle() }
        assertEquals(10, runBlocking { store.list("plugin.a") }.size)
        assertEquals(10, runBlocking { store.list("plugin.b") }.size)
    }

    @Test
    fun `clear removes a plugin's records and leaves others`() {
        appendAll(record(startedAt = 1), record(startedAt = 2))
        store.append(record(pluginId = "plugin.b", startedAt = 3))
            .let { runBlocking { it.join() } }
        runBlocking { store.clear("plugin.a") }
        assertTrue(runBlocking { store.list("plugin.a") }.isEmpty())
        assertEquals(1, runBlocking { store.list("plugin.b") }.size)
        assertFalse(File(dir, "plugin.a.jsonl").exists())
        assertTrue(File(dir, "plugin.b.jsonl").exists())
    }

    @Test
    fun `clear queues behind pending writes`() {
        store.append(record())
        // clear() lands on the same lane after the append, so the record cannot survive it.
        runBlocking { store.clear("plugin.a") }
        runBlocking { store.awaitIdle() }
        assertTrue(runBlocking { store.list("plugin.a") }.isEmpty())
    }

    @Test
    fun `body recording follows the store flag`() {
        val debugDir = File(dir, "debug")
        val releaseDir = File(dir, "release")
        val debug = newStore(debugDir, recordBodies = true)
        val release = newStore(releaseDir, recordBodies = false)

        val debugCall = debug.begin(
            "plugin.a", PluginKind.Action, "act", 7, request = "{\"protocol\":2}",
        )
        debug.end(debugCall, PluginRunOutcome.Succeeded, response = "{\"ok\":true}")
        val releaseCall = release.begin(
            "plugin.a", PluginKind.Action, "act", 7, request = "{\"protocol\":2}",
        )
        release.end(releaseCall, PluginRunOutcome.Succeeded, response = "{\"ok\":true}")
        // A hand-built record must not smuggle bodies into a release build's file either.
        release.append(record(request = "LEAK", response = "LEAK"))
            .let { runBlocking { it.join() } }
        runBlocking { debug.awaitIdle(); release.awaitIdle() }

        val debugRecord = runBlocking { debug.list("plugin.a") }.single()
        assertEquals("{\"protocol\":2}", debugRecord.request)
        assertEquals("{\"ok\":true}", debugRecord.response)

        val releaseRecords = runBlocking { release.list("plugin.a") }
        assertEquals(2, releaseRecords.size)
        assertTrue(releaseRecords.all { it.request == null && it.response == null })
    }

    @Test
    fun `long fields are truncated keeping the right end`() {
        val call = store.begin(
            "plugin.a", PluginKind.PanelSubmit, "apply", 3,
            request = "REQ" + "r".repeat(PluginRunRecords.BODY_CHARS * 3),
        )
        store.end(
            call, PluginRunOutcome.Failed,
            failureKind = ScriptFailureKind.ExitCode, exitCode = 3,
            error = "e".repeat(PluginRunRecords.ERROR_CHARS * 3),
            stderrTail = "S".repeat(20_000) + "TAIL",
            response = "R".repeat(PluginRunRecords.BODY_CHARS * 3),
        )
        runBlocking { store.awaitIdle() }
        val record = runBlocking { store.list("plugin.a") }.single()

        assertTrue(record.request!!.startsWith("REQ"))
        assertTrue(record.request!!.endsWith("...[truncated]"))
        assertEquals(
            PluginRunRecords.BODY_CHARS + "...[truncated]".length,
            record.request!!.length,
        )
        assertTrue(record.response!!.startsWith("RRR"))
        assertEquals(PluginRunRecords.STDERR_TAIL_CHARS, record.stderrTail.length)
        assertTrue(record.stderrTail.endsWith("TAIL"))
        assertEquals(PluginRunRecords.ERROR_CHARS, record.error!!.length)
    }

    @Test
    fun `begin and end record the call's timing`() {
        val before = System.currentTimeMillis()
        val call = store.begin("plugin.a", PluginKind.Info, "row", 3)
        Thread.sleep(10)
        runBlocking { store.end(call, PluginRunOutcome.Succeeded).join() }
        val record = runBlocking { store.list("plugin.a") }.single()
        assertEquals(3L, record.environmentId)
        assertEquals("row", record.contributionId)
        assertTrue(record.startedAt >= before && record.startedAt <= System.currentTimeMillis())
        assertTrue(record.durationMs >= 1)
    }

    @Test
    fun `corrupt and unknown lines are skipped`() {
        runBlocking { store.append(record()).join() }
        val file = File(dir, "plugin.a.jsonl")
        val valid = file.readLines().single()
        file.writeText(
            buildString {
                appendLine("this is not json")
                appendLine(valid)
                appendLine(valid.replace("\"kind\":\"info\"", "\"kind\":\"bogus.kind\""))
                appendLine(valid.replace("\"outcome\":\"succeeded\"", "\"outcome\":\"exploded\""))
                appendLine(
                    valid.replace(
                        "\"outcome\":\"succeeded\"",
                        "\"outcome\":\"succeeded\",\"failureKind\":\"FromTheFuture\"",
                    ),
                )
            },
        )
        val list = runBlocking { store.list("plugin.a") }
        assertEquals(2, list.size)
        // The unknown failure-kind word degrades to null instead of dropping the record.
        assertTrue(list.any { it.failureKind == null && it.outcome == PluginRunOutcome.Succeeded })
    }

    @Test
    fun `export renders a shareable text`() {
        store.append(
            record(
                kind = PluginKind.Info, startedAt = 1_000,
                outcome = PluginRunOutcome.Succeeded, exitCode = 0,
            ),
        ).let { runBlocking { it.join() } }
        store.append(
            record(
                kind = PluginKind.PanelSubmit, contributionId = "apply",
                environmentId = 7, startedAt = 2_000, durationMs = 1_240,
                outcome = PluginRunOutcome.Failed,
                failureKind = ScriptFailureKind.ExitCode, exitCode = 1,
                error = "mirror unreachable",
                stderrTail = "line one\nline two",
                request = "{\"kind\":\"panel.submit\"}",
                response = "{\"ok\":false}",
            ),
        ).let { runBlocking { it.join() } }
        runBlocking { store.awaitIdle() }

        val text = runBlocking { store.export("plugin.a") }
        assertNotNull(text)
        val export = text!!
        assertTrue(export.startsWith("ZeroTermux plugin run records"))
        assertTrue(export.contains("plugin: plugin.a"))
        // Newest first: the panel.submit record leads the list.
        assertTrue(export.indexOf("kind: panel.submit") < export.indexOf("kind: info"))
        assertTrue(export.contains("[1]"))
        assertTrue(export.contains("contribution: apply"))
        assertTrue(export.contains("environment: 7"))
        assertTrue(export.contains("duration: 1.2 s"))
        assertTrue(export.contains("result: failed (exit_code) exit=1"))
        assertTrue(export.contains("result: succeeded exit=0"))
        assertTrue(export.contains("error: mirror unreachable"))
        assertTrue(export.contains("stderr (tail):"))
        assertTrue(export.contains("line one"))
        assertTrue(export.contains("line two"))
        assertTrue(export.contains("request: {\"kind\":\"panel.submit\"}"))
        assertTrue(export.contains("response: {\"ok\":false}"))
    }

    @Test
    fun `export omits bodies when the store does not record them`() {
        val release = newStore(File(dir, "release"), recordBodies = false)
        release.append(
            record(request = "LEAK", response = "LEAK", stderrTail = "boom"),
        ).let { runBlocking { it.join() } }
        val text = runBlocking { release.export("plugin.a") }!!
        assertFalse(text.contains("    request:"))
        assertFalse(text.contains("    response:"))
        assertTrue(text.contains("stderr (tail):"))
        assertTrue(text.contains("boom"))
    }

    @Test
    fun `export is null for a plugin without records`() {
        assertNull(runBlocking { store.export("plugin.nobody") })
    }

    @Test
    fun `unsafe plugin ids are refused`() {
        appendAll(
            record(pluginId = "../escape"),
            record(pluginId = ".."),
            record(pluginId = "has space"),
            record(pluginId = "mirror"),
            record(pluginId = "Dev.Example"),
        )
        assertTrue(runBlocking { store.list("../escape") }.isEmpty())
        assertTrue(runBlocking { store.list("mirror") }.isEmpty())
        val files = dir.listFiles { f -> f.name.endsWith(".jsonl") }
        assertTrue(files == null || files.isEmpty())
        assertEquals(5, warnings.count { it.first.startsWith("run record dropped") })
    }

    @Test
    fun `read failures propagate instead of listing as empty`() {
        appendAll(record())
        val file = File(dir, "plugin.a.jsonl")
        // POSIX-only assumption: the suites run on macOS and Linux, where removing the
        // read bit makes readLines fail with IOException.
        assertTrue(file.setReadable(false))
        try {
            assertThrows(IOException::class.java) { runBlocking { store.list("plugin.a") } }
            assertThrows(IOException::class.java) { runBlocking { store.export("plugin.a") } }
            // The write path hits the same unreadable file; it logs and drops the record.
            runBlocking { store.append(record(startedAt = 2)).join() }
            assertTrue(warnings.any { it.first == "run record write failed" && it.second is IOException })
        } finally {
            file.setReadable(true)
        }
    }

    @Test
    fun `write failure is logged and does not fail the append`() {
        // A non-empty directory where the temp file should be makes every write fail
        // with IOException; the file inside keeps writeAtomic's own cleanup delete()
        // from removing it, so the blocker survives until the test clears it.
        val blocker = File(dir, "plugin.a.jsonl.tmp")
        assertTrue(blocker.mkdirs())
        File(blocker, "keep").writeText("x")
        runBlocking { store.append(record()).join() }
        assertTrue(
            warnings.any { it.first == "run record write failed" && it.second is IOException },
        )
        assertTrue(runBlocking { store.list("plugin.a") }.isEmpty())

        // The store keeps working once the blocker is gone.
        File(blocker, "keep").delete()
        assertTrue(blocker.delete())
        runBlocking { store.append(record(startedAt = 5)).join() }
        assertEquals(1, runBlocking { store.list("plugin.a") }.size)
    }
}
