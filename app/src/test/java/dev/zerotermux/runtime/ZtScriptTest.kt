package dev.zerotermux.runtime

import java.io.File
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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

    private companion object {
        /** Generous bound: the longest script here finishes in well under a second. */
        const val SH_TIMEOUT_SECONDS = 60L
    }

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

    /**
     * Runs [script] with /bin/sh and ZT_PLUGIN_LIB pointing at the bundled zt.sh.
     * Output goes to files, not pipes: a stuck script must fail the test, never hang
     * the suite — a backgrounded child inheriting a pipe would hold readBytes() open
     * past the script's own exit. stdin is closed up front so a script that reads it
     * sees EOF instead of waiting on the test process.
     */
    private fun sh(script: String): String {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val file = temporaryFolder.newFile("zt-test.sh")
        file.writeText(script)
        val outFile = temporaryFolder.newFile("zt-test.out")
        val errFile = temporaryFolder.newFile("zt-test.err")
        val process = ProcessBuilder("/bin/sh", file.path)
            .redirectOutput(outFile)
            .redirectError(errFile)
            .apply { environment()["ZT_PLUGIN_LIB"] = ztLib().path }
            .start()
        process.outputStream.close()
        if (!process.waitFor(SH_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
            fail(
                "script did not finish in ${SH_TIMEOUT_SECONDS}s:\n$script\n" +
                    "stdout so far:\n${outFile.readText()}\nstderr so far:\n${errFile.readText()}",
            )
        }
        val out = outFile.readText()
        val err = errFile.readText()
        assertEquals("script failed:\n$script\nstderr: $err", 0, process.exitValue())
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

    @Test
    fun hostChannelHelpersSpeakChannelProtocol() {
        val dir = java.nio.file.Files.createTempDirectory("zt-host-sh").toFile()
        try {
            val reqFifo = java.io.File(dir, "req")
            val resFifo = java.io.File(dir, "res")
            val logFile = java.io.File(dir, "req.jsonl")
            val ztSh = java.io.File("app/src/main/assets/zt.sh").let {
                if (it.isFile) it else java.io.File("src/main/assets/zt.sh")
            }
            val out = sh(
                """
                mkfifo "${reqFifo.absolutePath}" "${resFifo.absolutePath}"
                (
                    exec 3<>"${reqFifo.absolutePath}"
                    exec 4<>"${resFifo.absolutePath}"
                    while IFS= read -r line <&3; do
                        [ "${'$'}line" = "__STOP__" ] && break
                        printf '%s\n' "${'$'}line" >> "${logFile.absolutePath}"
                        id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/^{\"id\":\"\([^"]*\)".*/\1/p')
                        case "${'$'}line" in
                            *'"call":"notify"'*) printf '{"id":"%s","ok":true,"result":{"id":"p:n1"}}\n' "${'$'}id" >&4 ;;
                            *'"call":"clipboard.get"'*) printf '{"id":"%s","ok":true,"result":{"text":"hello\\nworld"}}\n' "${'$'}id" >&4 ;;
                            *'"call":"clipboard.set"'*) printf '{"id":"%s","ok":true,"result":null}\n' "${'$'}id" >&4 ;;
                            *'"call":"share"'*) printf '{"id":"%s","ok":true,"result":null}\n' "${'$'}id" >&4 ;;
                            *'"call":"open"'*) printf '{"id":"%s","ok":true,"result":{"opened":true}}\n' "${'$'}id" >&4 ;;
                            *'"call":"pick-file"'*) printf '{"id":"%s","ok":true,"result":{"path":"/var/lib/zerotermux/plugins/p/picked.txt","name":"picked.txt"}}\n' "${'$'}id" >&4 ;;
                            *'"call":"save-file"'*) printf '{"id":"%s","ok":true,"result":{"saved":true}}\n' "${'$'}id" >&4 ;;
                            *'"call":"vibrate"'*) printf '{"id":"%s","ok":true,"result":null}\n' "${'$'}id" >&4 ;;
                            *'"call":"secret.get"'*) printf '{"id":"%s","ok":true,"result":"s3cr3t-val"}\n' "${'$'}id" >&4 ;;
                            *'"call":"call"'*) printf '{"id":"%s","ok":true,"result":{"pong":1}}\n' "${'$'}id" >&4 ;;
                        esac
                    done
                ) &
                responder_pid=${'$'}!
                . "${ztSh.absolutePath}"
                export ZT_HOST_REQ="${reqFifo.absolutePath}"
                export ZT_HOST_RES="${resFifo.absolutePath}"
                zt_notify "Title" "Body" "n1"
                CLIP=${'$'}(zt_clipboard_get)
                zt_clipboard_set "abc"
                zt_share text="hi" title="T"
                zt_open "https://example.com"
                PICKED=${'$'}(zt_pick_file)
                zt_save_file "/var/lib/zerotermux/plugins/p/out.zip" "out.zip" "application/zip"
                zt_vibrate 120
                SEC=${'$'}(zt_secret api_key)
                CALLRES=${'$'}(zt_call "dev.other.p" "ping" '{"x":1}')
                printf '__STOP__\n' > "${reqFifo.absolutePath}"
                wait "${'$'}responder_pid"
                printf 'CLIP=%s\nPICKED=%s\nSEC=%s\nCALLRES=%s\n' "${'$'}CLIP" "${'$'}PICKED" "${'$'}SEC" "${'$'}CALLRES"
                """.trimIndent(),
            )
            assertTrue("unexpected output: $out", "PICKED=/var/lib/zerotermux/plugins/p/picked.txt" in out)
            assertTrue("unexpected output: $out", "SEC=s3cr3t-val" in out)
            assertTrue("unexpected output: $out", "\"pong\":1" in out)
            val reqLines = logFile.readLines().map { JSONObject(it) }
            assertEquals(10, reqLines.size)
            assertEquals("notify", reqLines[0].getString("call"))
            assertEquals("clipboard.get", reqLines[1].getString("call"))
            assertEquals("clipboard.set", reqLines[2].getString("call"))
            assertEquals("share", reqLines[3].getString("call"))
            assertEquals("open", reqLines[4].getString("call"))
            assertEquals("pick-file", reqLines[5].getString("call"))
            assertEquals("save-file", reqLines[6].getString("call"))
            assertEquals("vibrate", reqLines[7].getString("call"))
            assertEquals("secret.get", reqLines[8].getString("call"))
            assertEquals("call", reqLines[9].getString("call"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
