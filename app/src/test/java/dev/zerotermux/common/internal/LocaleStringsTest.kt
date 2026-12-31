package dev.zerotermux.common.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class LocaleStringsTest {

    private val names = mapOf(
        1 to "greeting",
        2 to "sessions",
        3 to "percent",
        4 to "not_in_table",
    )

    private fun table(
        strings: Map<String, String> = emptyMap(),
        plurals: Map<String, Map<String, String>> = emptyMap(),
        selectQuantity: (Int) -> String = { count -> if (count == 1) "one" else "other" },
    ) = LocaleStrings(
        resolveName = { id -> names[id] },
        strings = strings,
        plurals = plurals,
        locale = Locale.ENGLISH,
        selectQuantity = selectQuantity,
    )

    @Test
    fun `text formats arguments like String format`() {
        val strings = LocaleStrings(
            resolveName = { id -> names[id] },
            strings = mapOf("greeting" to "Hello %1\$s, you have %2\$d messages"),
            plurals = emptyMap(),
            locale = Locale.ENGLISH,
            selectQuantity = { "other" },
        )
        assertEquals("Hello Ada, you have 3 messages", strings.text(1, "Ada", 3))
    }

    @Test
    fun `text without arguments returns the template untouched`() {
        val strings = table(mapOf("percent" to "Progress %1\$d%%"))
        // Resources.getString(id) does not format: %% and the specifier stay as written.
        assertEquals("Progress %1\$d%%", strings.text(3))
        assertEquals("Progress 42%", strings.text(3, 42))
    }

    @Test
    fun `text returns null for unknown ids entries and bad formats`() {
        val strings = table(mapOf("greeting" to "Value %1\$d"))
        assertNull(strings.text(99))
        assertNull(strings.text(4))
        assertNull(strings.text(1, "not a number"))
    }

    @Test
    fun `plural picks the category for the count`() {
        val strings = table(
            plurals = mapOf(
                "sessions" to mapOf(
                    "one" to "%1\$d session",
                    "other" to "%1\$d sessions",
                ),
            ),
        )
        assertEquals("1 session", strings.plural(2, 1, 1))
        assertEquals("5 sessions", strings.plural(2, 5, 5))
    }

    @Test
    fun `plural falls back to other when the category is missing`() {
        val strings = table(
            plurals = mapOf("sessions" to mapOf("other" to "%1\$d sessions")),
            selectQuantity = { "few" },
        )
        assertEquals("3 sessions", strings.plural(2, 3, 3))
    }

    @Test
    fun `plural returns null when neither the category nor other exists`() {
        val strings = table(
            plurals = mapOf("sessions" to mapOf("one" to "%1\$d session")),
            selectQuantity = { "many" },
        )
        assertNull(strings.plural(2, 3, 3))
        assertNull(strings.plural(99, 3, 3))
    }

    @Test
    fun `languageOf maps tags to the shipped tables`() {
        assertEquals("fr", LocaleStrings.languageOf("fr"))
        assertEquals("fr", LocaleStrings.languageOf("fr-FR"))
        assertEquals("fr", LocaleStrings.languageOf("fr_CA"))
        assertEquals("zh", LocaleStrings.languageOf("zh-CN"))
        assertEquals("zh", LocaleStrings.languageOf("zh-Hans-CN"))
        assertEquals("en", LocaleStrings.languageOf("en-US"))
        assertEquals("id", LocaleStrings.languageOf("id"))
        assertEquals("id", LocaleStrings.languageOf("id-ID"))
        assertEquals("id", LocaleStrings.languageOf("in"))
        assertEquals("ja", LocaleStrings.languageOf("ja-JP"))
        assertEquals("ko", LocaleStrings.languageOf("ko-KR"))
        assertNull(LocaleStrings.languageOf("de-DE"))
        assertNull(LocaleStrings.languageOf(""))
        assertNull(LocaleStrings.languageOf("und"))
    }

    @Test
    fun `parseTable reads strings and plurals`() {
        val json = """{"strings":{"a":"x %1${'$'}d%%","b":"line\nnext"},"plurals":{"p":{"one":"one %1${'$'}d","other":"other %1${'$'}d"}}}"""
        val (strings, plurals) = LocaleStrings.parseTable(json)
        assertEquals("x %1\$d%%", strings["a"])
        assertEquals("line\nnext", strings["b"])
        assertEquals(
            mapOf("one" to "one %1\$d", "other" to "other %1\$d"),
            plurals["p"],
        )
    }

    @Test
    fun `entry names are resolved once per id`() {
        var lookups = 0
        val strings = LocaleStrings(
            resolveName = { id -> lookups++; names[id] },
            strings = mapOf("greeting" to "Hi"),
            plurals = emptyMap(),
            locale = Locale.ENGLISH,
            selectQuantity = { "other" },
        )
        strings.text(1)
        strings.text(1)
        assertEquals(1, lookups)
    }
}
