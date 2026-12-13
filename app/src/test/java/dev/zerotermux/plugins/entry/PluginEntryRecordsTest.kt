package dev.zerotermux.plugins.entry

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginEntryRecordsTest {

    private val pin = PluginEntryPin(
        shortcutId = "plugin-entry-1",
        target = PluginEntryTarget.TerminalAction("a.dev.one", 10L, "refresh"),
        pinnedAt = 1_700_000_000_000L,
    )
    private val bootKey = PluginEntryTarget.Boot("a.dev.one", 10L, "scripts/boot.sh").key
    private val homeKey = PluginEntryTarget.Panel("a.dev.one", 10L, "dash").key

    @Test
    fun `empty records encode and decode`() {
        val records = PluginEntryRecords.EMPTY
        assertEquals(records, PluginEntryRecords.decode(PluginEntryRecords.encode(records)))
        assertEquals(PluginEntryRecords.EMPTY, PluginEntryRecords.decode(null))
        assertEquals(PluginEntryRecords.EMPTY, PluginEntryRecords.decode(""))
        assertEquals(PluginEntryRecords.EMPTY, PluginEntryRecords.decode("not json"))
        assertEquals(PluginEntryRecords.EMPTY, PluginEntryRecords.decode("[1,2]"))
    }

    @Test
    fun `full records round-trip`() {
        val records = PluginEntryRecords.EMPTY
            .withPin(pin)
            .withBoot(bootKey, enabled = true)
            .withHome(listOf(homeKey))
        val decoded = PluginEntryRecords.decode(PluginEntryRecords.encode(records))
        assertEquals(records, decoded)
        assertEquals(pin, decoded.pins["plugin-entry-1"])
    }

    @Test
    fun `pin replaces the same shortcut id and unpins cleanly`() {
        val moved = pin.copy(target = PluginEntryTarget.Panel("a.dev.one", 11L, "dash"))
        val records = PluginEntryRecords.EMPTY.withPin(pin).withPin(moved)
        assertEquals(1, records.pins.size)
        assertEquals(moved, records.pins["plugin-entry-1"])
        assertTrue(PluginEntryRecords.EMPTY.withPin(pin).withoutPin("plugin-entry-1").pins.isEmpty())
    }

    @Test
    fun `boot flag toggles and home dedupes keeping first order`() {
        val records = PluginEntryRecords.EMPTY
            .withBoot(bootKey, true)
            .withBoot(homeKey, true)
            .withBoot(homeKey, false)
            .withHome(listOf(homeKey, bootKey, homeKey))
        assertEquals(setOf(bootKey), records.bootEnabled)
        assertEquals(listOf(homeKey, bootKey), records.home)
    }

    @Test
    fun `decode drops keys that no longer parse`() {
        val validKey = PluginEntryTarget.Panel("a.dev.one", 1L, "x").key
        val raw = JSONObject()
            .put("pins", JSONObject().put("s1", JSONObject().put("t", "garbage").put("at", 1)))
            .put("boot", JSONArray().put("also garbage"))
            .put("home", JSONArray().put(validKey).put("junk"))
            .toString()
        val decoded = PluginEntryRecords.decode(raw)
        assertTrue(decoded.pins.isEmpty())
        assertTrue(decoded.bootEnabled.isEmpty())
        assertEquals(listOf(validKey), decoded.home)
    }
}
