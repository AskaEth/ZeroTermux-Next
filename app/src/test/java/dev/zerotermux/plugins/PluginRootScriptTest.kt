package dev.zerotermux.plugins

import dev.zerotermux.environment.PackageManager
import dev.zerotermux.plugins.data.PluginScriptLaunch
import dev.zerotermux.plugins.data.PluginScriptRunner
import dev.zerotermux.runtime.ChrootOptions
import dev.zerotermux.runtime.HandBack
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.TEST_TERMUX_APP
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.ZtRoot
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The su script of a plugin run: engine pid recording and ownership hand-back compose in one block. */
class PluginRootScriptTest {
    private val nld = "/data/app/~~abc==/dev.zerotermux-xyz==/lib/arm64"
    private val filesDir = "/data/user/0/dev.zerotermux/files"
    private val rootfs = "$filesDir/envs/debian/rootfs"

    private fun paths() = RuntimePaths(
        nativeLibraryDir = nld,
        filesDir = filesDir,
        prootTempDir = "$filesDir/tmp",
        chrootNgTempDir = "$filesDir/cng-tmp",
        suPath = "/system/bin/su",
        environment = mapOf("PATH" to "/system/bin:/system/xbin"),
        termuxApp = TEST_TERMUX_APP,
    )

    @Test
    fun aRuriPluginRunRecordsTheEngineAndHandsTheDataBackInOneScript() {
        val launch = ChrootLaunch.launch(
            paths(), rootfs, ChrootOptions(), "/bin/sh", listOf("/opt/zerotermux/plugins/p/scripts/info.sh"),
        ).copy(handBack = HandBack("$filesDir/plugin-data/p", filesDir))
        val script = PluginScriptRunner.rootScript(launch, File("/tmp/engine.pid"), File("/tmp/ready"))
        val lines = script.trimEnd().lines()
        val program = "$nld/libztroot.so"
        // The program path is quoted like any other shell word (the app's path has `~` and `=`).
        val record = ZtRoot.commandLine(program, ZtRoot.Command("exec-record", listOf("/tmp/engine.pid", "--ready", "/tmp/ready", "--")))
        val chown = ZtRoot.commandLine(
            program,
            ZtRoot.Command("chown-tree", listOf("$filesDir/plugin-data/p", "--like", filesDir)),
        )

        // One block: the engine is the recording process (it execs into ruri), then the hand-back,
        // and the engine's own status is what the script exits with.
        assertEquals("{", lines.first())
        assertTrue(lines[1].startsWith("$record "))
        assertTrue(lines[1].contains("libruri.so"))
        assertEquals("s=\$?", lines[2])
        assertEquals("$chown >/dev/null", lines[3])
        assertEquals(listOf("exit \$s", "}"), lines.takeLast(2))
    }

    @Test
    fun aSuScriptWithoutAHandBackOnlyRecordsTheEngine() {
        val launch = ChrootLaunch.launch(paths(), rootfs, ChrootOptions(), "/bin/sh", emptyList())
        val lines = PluginScriptRunner.rootScript(launch, File("/tmp/e"), File("/tmp/r")).trimEnd().lines()
        val record = ZtRoot.commandLine(
            "$nld/libztroot.so",
            ZtRoot.Command("exec-record", listOf("/tmp/e", "--ready", "/tmp/r", "--")),
        )
        assertTrue(lines.last().startsWith("exec $record "))
    }

    @Test
    fun aRequirementPreludeInTheProgramKeepsTheRecordedExecLineIntact() {
        val prelude = PluginScriptLaunch.requirementPrelude(
            PackageManager.Apk,
            listOf(RequiredCommandPlan("curl", "curl", "sudo apk add curl")),
        )!!
        val launch = ChrootLaunch.launch(
            paths(), rootfs, ChrootOptions(), "/bin/sh",
            listOf("-c", "$prelude; exec /bin/sh \"\$@\"", "sh", "/opt/zerotermux/plugins/p/scripts/info.sh"),
        ).copy(handBack = HandBack("$filesDir/plugin-data/p", filesDir))
        val lines = PluginScriptRunner.rootScript(launch, File("/tmp/e"), File("/tmp/r")).trimEnd().lines()
        // Block braces, the recorded engine command, status, hand-back and exit: nothing split off.
        assertEquals(6, lines.size)
        assertTrue(lines[1].contains("exec-record"))
        assertTrue(lines[1].contains("command -v"))
    }
}
