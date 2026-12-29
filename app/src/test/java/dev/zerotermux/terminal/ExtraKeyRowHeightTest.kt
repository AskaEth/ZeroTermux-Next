package dev.zerotermux.terminal

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class ExtraKeyRowHeightTest {
    @Test
    fun defaultScaleGivesTheFortyEightDpTouchTarget() {
        assertEquals(48.dp, extraKeyRowHeightFor(1f))
    }

    @Test
    fun scaleMultipliesTheRowHeight() {
        assertEquals(72.dp, extraKeyRowHeightFor(1.5f))
        assertEquals(96.dp, extraKeyRowHeightFor(2f))
    }

    @Test
    fun smallestAndLargestAllowedScalesStayWithinTheRange() {
        // terminal-toolbar-height accepts 0.4 to 3 (TermuxProperties); both ends must map cleanly.
        assertEquals(19.2f, extraKeyRowHeightFor(0.4f).value, 0.001f)
        assertEquals(144.dp, extraKeyRowHeightFor(3f))
    }
}
