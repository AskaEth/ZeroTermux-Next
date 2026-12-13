package dev.zerotermux.plugins.entry

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source-level checks for the entry-point wiring the JVM tests cannot exercise: the
 * manifest must declare the boot permission and the three components, the trampoline
 * class the shortcuts name must exist where [PluginEntryContract.TRAMPOLINE_CLASS]
 * says, and MainActivity must consume the handoff token.
 */
class PluginEntryManifestTest {

    private val manifest = File("src/main/AndroidManifest.xml").readText()
    private val mainActivity = File("src/main/java/dev/zerotermux/MainActivity.kt").readText()

    @Test
    fun `manifest declares boot permission and entry components`() {
        assertTrue(manifest.contains("android.permission.RECEIVE_BOOT_COMPLETED"))
        assertTrue(manifest.contains(".plugins.data.PluginBootReceiver"))
        assertTrue(manifest.contains(".plugins.data.PluginBootJobService"))
        assertTrue(manifest.contains(".plugins.data.PluginEntryPinReceiver"))
        assertTrue(manifest.contains(".app.PluginEntryActivity"))
        assertTrue(manifest.contains("android.intent.action.BOOT_COMPLETED"))
    }

    @Test
    fun `trampoline class name matches the activity on disk`() {
        val path = PluginEntryContract.TRAMPOLINE_CLASS
            .removePrefix("dev.zerotermux.")
            .replace('.', '/') + ".kt"
        val file = File("src/main/java/dev/zerotermux/$path")
        assertTrue("missing trampoline $file", file.isFile)
        assertTrue(file.readText().contains("class PluginEntryActivity"))
    }

    @Test
    fun `main activity consumes the entry handoff`() {
        assertTrue(mainActivity.contains("PluginEntryHandoff.consume"))
        assertTrue(mainActivity.contains("PluginEntryRequests"))
    }
}
