package dev.zerotermux.plugins

import dev.zerotermux.environment.PackageManager
import dev.zerotermux.plugins.data.PluginScriptLaunch
import java.io.File
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The shell prelude that installs a plugin's missing `requires.commands` before its script runs. */
class PluginRequirementPreludeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun plan(name: String, pkg: String = name) = RequiredCommandPlan(name, pkg, "sudo apk add $pkg")

    private data class Run(val code: Int, val out: String, val err: String)

    /** Runs [prelude] under the host's sh with a fake `apk` first on PATH. */
    private fun run(prelude: String, apk: String): Run {
        assumeTrue(File("/bin/sh").canExecute())
        val bin = tmp.newFolder()
        File(bin, "apk").apply { writeText("#!/bin/sh\n$apk\n"); setExecutable(true) }
        val process = ProcessBuilder("/bin/sh", "-c", prelude)
            .apply { environment()["PATH"] = bin.path + ":/usr/bin:/bin" }
            .start()
        val out = process.inputStream.readBytes().decodeToString()
        val err = process.errorStream.readBytes().decodeToString()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS))
        return Run(process.exitValue(), out, err)
    }

    @Test
    fun nothingToInstallMeansNoPrelude() {
        assertNull(PluginScriptLaunch.requirementPrelude(PackageManager.Apk, emptyList()))
        // An entry the manager has no package for has no install line either.
        assertNull(PluginScriptLaunch.requirementPrelude(PackageManager.Apk, listOf(RequiredCommandPlan("x", null, null))))
        assertNull(PluginScriptLaunch.requirementPrelude(null, listOf(plan("curl"))))
    }

    @Test
    fun thePreludeIsOneLineSoARootScriptStillEndsInItsExecLine() {
        val prelude = PluginScriptLaunch.requirementPrelude(
            PackageManager.Apk, listOf(plan("curl"), plan("jq")),
        )!!
        assertFalse(prelude.contains('\n'))
    }

    @Test
    fun aPresentCommandIsLeftAlone() {
        val prelude = PluginScriptLaunch.requirementPrelude(PackageManager.Apk, listOf(plan("sh")))!!
        val result = run(prelude, "echo installer-ran >&2; exit 1")
        assertEquals(0, result.code)
        assertEquals("", result.out)
        assertFalse(result.err.contains("installer-ran"))
    }

    @Test
    fun aMissingCommandIsInstalledWithoutTouchingStandardOutput() {
        val marker = File(tmp.newFolder(), "log")
        val prelude = PluginScriptLaunch.requirementPrelude(PackageManager.Apk, listOf(plan("zt-fake-tool")))!!
        // The fake apk makes the command appear next to itself, like a real install would, and is noisy.
        val result = run(
            prelude,
            "echo \"\$*\" >> '${marker.path}'; echo noisy-output; " +
                "if [ \"\$1\" = add ]; then printf '#!/bin/sh\\n' > \"\$(dirname \"\$0\")/\$2\"; chmod +x \"\$(dirname \"\$0\")/\$2\"; fi",
        )
        assertEquals(0, result.code)
        assertEquals("", result.out)
        assertTrue(result.err.contains("noisy-output"))
        // Index first, then the install, with `sudo` dropped.
        assertEquals(listOf("update", "add zt-fake-tool"), marker.readLines())
    }

    @Test
    fun aFailedInstallAnswersWithTheReasonAsAProtocolResponse() {
        val prelude = PluginScriptLaunch.requirementPrelude(PackageManager.Apk, listOf(plan("zt-fake-tool", "fake-pkg")))!!
        val result = run(prelude, "exit 1")
        assertEquals(0, result.code)
        val response = JSONObject(result.out.trim())
        assertFalse(response.getBoolean("ok"))
        assertEquals("Cannot install the command 'zt-fake-tool' with: apk add fake-pkg", response.getString("error"))
    }

    @Test
    fun aFailedInstallReportsANameWithBackslashesIntact() {
        // JSONObject writes the backslash as \\; a shell echo would read it back as \t.
        val prelude = PluginScriptLaunch.requirementPrelude(
            PackageManager.Apk, listOf(plan("odd\\tool", "odd-tool")),
        )!!
        val result = run(prelude, "exit 1")
        assertEquals(0, result.code)
        val response = JSONObject(result.out.trim())
        assertFalse(response.getBoolean("ok"))
        assertEquals(
            "Cannot install the command 'odd\\tool' with: apk add odd-tool",
            response.getString("error"),
        )
    }

    @Test
    fun anUncarriableNameFailsTheRunInsteadOfBeingSkipped() {
        // A newline would split the one-line prelude exec-record reads, and no other unsafe
        // word can be looked up either; the run answers ok:false rather than let the script
        // start without its declared command.
        val prelude = PluginScriptLaunch.requirementPrelude(
            PackageManager.Apk, listOf(plan("a\nb", "apk-tool")),
        )!!
        assertFalse(prelude.contains('\n'))
        val result = run(prelude, "echo installer-ran >&2; exit 1")
        assertEquals(0, result.code)
        assertFalse(result.err.contains("installer-ran"))
        val response = JSONObject(result.out.trim())
        assertFalse(response.getBoolean("ok"))
        assertTrue(response.getString("error").contains("a\nb"))
    }

    @Test
    fun anUncarriablePackageFailsOnlyWhenTheCommandIsMissing() {
        // The package is only the means to install: where the command already exists the
        // declaration is never consulted, but a missing command cannot be installed safely.
        val prelude = PluginScriptLaunch.requirementPrelude(
            PackageManager.Apk, listOf(plan("zt-missing", "cu\nrl")),
        )!!
        assertFalse(prelude.contains('\n'))
        val failed = run(prelude, "exit 1")
        val response = JSONObject(failed.out.trim())
        assertFalse(response.getBoolean("ok"))
        assertTrue(response.getString("error").contains("zt-missing"))
        assertTrue(response.getString("error").contains("cu\nrl"))

        val present = PluginScriptLaunch.requirementPrelude(
            PackageManager.Apk, listOf(plan("sh", "cu\nrl")),
        )!!
        val result = run(present, "echo installer-ran >&2; exit 1")
        assertEquals(0, result.code)
        assertEquals("", result.out)
        assertFalse(result.err.contains("installer-ran"))
    }

    @Test
    fun anOptionShapedOrEmptyPackageNeverReachesTheInstaller() {
        val marker = File(tmp.newFolder(), "calls")
        for (pkg in listOf("", "-y", "--assume-yes")) {
            val prelude = PluginScriptLaunch.requirementPrelude(
                PackageManager.Apk, listOf(plan("zt-missing", pkg)),
            )!!
            val result = run(prelude, "echo \"\$*\" >> '${marker.path}'; exit 1")
            assertEquals(0, result.code)
            assertFalse(JSONObject(result.out.trim()).getBoolean("ok"))
        }
        // Nothing was refreshed or installed for any of them.
        assertFalse(marker.exists())
    }

    @Test
    fun thePackageNameReachesTheInstallerAsOneLiteralArgument() {
        val marker = File(tmp.newFolder(), "pwned")
        val log = File(tmp.newFolder(), "args")
        // Metacharacters are safe inside the quoted argument: they reach apk as text.
        val pkg = "safe; touch ${marker.path}"
        val prelude = PluginScriptLaunch.requirementPrelude(
            PackageManager.Apk, listOf(plan("zt-tool", pkg)),
        )!!
        val result = run(
            prelude,
            "printf '%s\\n' \"\$@\" >> '${log.path}'; " +
                "printf '#!/bin/sh\\n' > \"\$(dirname \"\$0\")/zt-tool\"; chmod +x \"\$(dirname \"\$0\")/zt-tool\"",
        )
        assertEquals(0, result.code)
        assertEquals("", result.out)
        assertEquals(listOf("update", "add", pkg), log.readLines())
        assertFalse(marker.exists())
    }

    @Test
    fun anUnmappedEntryIsSkippedLikeBefore() {
        // packageName null means the environment's manager has no mapping for the command:
        // the contribution does not apply here, so nothing is checked or installed.
        assertNull(
            PluginScriptLaunch.requirementPrelude(
                PackageManager.Apk, listOf(RequiredCommandPlan("x", null, "sudo apk add x")),
            ),
        )
        val good = PluginScriptLaunch.requirementPrelude(PackageManager.Apk, listOf(plan("curl")))!!
        assertEquals(
            good,
            PluginScriptLaunch.requirementPrelude(
                PackageManager.Apk,
                listOf(RequiredCommandPlan("x", null, "sudo apk add x"), plan("curl")),
            )!!,
        )
    }

    @Test
    fun theInstallNeverReadsTheScriptsRequestFromStandardInput() {
        assumeTrue(File("/bin/sh").canExecute())
        val bin = tmp.newFolder()
        // An installer that reads standard input, as a prompting package manager would.
        File(bin, "apk").apply {
            writeText(
                "#!/bin/sh\ncat >/dev/null\n" +
                    "if [ \"\$1\" = add ]; then printf '#!/bin/sh\\n' > \"\$(dirname \"\$0\")/\$2\"; chmod +x \"\$(dirname \"\$0\")/\$2\"; fi\n",
            )
            setExecutable(true)
        }
        val prelude = PluginScriptLaunch.requirementPrelude(PackageManager.Apk, listOf(plan("zt-fake-tool")))!!
        val script = File(tmp.newFolder(), "s.sh").apply { writeText("$prelude\ncat\n") }
        val process = ProcessBuilder("/bin/sh", script.path)
            .apply { environment()["PATH"] = bin.path + ":/usr/bin:/bin" }
            .start()
        process.outputStream.use { it.write("request\n".toByteArray()) }
        val out = process.inputStream.readBytes().decodeToString()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS))
        assertEquals("request\n", out)
    }
}
