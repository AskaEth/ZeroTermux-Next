package dev.zerotermux.plugins

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginPageValuesTest {
    private fun text(en: String) = LocalizedText(mapOf("en" to en))

    private val number = PluginNumberField("port", text("Port"), min = 1.0, max = 65535.0, value = 22.0)
    private val page = PluginPage(
        listOf(
            PluginTextField("name", text("Name"), value = "box"),
            number,
            PluginToggle("on", text("On")),
            PluginMultiSelect("tags", text("Tags")),
            PluginSlider("size", text("Size"), min = 0.0, max = 10.0, value = 30.0),
            PluginProgress("busy", text("Busy"), value = 0.5),
            PluginInfo("state", text("State")),
            PluginButtons("go", listOf(PluginButton(text("Go"), action = PluginPageAction.Submit))),
        ),
    )

    @Test
    fun `initial values follow the file and ui load overrides them`() {
        val values = initialPluginPageValues(page, mapOf("name" to "web", "on" to "true", "state" to 3))
        assertEquals("web", values["name"])
        assertEquals("22", values["port"])
        assertEquals(true, values["on"])
        assertEquals(emptyList<String>(), values["tags"])
        assertEquals(10.0, values["size"])
        assertEquals(0.5, values["busy"])
        assertEquals("3", values["state"])
        assertFalse(values.containsKey("go"))
    }

    @Test
    fun `updates keep each component's shape and ignore unusable values`() {
        val start = initialPluginPageValues(page, emptyMap())
        val merged = mergePluginPageValues(
            page, start,
            mapOf("port" to 8080, "on" to "maybe", "tags" to listOf("a", 1, "b"), "busy" to null, "size" to "-4"),
        )
        assertEquals("8080", merged["port"])
        assertEquals(false, merged["on"])
        assertEquals(listOf("a", "b"), merged["tags"])
        assertTrue(merged.containsKey("busy"))
        assertNull(merged["busy"])
        assertEquals(0.0, merged["size"])
    }

    @Test
    fun `submits send inputs only, numbers as numbers`() {
        val values = initialPluginPageValues(page, mapOf("port" to "  "))
        val sent = submittedPluginPageValues(page, values)
        assertEquals(setOf("name", "port", "on", "tags", "size"), sent.keys)
        assertNull(sent["port"])
        assertEquals(2222.0, submittedPluginPageValues(page, values + ("port" to "2222"))["port"])
    }

    @Test
    fun `number problems name the bound that was crossed`() {
        assertNull(pluginNumberProblem(number, ""))
        assertNull(pluginNumberProblem(number, "443"))
        assertEquals(PluginNumberProblem.NotNumber, pluginNumberProblem(number, "4x"))
        assertEquals(PluginNumberProblem.OutOfRange, pluginNumberProblem(number, "0"))
        val floor = PluginNumberField("n", text("N"), min = 2.0)
        assertEquals(PluginNumberProblem.BelowMin, pluginNumberProblem(floor, "1"))
        val ceiling = PluginNumberField("n", text("N"), max = 2.0)
        assertEquals(PluginNumberProblem.AboveMax, pluginNumberProblem(ceiling, "3"))
    }

    @Test
    fun `page rows and options follow the update like a push does`() {
        val items = listOf(PanelItem("a", "A", null), PanelItem("b", "B", "sub", selected = true))
        val options = mapOf(
            "proto" to listOf(PanelOption("https", text("HTTPS"))),
            "level" to listOf(PanelOption("low", text("Low"))),
        )
        // An update naming neither leaves the page as it was.
        val untouched = pluginPageRowsAndOptions(items, options, PluginUiUpdate())
        assertEquals(items, untouched.first)
        assertEquals(options, untouched.second)

        // items replace the rows whole; options replace only the components they name.
        val update = PluginUiUpdate(
            items = listOf(mapOf("id" to "c", "title" to "C", "subtitle" to "new")),
            options = mapOf("proto" to listOf(mapOf("value" to "http", "label" to "HTTP"))),
        )
        val (rows, choiceOptions) = pluginPageRowsAndOptions(items, options, update)
        assertEquals(listOf(PanelItem("c", "C", "new")), rows)
        assertEquals(listOf(PanelOption("http", LocalizedText(mapOf("en" to "HTTP")))), choiceOptions["proto"])
        assertEquals(options["level"], choiceOptions["level"])

        // An empty items array clears the list; malformed option entries are skipped
        // the way unusable rows are, leaving that component's options alone.
        val cleared = pluginPageRowsAndOptions(items, options, PluginUiUpdate(items = emptyList()))
        assertEquals(emptyList<PanelItem>(), cleared.first)
        val malformed = pluginPageRowsAndOptions(
            items, options,
            PluginUiUpdate(options = mapOf("proto" to "not-a-list")),
        )
        assertEquals(options, malformed.second)
    }

    @Test
    fun `action row values carry trailing text or hide the row`() {
        val entry = PluginActionRow(
            "entry", text("Entry"),
            action = PluginPageAction.OpenPage("other"),
            value = text("static"),
        )
        val page = PluginPage(listOf(entry))
        // The file's value is the fallback and stays out of the values map.
        var values = initialPluginPageValues(page, emptyMap())
        assertFalse(values.containsKey("entry"))
        values = mergePluginPageValues(page, values, mapOf("entry" to "14"))
        assertEquals("14", values["entry"])
        values = mergePluginPageValues(page, values, mapOf("entry" to 3))
        assertEquals("3", values["entry"])
        // `false` hides the row; a later string shows it again.
        values = mergePluginPageValues(page, values, mapOf("entry" to false))
        assertEquals(false, values["entry"])
        values = mergePluginPageValues(page, values, mapOf("entry" to "7"))
        assertEquals("7", values["entry"])
        // Shapes that are neither text nor `false` leave the row as it was.
        values = mergePluginPageValues(page, values, mapOf("entry" to true))
        assertEquals("7", values["entry"])
    }

    @Test
    fun `button row values hide and show the row`() {
        val row = PluginButtons("fastest", listOf(PluginButton(text("Fastest"), action = PluginPageAction.Submit)))
        val page = PluginPage(listOf(row))
        var values = initialPluginPageValues(page, emptyMap())
        assertFalse(values.containsKey("fastest"))
        values = mergePluginPageValues(page, values, mapOf("fastest" to false))
        assertEquals(false, values["fastest"])
        values = mergePluginPageValues(page, values, mapOf("fastest" to true))
        assertEquals(true, values["fastest"])
        // Anything but a boolean leaves the row as it was.
        values = mergePluginPageValues(page, values, mapOf("fastest" to "no"))
        assertEquals(true, values["fastest"])
    }

    @Test
    fun `page actions report whether they drill into another page`() {
        assertTrue(PluginPageAction.OpenPage("p").opensPage())
        assertTrue(PluginPageAction.Confirm(text("c"), PluginPageAction.OpenPage("p")).opensPage())
        assertFalse(PluginPageAction.Confirm(text("c"), PluginPageAction.Submit).opensPage())
        assertFalse(PluginPageAction.Submit.opensPage())
        assertFalse(PluginPageAction.Back.opensPage())
    }

    @Test
    fun `page events carry the component, the event kind and the tapped row`() {
        val event = pluginPageEvent("list", mapOf("a" to 1), item = "row-2")
        assertEquals(mapOf("component" to "list", "event" to "submit", "values" to mapOf("a" to 1), "item" to "row-2"), event)
        assertFalse(pluginPageEvent("go", emptyMap()).containsKey("item"))
    }
}
