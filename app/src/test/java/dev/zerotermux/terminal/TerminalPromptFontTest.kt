package dev.zerotermux.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Font
import java.awt.font.FontRenderContext
import java.io.File

/** Read the bundled TTF directly so a system fallback can't hide a missing prompt symbol. */
class TerminalPromptFontTest {
    private val font by lazy {
        val path = "src/main/res/font/jetbrains_mono_nerd_font_mono_regular.ttf"
        Font.createFont(Font.TRUETYPE_FONT, listOf(File(path), File("app", path)).first { it.isFile })
            .deriveFont(1000f)
    }
    private val context = FontRenderContext(null, true, true)

    private fun glyph(codePoint: Int): Int {
        val label = "U+%04X".format(codePoint)
        assertTrue(label, font.canDisplay(codePoint))
        val chars = Character.toChars(codePoint)
        val run = font.layoutGlyphVector(context, chars, 0, chars.size, Font.LAYOUT_LEFT_TO_RIGHT)
        assertEquals(label, 1, run.numGlyphs)
        val cell = font.createGlyphVector(context, "M").getGlyphMetrics(0).advanceX
        assertEquals(label, cell, run.getGlyphMetrics(0).advanceX, 0.01f)
        return run.getGlyphCode(0)
    }

    @Test
    fun legacyBatteryStagesUseTheSameSingleCellGlyphsAsNerdFonts3() {
        val stages = mutableSetOf<Int>()
        fun checkPair(legacy: Int, current: Int) {
            val expected = glyph(current)
            assertEquals("U+%04X".format(legacy), expected, glyph(legacy))
            assertTrue("Duplicate battery stage U+%04X".format(current), stages.add(expected))
        }
        checkPair(0xF58D, 0xF008E) // outline
        for (offset in 0..9) {
            checkPair(0xF578 + offset, 0xF0079 + offset) // full, then 10–90%
        }
    }

    @Test
    fun promptSeparatorsAndBranchIconFitOneCell() {
        for (code in 0xE0B4..0xE0B7) glyph(code)
        glyph(0xF126)
    }
}
