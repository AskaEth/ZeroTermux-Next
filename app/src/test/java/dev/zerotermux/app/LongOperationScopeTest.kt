package dev.zerotermux.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deletes, plugin imports and install cancels are long operations: on the composition
 * scope a rotation cancels them mid-flight and the in-flight marks die with the
 * composition. They must run on the view model's scope and report through state the
 * pages collect. Source-level check, like ShortcutEntryPointTest: the wiring lives in
 * composables a JVM test cannot instantiate.
 */
class LongOperationScopeTest {
    private val app = File("src/main/java/dev/zerotermux/app/ZeroTermuxApp.kt").readText()
    private val viewModel = File("src/main/java/dev/zerotermux/app/PrototypeViewModel.kt").readText()

    @Test
    fun `the app composable keeps no coroutine scope of its own`() {
        assertFalse(
            "long operations must not launch on rememberCoroutineScope — rotation cancels it",
            app.contains("rememberCoroutineScope") || Regex("""\bscope\.launch\b""").containsMatchIn(app),
        )
    }

    @Test
    fun `deletes and install cancel are view model calls`() {
        assertTrue(app.contains("model.deleteEnvironment("))
        assertTrue(app.contains("model.deleteEnvironments("))
        assertTrue(app.contains("model.confirmPluginImport("))
        assertTrue(app.contains("model.importPlugin("))
        assertTrue(app.contains("model::cancelInstall"))
        listOf("deleteEnvironment", "deleteEnvironments", "cancelInstall", "importPlugin", "confirmPluginImport")
            .forEach { name ->
                assertTrue("PrototypeViewModel.$name missing", Regex("""fun $name\(""").containsMatchIn(viewModel))
            }
    }
}
