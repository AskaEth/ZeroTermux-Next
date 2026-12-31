package dev.zerotermux.settings

import dev.zerotermux.settings.data.AppLanguages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The display-language check behind the language-switch cover: only a real language change
 * may show it, everything else would leave the cover up with nothing to fade it out. */
class AppLanguagesTest {

    @Test
    fun `an explicit pick shows its own language`() {
        assertEquals("zh", AppLanguages.displayLanguage(AppLanguage.Chinese, "en-US"))
        assertEquals("fr", AppLanguages.displayLanguage(AppLanguage.French, "zh-CN"))
    }

    @Test
    fun `system follows the device language`() {
        assertEquals("en", AppLanguages.displayLanguage(AppLanguage.System, "en-US"))
        assertEquals("zh", AppLanguages.displayLanguage(AppLanguage.System, "zh-Hant"))
    }

    @Test
    fun `a tag reduces to its language so variants do not force a transition`() {
        assertEquals("zh", AppLanguages.languageOf("zh-CN"))
        assertEquals("zh", AppLanguages.languageOf("zh-Hant"))
        assertEquals("", AppLanguages.languageOf(null))
    }

    @Test
    fun `obsolete language codes fold onto the current ones`() {
        assertEquals("id", AppLanguages.languageOf("in"))
        assertEquals("id", AppLanguages.languageOf("in-ID"))
        assertEquals("he", AppLanguages.languageOf("iw"))
        assertEquals("yi", AppLanguages.languageOf("ji"))
    }

    @Test
    fun `a stored tag selects the entry with the same language`() {
        assertEquals(AppLanguage.English, AppLanguages.pickOf("en"))
        assertEquals(AppLanguage.English, AppLanguages.pickOf("en-US"))
        assertEquals(AppLanguage.Chinese, AppLanguages.pickOf("zh-CN"))
        assertEquals(AppLanguage.Chinese, AppLanguages.pickOf("zh-Hant-TW"))
        assertEquals(AppLanguage.French, AppLanguages.pickOf("fr-CA"))
        assertEquals(AppLanguage.Indonesian, AppLanguages.pickOf("id-ID"))
        assertEquals(AppLanguage.Japanese, AppLanguages.pickOf("ja-JP"))
        assertEquals(AppLanguage.Korean, AppLanguages.pickOf("ko-KR"))
    }

    @Test
    fun `the obsolete in code still selects indonesian`() {
        assertEquals(AppLanguage.Indonesian, AppLanguages.pickOf("in"))
        assertEquals(AppLanguage.Indonesian, AppLanguages.pickOf("in-ID"))
    }

    @Test
    fun `empty and unlisted languages resolve to system`() {
        assertEquals(AppLanguage.System, AppLanguages.pickOf(null))
        assertEquals(AppLanguage.System, AppLanguages.pickOf(""))
        assertEquals(AppLanguage.System, AppLanguages.pickOf("und"))
        assertEquals(AppLanguage.System, AppLanguages.pickOf("tl-PH"))
        assertEquals(AppLanguage.System, AppLanguages.pickOf("he"))
    }

    @Test
    fun `override tag is null when the delivered language already matches`() {
        assertNull(AppLanguages.overrideTag(AppLanguage.English, "en-US", "zh-Hans-CN"))
        assertNull(AppLanguages.overrideTag(AppLanguage.Chinese, "zh-CN", "en-US"))
        // Variants that share a language resolve the same resources, so no override is needed.
        assertNull(AppLanguages.overrideTag(AppLanguage.System, "zh-CN", "zh-Hant-TW"))
        assertNull(AppLanguages.overrideTag(AppLanguage.System, "en-GB", "en-US"))
        assertNull(AppLanguages.overrideTag(AppLanguage.Indonesian, "in-ID", "en-US"))
    }

    @Test
    fun `override tag suggests the pick tag when languages differ`() {
        assertEquals("en", AppLanguages.overrideTag(AppLanguage.English, "zh-CN", "zh-Hans-CN"))
        assertEquals("zh-CN", AppLanguages.overrideTag(AppLanguage.Chinese, "en-US", "en-US"))
        assertEquals("id", AppLanguages.overrideTag(AppLanguage.Indonesian, "en-US", "en-US"))
        assertEquals("ko", AppLanguages.overrideTag(AppLanguage.Korean, "und", "en-US"))
        assertEquals("ja", AppLanguages.overrideTag(AppLanguage.Japanese, null, "en-US"))
    }

    @Test
    fun `system override follows the device tag`() {
        assertEquals("zh-Hans-CN", AppLanguages.overrideTag(AppLanguage.System, "en-US", "zh-Hans-CN"))
        assertEquals("en-US", AppLanguages.overrideTag(AppLanguage.System, "zh-CN", "en-US"))
        assertNull(AppLanguages.overrideTag(AppLanguage.System, "en-US", null))
        assertNull(AppLanguages.overrideTag(AppLanguage.System, "en-US", "und"))
    }
}
