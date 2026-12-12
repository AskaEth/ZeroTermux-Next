package dev.zerotermux.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The termlib sources are compiled into this module from upstream/termlib.json, with the
 * mouse JNI added by upstream/patches/termlib/01-mouse-and-modes-jni.patch. These checks pin
 * the new API surface by name so an upstream bump that drops it fails here instead of
 * breaking the terminal silently. Loading the classes would pull in the native library,
 * which is absent on the JVM, so everything runs with initialize=false like
 * TermlibScrollbackTest; the functional check lives in TermlibMouseInstrumentation.
 */
class TermlibMouseApiTest {
    private val loader = javaClass.classLoader

    private fun termlibClass(name: String) = Class.forName("org.connectbot.terminal.$name", false, loader)

    @Test
    fun theNativeClassDeclaresTheMouseEntryPoints() {
        val native = termlibClass("TerminalNative")
        val callbacks = termlibClass("TerminalCallbacks")
        val int = Int::class.javaPrimitiveType
        val move = native.getDeclaredMethod(
            "nativeDispatchMouseMove",
            Long::class.javaPrimitiveType, callbacks, int, int, int,
        )
        assertEquals(Boolean::class.javaPrimitiveType, move.returnType)
        val button = native.getDeclaredMethod(
            "nativeDispatchMouseButton",
            Long::class.javaPrimitiveType, callbacks, int, Boolean::class.javaPrimitiveType, int,
        )
        assertEquals(Boolean::class.javaPrimitiveType, button.returnType)
    }

    @Test
    fun theKotlinWrappersForwardToTheNativeEntryPoints() {
        val native = termlibClass("TerminalNative")
        val int = Int::class.javaPrimitiveType
        val move = native.getDeclaredMethod("dispatchMouseMove", int, int, int)
        assertEquals(Boolean::class.javaPrimitiveType, move.returnType)
        val button = native.getDeclaredMethod(
            "dispatchMouseButton", int, Boolean::class.javaPrimitiveType, int,
        )
        assertEquals(Boolean::class.javaPrimitiveType, button.returnType)
    }

    @Test
    fun theEmulatorInterfaceExposesMouseModeAndDispatch() {
        val emulator = termlibClass("TerminalEmulator")
        assertEquals(
            termlibClass("TerminalMouseMode"),
            emulator.getDeclaredMethod("getMouseMode").returnType,
        )
        assertEquals(
            Boolean::class.javaPrimitiveType,
            emulator.getDeclaredMethod("isAlternateScreen").returnType,
        )
        val int = Int::class.javaPrimitiveType
        val move = emulator.getDeclaredMethod("dispatchMouseMove", int, int, int)
        assertEquals(Boolean::class.javaPrimitiveType, move.returnType)
        val button = emulator.getDeclaredMethod(
            "dispatchMouseButton", int, Boolean::class.javaPrimitiveType, int,
        )
        assertEquals(Boolean::class.javaPrimitiveType, button.returnType)
    }

    @Test
    fun theMouseModeEnumCoversTheLibvtermValues() {
        val mode = termlibClass("TerminalMouseMode")
        listOf("NONE", "CLICK", "DRAG", "MOVE").forEach { mode.getDeclaredField(it) }
    }

    @Test
    fun theEmulatorImplementationTracksTheReportedMode() {
        val impl = termlibClass("TerminalEmulatorImpl")
        val field = impl.getDeclaredField("mouseReportingMode")
        assertEquals(termlibClass("TerminalMouseMode"), field.type)
    }
}
