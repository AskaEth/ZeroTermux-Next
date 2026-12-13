package dev.zerotermux.plugins

import dev.zerotermux.plugins.data.PluginDataFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PanelSchema.components] maps the legacy panel schema onto the page component model so one
 * renderer serves both surfaces; these tests pin the mapping's shape and reserved ids.
 */
class PluginPanelComponentsTest {

    private fun text(value: String) = LocalizedText(mapOf("en" to value))

    private fun formSchema(confirm: LocalizedText? = null) = PanelSchema(
        kind = PanelKind.Form,
        fields = listOf(
            PanelField("host", text("Host"), PanelFieldType.Text, emptyList()),
            PanelField("tls", text("TLS"), PanelFieldType.Toggle, emptyList()),
            PanelField(
                "mode",
                text("Mode"),
                PanelFieldType.Choice,
                listOf(PanelOption("fast", text("Fast")), PanelOption("safe", text("Safe"))),
            ),
        ),
        submitLabel = text("Apply"),
        confirm = confirm,
    )

    @Test
    fun formMapsFieldsThenASubmitRow() {
        val components = formSchema().components()
        assertEquals(4, components.size)

        val host = components[0] as PluginTextField
        assertEquals("host", host.id)
        assertEquals("Host", host.label.texts["en"])
        val tls = components[1] as PluginToggle
        assertEquals("tls", tls.id)
        val mode = components[2] as PluginRadio
        assertEquals("mode", mode.id)
        assertEquals(2, mode.options.size)

        val buttons = components[3] as PluginButtons
        assertEquals("__submit", buttons.id)
        val button = buttons.buttons.single()
        assertEquals("Apply", button.label?.texts?.get("en"))
        assertEquals(PluginPageAction.Submit, button.action)
    }

    @Test
    fun formConfirmWrapsTheSubmit() {
        val components = formSchema(confirm = text("Apply to {title}?")).components()
        val buttons = components.last() as PluginButtons
        val action = buttons.buttons.single().action
        val confirm = action as PluginPageAction.Confirm
        // {title} stays in the text: the interface replaces it with the tapped row's title.
        assertEquals("Apply to {title}?", confirm.text.texts["en"])
        assertEquals(PluginPageAction.Submit, confirm.action)
    }

    @Test
    fun listMapsToOneListComponent() {
        val schema = PanelSchema(
            kind = PanelKind.List,
            fields = emptyList(),
            submitLabel = null,
            confirm = text("Pick {title}?"),
        )
        val components = schema.components()
        assertEquals(1, components.size)
        val list = components.single() as PluginList
        assertEquals("__list", list.id)
        val confirm = list.action as PluginPageAction.Confirm
        assertEquals(PluginPageAction.Submit, confirm.action)

        val plain = PanelSchema(PanelKind.List, emptyList(), null).components().single() as PluginList
        assertEquals(PluginPageAction.Submit, plain.action)
        assertNull(plain.title)
    }

    @Test
    fun panelFieldKeysCannotCollideWithReservedIds() {
        // parsePanelSchema rejects __-prefixed keys, so the mapping's reserved ids are safe.
        val schema = """
            {"kind":"form","fields":[
              {"key":"__submit","label":{"en":"Sneaky"},"type":"text"}
            ]}
        """.trimIndent()
        assertNull(PluginDataFiles.parsePanelSchema(schema))
        // A normal key still parses and maps to a component with that id, ahead of the
        // submit row every form gets.
        val ok = PluginDataFiles.parsePanelSchema(
            """{"kind":"form","fields":[{"key":"host","label":{"en":"Host"}}]}""",
        )
        assertEquals("host", ok?.fields?.single()?.key)
        val components = ok?.components()
        assertEquals(2, components?.size)
        assertTrue(components?.first() is PluginTextField)
        assertTrue(components?.last() is PluginButtons)
    }
}
