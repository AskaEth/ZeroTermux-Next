package dev.zerotermux.terminal

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollToggleTest {
    @Test
    fun onlyTheStandaloneScrollKeyExposesItsSessionState() {
        val scroll = TermuxExtraKey(listOf("SCROLL"), "⇳")
        assertTrue(scroll.isScrollToggle)
        assertTrue(scroll.copy(display = "Lock", popup = TermuxExtraKey.plain("UP")).isScrollToggle)
        assertFalse(TermuxExtraKey(listOf("UP"), "SCROLL", popup = scroll).isScrollToggle)
        assertFalse(scroll.copy(macro = true).isScrollToggle)
        assertFalse(scroll.copy(keys = listOf("SCROLL", "UP"), macro = true).isScrollToggle)
    }
}
