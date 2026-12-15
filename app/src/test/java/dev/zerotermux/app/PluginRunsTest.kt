package dev.zerotermux.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginRun
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.PluginRunProgress
import dev.zerotermux.plugins.PluginRunResult
import dev.zerotermux.plugins.PluginRunState
import dev.zerotermux.plugins.ScriptFailureKind

class PluginRunsTest {

    private fun run(
        id: String,
        state: PluginRunState = PluginRunState.Running,
        mode: PluginRunMode = PluginRunMode.Background,
        result: PluginRunResult? = null,
    ) = PluginRun(
        id = id,
        pluginId = "dev.example.mirror",
        contributionId = "switch",
        environmentId = 7,
        kind = PluginKind.Action,
        mode = mode,
        title = LocalizedText(mapOf("en" to "Switch mirror", "zh" to "切换镜像")),
        sessionId = if (mode == PluginRunMode.Session) 42L else null,
        startedAt = 1_700_000_000_000,
        progress = PluginRunProgress.Fraction(0.4),
        status = "working",
        state = state,
        finishedAt = result?.let { 1_700_000_060_000 },
    )

    /** Decodes [raw] expecting [PluginRunRecordCodec.Decoded.Loaded]; drops the log. */
    private fun decodeLoaded(raw: String?): Map<String, PluginRun> {
        val decoded = PluginRunRecordCodec.decode(raw) { _, _, _ -> }
        assertTrue(decoded is PluginRunRecordCodec.Decoded.Loaded)
        return (decoded as PluginRunRecordCodec.Decoded.Loaded).runs
    }

    @Test
    fun codecRoundTripsEveryFieldAndResult() {
        val results = listOf(
            PluginRunResult.Succeeded(message = "done", open = "https://example.com"),
            PluginRunResult.Failed(ScriptFailureKind.Timeout, "slow", null),
            PluginRunResult.Failed(null, "denied", "vnc://host:1"),
            PluginRunResult.Cancelled,
            PluginRunResult.Interrupted,
            PluginRunResult.SessionEnded(exitCode = 0),
            PluginRunResult.SessionEnded(exitCode = null),
        )
        for (result in results) {
            val original = run(
                "run-1",
                state = PluginRunState.Finished(result),
                result = result,
            )
            val decoded = decodeLoaded(PluginRunRecordCodec.encode(mapOf("run-1" to original)))
            assertEquals(mapOf("run-1" to original), decoded)
        }
    }

    @Test
    fun codecKeepsSessionRunsApartFromBackgroundOnes() {
        val session = run(
            "run-2",
            state = PluginRunState.Finished(PluginRunResult.SessionEnded(3)),
            mode = PluginRunMode.Session,
            result = PluginRunResult.SessionEnded(3),
        )
        val decoded = decodeLoaded(PluginRunRecordCodec.encode(mapOf("run-2" to session)))
        val restored = decoded.getValue("run-2")
        assertEquals(PluginRunMode.Session, restored.mode)
        assertEquals(42L, restored.sessionId)
        assertEquals(PluginRunResult.SessionEnded(3), (restored.state as PluginRunState.Finished).result)
    }

    @Test
    fun codecMarksStillRunningRecordsInterrupted() {
        // The run's process died with the app: on the next launch it reads as interrupted,
        // which the interface shows apart from a cancelled or failed run.
        val raw = PluginRunRecordCodec.encode(
            mapOf(
                "run-3" to run("run-3"),
                "run-4" to run("run-4", state = PluginRunState.Finished(PluginRunResult.Cancelled)),
            ),
        )
        val decoded = decodeLoaded(raw)
        assertEquals(
            PluginRunResult.Interrupted,
            (decoded.getValue("run-3").state as PluginRunState.Finished).result,
        )
        assertEquals(
            PluginRunResult.Cancelled,
            (decoded.getValue("run-4").state as PluginRunState.Finished).result,
        )
    }

    @Test
    fun codecDecodesCorruptDataToEmpty() {
        // null is "no records saved"; anything that is not a JSON array is unreadable —
        // answering it with an empty map would let the next save write "[]" over it.
        assertTrue(decodeLoaded(null).isEmpty())
        assertEquals(
            PluginRunRecordCodec.Decoded.Unreadable,
            PluginRunRecordCodec.decode("not json") { _, _, _ -> },
        )
        assertEquals(
            PluginRunRecordCodec.Decoded.Unreadable,
            PluginRunRecordCodec.decode("{}") { _, _, _ -> },
        )
    }

    @Test
    fun codecSkipsOnlyTheCorruptRecord() {
        // One undecodable entry must not take the readable records down with it, and the
        // skip is logged instead of silent.
        val good = JSONArray(
            PluginRunRecordCodec.encode(mapOf("run-1" to run("run-1"))),
        ).getJSONObject(0)
        val raw = JSONArray()
            .put(JSONObject().put("id", "run-bad"))
            .put(good)
            .toString()
        val logs = mutableListOf<String>()
        val decoded = PluginRunRecordCodec.decode(raw) { _, message, _ -> logs.add(message) }
        assertTrue(decoded is PluginRunRecordCodec.Decoded.Loaded)
        assertEquals(setOf("run-1"), (decoded as PluginRunRecordCodec.Decoded.Loaded).runs.keys)
        assertEquals(1, logs.size)
    }

    @Test
    fun codecLogsUnreadableValue() {
        val logs = mutableListOf<String>()
        PluginRunRecordCodec.decode("not json") { _, message, _ -> logs.add(message) }
        assertEquals(1, logs.size)
    }

    @Test
    fun codecToleratesMissingOptionalFields() {
        // Records written before a field existed still decode: no title, no progress,
        // no status, and a finished run without finishedAt.
        val raw = JSONArray().put(
            JSONObject()
                .put("id", "run-5")
                .put("pluginId", "dev.example.mirror")
                .put("contributionId", "info")
                .put("environmentId", 3)
                .put("kind", "info")
                .put("state", "finished")
                .put("startedAt", 1L)
                .put("result", JSONObject().put("type", "succeeded")),
        ).toString()
        val restored = decodeLoaded(raw).getValue("run-5")
        assertNull(restored.title)
        assertEquals(PluginRunProgress.Unknown, restored.progress)
        assertNull(restored.status)
        assertNull(restored.sessionId)
        assertEquals(
            PluginRunResult.Succeeded(null, null),
            (restored.state as PluginRunState.Finished).result,
        )
    }
}
