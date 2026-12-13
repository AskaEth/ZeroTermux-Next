package dev.zerotermux.plugins.entry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PluginEntryTargetTest {

    private val targets = listOf(
        PluginEntryTarget.TerminalAction("a.dev.one", 4L, "refresh"),
        PluginEntryTarget.EnvironmentAction("b.dev.two", 9L, "clean"),
        PluginEntryTarget.Panel("c.dev.three", 1L, "dashboard"),
        PluginEntryTarget.Boot("d.dev.four", 7L, "scripts/boot.sh"),
    )

    @Test
    fun `every kind round-trips through its key`() {
        targets.forEach { target ->
            assertEquals(target, PluginEntryTarget.parse(target.key))
        }
    }

    @Test
    fun `key is canonical regardless of construction`() {
        val a = PluginEntryTarget.TerminalAction("a.dev.one", 4L, "refresh")
        val b = PluginEntryTarget.parse(a.key)
        assertEquals(a.key, b?.key)
    }

    @Test
    fun `kinds stay distinct`() {
        val keys = targets.map { it.key }.toSet()
        assertEquals(targets.size, keys.size)
    }

    @Test
    fun `refs needing escapes survive the codec`() {
        val target = PluginEntryTarget.Boot("a.dev.one", 4L, "scripts/boot \"final\".sh")
        assertEquals(target, PluginEntryTarget.parse(target.key))
    }

    @Test
    fun `malformed and incomplete keys parse to null`() {
        listOf(
            null,
            "",
            "   ",
            "not json",
            "{}",
            """{"k":"ta","p":"a.dev","e":4}""",          // missing ref
            """{"k":"ta","p":"","e":4,"r":"x"}""",      // empty plugin id
            """{"k":"ta","p":"a.dev","e":-1,"r":"x"}""", // negative environment
            """{"k":"zz","p":"a.dev","e":4,"r":"x"}""",  // unknown kind
            """{"k":"ta","p":"a.dev","e":"four","r":"x"}""", // non-numeric env
            "[1,2,3]",
        ).forEach { assertNull("expected null for <$it>", PluginEntryTarget.parse(it)) }
    }

    @Test
    fun `handoff issues and consumes each target once`() {
        val target = targets.first()
        val token = PluginEntryHandoff.issue(target)
        assertEquals(target, PluginEntryHandoff.consume(token))
        assertNull(PluginEntryHandoff.consume(token))
        assertNull(PluginEntryHandoff.consume("never-issued"))
        assertNull(PluginEntryHandoff.consume(null))
    }
}
