package dev.zerotermux.runtime

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Runs the bundled zt.sh through a real POSIX shell: every helper must emit the JSON the
 * script protocol expects, with strings escaped well enough for org.json to read back.
 */
class ZtScriptTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /** src/main/assets/zt.sh, found by walking up from the test working directory. */
    private fun ztLib(): File {
        var dir = File(System.getProperty("user.dir")).absoluteFile
        while (true) {
            val candidate = File(dir, "src/main/assets/zt.sh")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
                ?: error("zt.sh not found above ${System.getProperty("user.dir")}")
        }
    }

    /** Runs [script] with /bin/sh and ZT_PLUGIN_LIB pointing at the bundled zt.sh. */
    private fun sh(script: String): String {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val file = temporaryFolder.newFile("zt-test.sh")
        file.writeText(script)
        val process = ProcessBuilder("/bin/sh", file.path)
            .apply { environment()["ZT_PLUGIN_LIB"] = ztLib().path }
            .start()
        val out = process.inputStream.readBytes().toString(Charsets.UTF_8)
        val err = process.errorStream.readBytes().toString(Charsets.UTF_8)
        val code = process.waitFor()
        assertEquals("script failed:\n$script\nstderr: $err", 0, code)
        return out
    }

    private fun jsonLines(output: String): List<JSONObject> =
        output.lineSequence().filter { it.isNotBlank() }.map { JSONObject(it) }.toList()

    @Test
    fun jsonStringEscapesQuotesBackslashControlsAndUtf8() {
        val out = sh(
            """
            . "${'$'}ZT_PLUGIN_LIB"
            text=$(printf 'a"b\\c\nd\te\af 中文"尾"')
            printf '{"v":%s}\n' "$(zt_json_string "${'$'}text")"
            printf '{"e":%s}\n' "$(zt_json_string '')"
            """.trimIndent(),
        )
        val lines = jsonLines(out)
        assertEquals("a\"b\\c\nd\te\u0007f 中文\"尾\"", lines[0].getString("v"))
        assertEquals("", lines[1].getString("e"))
    }

    @Test
    fun eventsEmitProtocolJson() {
        val out = sh(
            """
            . "${'$'}ZT_PLUGIN_LIB"
            zt_status "完成 \"ok\""
            zt_progress 0.4
            zt_progress 1.0
            zt_progress null
            zt_ok "done"
            zt_fail "bad \"x\""
            zt_text "信息"
            zt_open "https://example.com/a?b=c&d=e"
            """.trimIndent(),
        )
        val lines = jsonLines(out)
        assertEquals(8, lines.size)
        assertEquals("完成 \"ok\"", lines[0].getString("status"))
        assertEquals(0.4, lines[1].getDouble("progress"), 0.0001)
        assertEquals(1.0, lines[2].getDouble("progress"), 0.0001)
        assertTrue(lines[3].isNull("progress"))
        assertTrue(lines[4].getBoolean("ok"))
        assertEquals("done", lines[4].getString("message"))
        assertFalse(lines[5].getBoolean("ok"))
        assertEquals("bad \"x\"", lines[5].getString("error"))
        assertEquals("信息", lines[6].getString("text"))
        assertEquals("https://example.com/a?b=c&d=e", lines[7].getString("open"))
    }

    @Test
    fun pickFollowsLocaleFallback() {
        val out = sh(
            """
            . "${'$'}ZT_PLUGIN_LIB"
            pick() { _o=${'$'}(zt_pick "${'$'}@") && printf '%s\n' "${'$'}_o" || printf 'NONE\n'; }
            ZT_LOCALE=zh-CN
            pick en=English zh=中文 zh-CN=繁中
            ZT_LOCALE=zh-TW
            pick en=English zh=中文 zh-CN=繁中
            ZT_LOCALE=fr
            pick en=English zh=中文 zh-CN=繁中 fr=Français
            ZT_LOCALE=de
            pick en=English zh=中文
            pick zh=中文
            """.trimIndent(),
        )
        assertEquals(
            listOf("繁中", "中文", "Français", "English", "NONE"),
            out.lineSequence().filter { it.isNotEmpty() }.toList(),
        )
    }

    @Test
    fun progressRejectsNonNumbers() {
        val out = sh(
            """
            . "${'$'}ZT_PLUGIN_LIB"
            zt_progress abc && echo BAD || echo rejected
            zt_progress 1.5.2 && echo BAD || echo rejected
            zt_progress .5 && echo BAD || echo rejected
            zt_progress 01 && echo BAD || echo rejected
            zt_progress 1.5 && echo BAD || echo rejected
            zt_progress 2 && echo BAD || echo rejected
            zt_progress 0.5.5 && echo BAD || echo rejected
            zt_progress '' && echo BAD || echo rejected
            """.trimIndent(),
        )
        assertEquals(
            List(8) { "rejected" },
            out.lineSequence().filter { it.isNotEmpty() }.toList(),
        )
    }

    @Test
    fun applyAndEnvironmentBuildTheirObjects() {
        val out = sh(
            """
            . "${'$'}ZT_PLUGIN_LIB"
            zt_apply fontSize=16 colorScheme='{"foreground":"#fff"}' extraKeys='{"rows":[["ESC"]]}'
            zt_apply
            zt_apply fontSize=30 && echo BAD || echo rejected
            zt_apply fontSize=abc && echo BAD || echo rejected
            zt_environment name='新名字' loginShell='/bin/bash'
            zt_environment newProfile='{"isolate":true,"memoryLimitMb":2048}'
            zt_environment profile='p1' newProfile='{}' && echo BAD || echo rejected
            zt_environment bogus=1 && echo BAD || echo rejected
            """.trimIndent(),
        )
        val lines = out.lineSequence().filter { it.isNotEmpty() }.toList()
        assertEquals(8, lines.size)

        val apply = JSONObject(lines[0])
        assertEquals(16, apply.getInt("fontSize"))
        assertEquals("#fff", apply.getJSONObject("colorScheme").getString("foreground"))
        assertEquals("ESC", apply.getJSONObject("extraKeys").getJSONArray("rows")
            .getJSONArray(0).getString(0))
        // No arguments prints an empty object, which the protocol reads as absent.
        assertEquals(0, JSONObject(lines[1]).length())
        assertEquals("rejected", lines[2])
        assertEquals("rejected", lines[3])

        val env = JSONObject(lines[4])
        assertEquals("新名字", env.getString("name"))
        assertEquals("/bin/bash", env.getString("loginShell"))
        val spec = JSONObject(lines[5]).getJSONObject("newProfile")
        assertTrue(spec.getBoolean("isolate"))
        assertEquals(2048, spec.getInt("memoryLimitMb"))
        // profile and newProfile never go together — the protocol refuses the pair.
        assertEquals("rejected", lines[6])
        assertEquals("rejected", lines[7])
    }

    @Test
    fun uiUpdateAndResponseHelpersEmitProtocolLines() {
        val out = sh(
            """
            . "${'$'}ZT_PLUGIN_LIB"
            zt_ui_update values='{"title":"Hi"}' message='done "ok"' close
            zt_ui_update page='stats' close=false
            zt_ok_ex "\"apply\":$(zt_apply fontSize=16),\"message\":$(zt_json_string 'done')"
            zt_fail_ex "\"error\":$(zt_json_string 'no'),\"environment\":$(zt_environment name='x')"
            zt_data '{"foreground":"#fff","ansi":[]}'
            zt_content "$(zt_json_string 'tool result')"
            zt_checked true
            zt_checked maybe && echo BAD || echo rejected
            """.trimIndent(),
        )
        val raw = out.lineSequence().filter { it.isNotEmpty() }.toList()
        assertEquals(8, raw.size)
        assertEquals("rejected", raw.last())
        val lines = raw.dropLast(1).map { JSONObject(it) }

        val update = lines[0].getJSONObject("ui")
        assertEquals("Hi", update.getJSONObject("values").getString("title"))
        assertEquals("done \"ok\"", update.getString("message"))
        assertTrue(update.getBoolean("close"))
        assertEquals("stats", lines[1].getJSONObject("ui").getString("page"))
        assertFalse(lines[1].getJSONObject("ui").getBoolean("close"))

        assertTrue(lines[2].getBoolean("ok"))
        assertEquals(16, lines[2].getJSONObject("apply").getInt("fontSize"))
        assertEquals("done", lines[2].getString("message"))
        assertFalse(lines[3].getBoolean("ok"))
        assertEquals("no", lines[3].getString("error"))
        assertEquals("x", lines[3].getJSONObject("environment").getString("name"))
        assertEquals("#fff", lines[4].getJSONObject("data").getString("foreground"))
        assertEquals("tool result", lines[5].getString("content"))
        assertTrue(lines[6].getBoolean("checked"))
    }
}
