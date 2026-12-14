package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginActionRow
import dev.zerotermux.plugins.PluginButtons
import dev.zerotermux.plugins.PluginEmpty
import dev.zerotermux.plugins.PluginHeading
import dev.zerotermux.plugins.PluginIcon
import dev.zerotermux.plugins.PluginInfo
import dev.zerotermux.plugins.PluginList
import dev.zerotermux.plugins.PluginMultiSelect
import dev.zerotermux.plugins.PluginNumberField
import dev.zerotermux.plugins.PluginPage
import dev.zerotermux.plugins.PluginPageAction
import dev.zerotermux.plugins.PluginPageProblem
import dev.zerotermux.plugins.PluginProgress
import dev.zerotermux.plugins.PluginRadio
import dev.zerotermux.plugins.PluginSlider
import dev.zerotermux.plugins.PluginTextField
import dev.zerotermux.plugins.PluginToggle
import dev.zerotermux.plugins.PanelOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginPagesTest {

    /** The ids a page's `page` actions may name: the plugin's own pages and panels. */
    private val targets = setOf("main", "other")

    private fun parse(json: String, uiTargets: Set<String> = targets): PluginPages.PageResult =
        PluginPages.parse(json, uiTargets)

    private fun page(json: String): PluginPage {
        val result = parse(json)
        check(result is PluginPages.PageResult.Success) { "expected Success, got $result" }
        return result.page
    }

    private fun problems(json: String): List<PluginPageProblem> {
        val result = parse(json)
        check(result is PluginPages.PageResult.Failure) { "expected Failure, got $result" }
        return result.problems
    }

    private fun assertProblem(json: String, location: String) {
        val found = problems(json)
        assertTrue(
            "expected a problem at $location, got ${found.joinToString { "${it.location}: ${it.message}" }}",
            found.any { it.location == location },
        )
    }

    @Test
    fun parsesEveryComponentType() {
        val result = page(
            """
            {"components":[
              {"type":"heading","id":"h","text":{"en":"Head","zh":"头"}},
              {"type":"info","id":"i","label":{"en":"Label"},"value":{"en":"Value"}},
              {"type":"action","id":"a","title":{"en":"Go"},"icon":"play","action":{"type":"page","page":"other"},"value":{"en":"3"}},
              {"type":"text","id":"t","label":{"en":"Text"},"multiline":true,"placeholder":{"en":"Hint"},"value":"v"},
              {"type":"number","id":"n","label":{"en":"Num"},"min":0,"max":9,"step":0.5,"value":1.5},
              {"type":"toggle","id":"g","label":{"en":"On"},"value":true},
              {"type":"radio","id":"r","label":{"en":"Pick"},"options":[{"value":"a","label":{"en":"A"}}],"value":"a"},
              {"type":"multiselect","id":"m","label":{"en":"Many"},"options":[{"value":"a","label":{"en":"A"}}],"value":["a"]},
              {"type":"slider","id":"s","label":{"en":"Slide"},"min":0,"max":10,"step":1,"value":5},
              {"type":"list","id":"l","title":{"en":"Rows"},"action":{"type":"confirm","text":{"en":"Use {title}?"},"action":{"type":"back"}}},
              {"type":"buttons","id":"b","buttons":[{"label":{"en":"OK"},"icon":"check","action":{"type":"submit"}}]},
              {"type":"progress","id":"p","label":{"en":"Work"},"value":0.5},
              {"type":"empty","id":"e","text":{"en":"Nothing"}}
            ]}
            """.trimIndent(),
        )
        assertEquals(13, result.components.size)
        val heading = result.components[0] as PluginHeading
        assertEquals("h", heading.id)
        assertEquals("头", heading.text.texts["zh"])
        val info = result.components[1] as PluginInfo
        assertEquals("Value", info.value?.texts?.get("en"))
        val action = result.components[2] as PluginActionRow
        assertEquals(PluginIcon.Play, action.icon)
        assertEquals(PluginPageAction.OpenPage("other"), action.action)
        assertEquals("3", action.value?.texts?.get("en"))
        val text = result.components[3] as PluginTextField
        assertTrue(text.multiline)
        assertEquals("v", text.value)
        val number = result.components[4] as PluginNumberField
        assertEquals(0.0, number.min!!, 0.0)
        assertEquals(9.0, number.max!!, 0.0)
        assertEquals(0.5, number.step!!, 0.0)
        assertEquals(1.5, number.value!!, 0.0)
        val toggle = result.components[5] as PluginToggle
        assertTrue(toggle.value)
        val radio = result.components[6] as PluginRadio
        assertEquals(listOf(PanelOption("a", LocalizedText(mapOf("en" to "A")))), radio.options)
        assertEquals("a", radio.value)
        val multi = result.components[7] as PluginMultiSelect
        assertEquals(listOf("a"), multi.value)
        val slider = result.components[8] as PluginSlider
        assertEquals(0.0, slider.min, 0.0)
        assertEquals(10.0, slider.max, 0.0)
        assertEquals(5.0, slider.value!!, 0.0)
        val list = result.components[9] as PluginList
        val confirm = list.action as PluginPageAction.Confirm
        assertEquals("Use {title}?", confirm.text.texts["en"])
        assertEquals(PluginPageAction.Back, confirm.action)
        val buttons = result.components[10] as PluginButtons
        assertEquals(PluginIcon.Check, buttons.buttons[0].icon)
        assertEquals(PluginPageAction.Submit, buttons.buttons[0].action)
        val progress = result.components[11] as PluginProgress
        assertEquals(0.5, progress.value!!, 0.0)
        val empty = result.components[12] as PluginEmpty
        assertEquals("Nothing", empty.text.texts["en"])
    }

    @Test
    fun actionsCoverSubmitBackPageAndNestedConfirm() {
        val result = page(
            """
            {"components":[
              {"type":"action","id":"s","title":{"en":"S"},"action":{"type":"submit"}},
              {"type":"action","id":"b","title":{"en":"B"},"action":{"type":"back"}},
              {"type":"action","id":"p","title":{"en":"P"},"action":{"type":"page","page":"main"}},
              {"type":"action","id":"c","title":{"en":"C"},"action":{"type":"confirm","text":{"en":"Sure?"},"action":{"type":"confirm","text":{"en":"Really?"},"action":{"type":"submit"}}}}
            ]}
            """.trimIndent(),
        )
        assertEquals(PluginPageAction.Submit, (result.components[0] as PluginActionRow).action)
        assertEquals(PluginPageAction.Back, (result.components[1] as PluginActionRow).action)
        assertEquals(PluginPageAction.OpenPage("main"), (result.components[2] as PluginActionRow).action)
        val outer = (result.components[3] as PluginActionRow).action as PluginPageAction.Confirm
        val inner = outer.action as PluginPageAction.Confirm
        assertEquals("Sure?", outer.text.texts["en"])
        assertEquals("Really?", inner.text.texts["en"])
        assertEquals(PluginPageAction.Submit, inner.action)
    }

    @Test
    fun nullOptionalsCountAsAbsent() {
        val result = page(
            """
            {"components":[
              {"type":"info","id":"i","label":{"en":"L"},"value":null},
              {"type":"list","id":"l","title":null,"action":null},
              {"type":"text","id":"t","label":{"en":"T"},"multiline":null,"password":null,"placeholder":null,"value":null},
              {"type":"number","id":"n","label":{"en":"N"},"min":null,"max":null,"step":null,"value":null},
              {"type":"toggle","id":"g","label":{"en":"G"},"value":null},
              {"type":"radio","id":"r","label":{"en":"R"},"options":null,"value":null},
              {"type":"multiselect","id":"m","label":{"en":"M"},"value":null},
              {"type":"progress","id":"p","value":null}
            ]}
            """.trimIndent(),
        )
        assertNull((result.components[0] as PluginInfo).value)
        val list = result.components[1] as PluginList
        assertNull(list.title)
        assertNull(list.action)
        val text = result.components[2] as PluginTextField
        assertEquals(false, text.multiline)
        assertEquals(false, text.password)
        assertNull(text.value)
        val number = result.components[3] as PluginNumberField
        assertNull(number.min)
        assertNull(number.value)
        assertEquals(false, (result.components[4] as PluginToggle).value)
        assertEquals(emptyList<PanelOption>(), (result.components[5] as PluginRadio).options)
        assertEquals(emptyList<String>(), (result.components[6] as PluginMultiSelect).value)
        assertNull((result.components[7] as PluginProgress).value)
    }

    @Test
    fun documentShapeIsChecked() {
        assertProblem("{not json", "")
        assertProblem("[1,2]", "")
        assertProblem("""{"components":null}""", "components")
        assertProblem("""{"components":"x"}""", "components")
        assertProblem("""{"components":[]}""", "components")
        assertProblem("""{"components":[{}]}""", "components[0].type")
        assertProblem("""{"components":[{"type":"widget","id":"x"}]}""", "components[0].type")
        assertProblem("""{"components":[{"type":"heading","id":"x","text":{"en":"T"},"color":"red"}]}""", "components[0].color")
        assertProblem("""{"other":[]}""", "other")
    }

    @Test
    fun componentIdsAreRequiredUniqueAndWellFormed() {
        assertProblem("""{"components":[{"type":"heading","text":{"en":"T"}}]}""", "components[0].id")
        assertProblem("""{"components":[{"type":"heading","id":"","text":{"en":"T"}}]}""", "components[0].id")
        assertProblem("""{"components":[{"type":"heading","id":"has space","text":{"en":"T"}}]}""", "components[0].id")
        assertProblem("""{"components":[{"type":"heading","id":"has.dot","text":{"en":"T"}}]}""", "components[0].id")
        assertProblem(
            """{"components":[
              {"type":"heading","id":"same","text":{"en":"A"}},
              {"type":"empty","id":"same","text":{"en":"B"}}
            ]}""",
            "components[1].id",
        )
        // The reserved-looking id is legal in a page file: only panel field keys are restricted.
        page("""{"components":[{"type":"empty","id":"__x","text":{"en":"T"}}]}""")
    }

    @Test
    fun textObjectsNeedEnglish() {
        assertProblem("""{"components":[{"type":"heading","id":"h","text":{"zh":"标题"}}]}""", "components[0].text.en")
        assertProblem("""{"components":[{"type":"heading","id":"h","text":{"en":"  "}}]}""", "components[0].text.en")
        assertProblem("""{"components":[{"type":"heading","id":"h","text":{"en":"T","zh":5}}]}""", "components[0].text.zh")
        assertProblem("""{"components":[{"type":"heading","id":"h","text":"T"}]}""", "components[0].text")
        assertProblem("""{"components":[{"type":"heading","id":"h"}]}""", "components[0].text")
        // Any letter case of en satisfies the parser.
        page("""{"components":[{"type":"heading","id":"h","text":{"EN":"T"}}]}""")
    }

    @Test
    fun fieldsValidateTheirPayloads() {
        // number field bounds are optional numbers.
        assertProblem(
            """{"components":[{"type":"number","id":"n","label":{"en":"N"},"min":"0"}]}""",
            "components[0].min",
        )
        // toggle value must be a boolean when present.
        assertProblem(
            """{"components":[{"type":"toggle","id":"g","label":{"en":"G"},"value":"yes"}]}""",
            "components[0].value",
        )
        // slider needs min and max, max above min, positive step.
        assertProblem(
            """{"components":[{"type":"slider","id":"s","label":{"en":"S"},"min":0}]}""",
            "components[0].max",
        )
        assertProblem(
            """{"components":[{"type":"slider","id":"s","label":{"en":"S"},"min":5,"max":5}]}""",
            "components[0].max",
        )
        assertProblem(
            """{"components":[{"type":"slider","id":"s","label":{"en":"S"},"min":0,"max":5,"step":0}]}""",
            "components[0].step",
        )
        // password cannot combine with multiline.
        assertProblem(
            """{"components":[{"type":"text","id":"t","label":{"en":"T"},"multiline":true,"password":true}]}""",
            "components[0].password",
        )
        page(
            """{"components":[{"type":"text","id":"t","label":{"en":"T"},"multiline":true,"password":false}]}""",
        )
        // radio and multiselect options need value+label objects.
        assertProblem(
            """{"components":[{"type":"radio","id":"r","label":{"en":"R"},"options":[{"value":"a"}]}]}""",
            "components[0].options[0].label",
        )
        assertProblem(
            """{"components":[{"type":"radio","id":"r","label":{"en":"R"},"options":[{"value":" ","label":{"en":"A"}}]}]}""",
            "components[0].options[0].value",
        )
        assertProblem(
            """{"components":[{"type":"radio","id":"r","label":{"en":"R"},"options":"x"}]}""",
            "components[0].options",
        )
        assertProblem(
            """{"components":[{"type":"multiselect","id":"m","label":{"en":"M"},"value":["a",5]}]}""",
            "components[0].value[1]",
        )
        // icons must name an app icon.
        assertProblem(
            """{"components":[{"type":"action","id":"a","title":{"en":"A"},"icon":"nope","action":{"type":"submit"}}]}""",
            "components[0].icon",
        )
        // buttons need at least one well-formed button.
        assertProblem(
            """{"components":[{"type":"buttons","id":"b","buttons":[]}]}""",
            "components[0].buttons",
        )
        assertProblem(
            """{"components":[{"type":"buttons","id":"b","buttons":[{"label":{"en":"OK"}}]}]}""",
            "components[0].buttons[0].action",
        )
    }

    @Test
    fun pageActionsMustNameADeclaredTarget() {
        assertProblem(
            """{"components":[{"type":"action","id":"a","title":{"en":"A"},"action":{"type":"page","page":"missing"}}]}""",
            "components[0].action.page",
        )
        assertProblem(
            """{"components":[{"type":"action","id":"a","title":{"en":"A"},"action":{"type":"page"}}]}""",
            "components[0].action.page",
        )
        assertProblem(
            """{"components":[{"type":"action","id":"a","title":{"en":"A"},"action":{"type":"page","page":"other","extra":1}}]}""",
            "components[0].action.extra",
        )
        assertProblem(
            """{"components":[{"type":"action","id":"a","title":{"en":"A"},"action":{"type":"teleport"}}]}""",
            "components[0].action.type",
        )
        assertProblem(
            """{"components":[{"type":"action","id":"a","title":{"en":"A"},"action":"submit"}]}""",
            "components[0].action",
        )
        assertProblem(
            """{"components":[{"type":"action","id":"a","title":{"en":"A"}}]}""",
            "components[0].action",
        )
        // list.action is optional but must be an action object when present.
        assertProblem(
            """{"components":[{"type":"list","id":"l","action":{"type":"page","page":"missing"}}]}""",
            "components[0].action.page",
        )
    }

    @Test
    fun parseOrNullMatchesParse() {
        val json = """{"components":[{"type":"empty","id":"e","text":{"en":"T"}}]}"""
        assertEquals(page(json), PluginPages.parseOrNull(json, targets))
        assertNull(PluginPages.parseOrNull("{bad", targets))
        assertNull(PluginPages.parseOrNull("""{"components":[]}""", targets))
    }
}
