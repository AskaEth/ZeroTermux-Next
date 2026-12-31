package dev.zerotermux.terminal

import dev.zerotermux.runtime.TermuxProperties
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalSessionShortcutTest {
    private val bindings = TermuxProperties(
        shortcutCreateSession = 't'.code,
        shortcutNextSession = 'n'.code,
        shortcutPreviousSession = 'p'.code,
    )

    @Test
    fun boundPressIsConsumedWithoutRepeatingTheAction() {
        var sessionsCreated = 0
        val switches = mutableListOf<Int>()
        val onNew: () -> Unit = { sessionsCreated++ }
        assertTrue(bindings.handleSessionShortcut('T', true, onNew, switches::add))
        assertTrue(bindings.handleSessionShortcut('t', false, onNew, switches::add))
        assertTrue(bindings.handleSessionShortcut('t', false, onNew, switches::add))
        assertTrue(bindings.handleSessionShortcut('n', true, onNew, switches::add))
        assertTrue(bindings.handleSessionShortcut('p', true, onNew, switches::add))
        assertEquals(1, sessionsCreated)
        assertEquals(listOf(1, -1), switches)
    }

    @Test
    fun unconfiguredAndDisabledShortcutsPassThrough() {
        val unexpected = { error("No session should be created") }
        val unexpectedSwitch = { _: Int -> error("No session should be selected") }
        assertFalse(TermuxProperties().handleSessionShortcut('t', true, unexpected, unexpectedSwitch))
        assertFalse(bindings.handleSessionShortcut('c', true, unexpected, unexpectedSwitch))
        assertFalse(
            bindings.copy(disableHardwareKeyboardShortcuts = true)
                .handleSessionShortcut('t', true, unexpected, unexpectedSwitch),
        )
    }
}
