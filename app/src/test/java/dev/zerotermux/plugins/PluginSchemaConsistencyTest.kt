package dev.zerotermux.plugins

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import com.networknt.schema.ValidationMessage
import dev.zerotermux.plugins.data.ManifestResult
import dev.zerotermux.plugins.data.PluginPages
import dev.zerotermux.plugins.data.parsePluginManifest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Keeps the JSON Schemas under doc/schema honest against the parsers they mirror: the shipped
 * examples must pass both the Kotlin parser and the JSON Schema, documents both reject stay
 * rejected, and the rules JSON Schema cannot express (cross-references, per-page id
 * uniqueness, slider bounds) are pinned as parser-only so a schema edit cannot silently widen
 * them.
 */
class PluginSchemaConsistencyTest {

    private fun repoFile(vararg candidates: String): File =
        candidates.map(::File).firstOrNull { it.exists() }
            ?: throw AssertionError("none of ${candidates.joinToString()} found")

    private fun docFile(path: String): File = repoFile("../doc/$path", "doc/$path")

    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)

    private val manifestSchema: JsonSchema by lazy {
        factory.getSchema(docFile("schema/plugin-manifest.schema.json").inputStream())
    }

    private val pageSchema: JsonSchema by lazy {
        factory.getSchema(docFile("schema/plugin-page.schema.json").inputStream())
    }

    private val mapper = ObjectMapper()

    private fun schemaErrors(schema: JsonSchema, json: String): Set<ValidationMessage> =
        schema.validate(mapper.readTree(json))

    /** The app version the example parses against; its minAppVersion is 2. */
    private val APP_VERSION = 99

    private val pageTargets = setOf("mirrors", "dashboard")

    @Test
    fun manifestExampleParsesAndValidates() {
        val json = docFile("schema/examples/plugin-manifest.example.json").readText()
        val result = parsePluginManifest(json, APP_VERSION)
        assertTrue("parser rejected the example manifest: $result", result is ManifestResult.Success)
        val errors = schemaErrors(manifestSchema, json)
        assertTrue("schema rejected the example manifest: $errors", errors.isEmpty())
    }

    @Test
    fun pageExampleParsesAndValidates() {
        val json = docFile("schema/examples/plugin-page.example.json").readText()
        val result = PluginPages.parse(json, pageTargets)
        assertTrue("parser rejected the example page: $result", result is PluginPages.PageResult.Success)
        val errors = schemaErrors(pageSchema, json)
        assertTrue("schema rejected the example page: $errors", errors.isEmpty())
    }

    private val baseManifestJson = """
        {"schema":2,"id":"dev.example.mirror","version":"1.0.0","minAppVersion":1,
         "name":{"en":"Mirror"},"summary":{"en":"S"},"description":{"en":"D"},
         "developer":"Dev","license":"MIT","source":"https://example.com",
         "contributes":{"pages":[{"id":"main","title":{"en":"Main"},"file":"pages/main.json","script":"scripts/main.sh"}]}}
    """.trimIndent()

    /** A manifest the parser rejects must also fail the schema — the schema never accepts more. */
    private fun assertManifestRejectedByBoth(name: String, mutate: JSONObject.() -> Unit) {
        val document = JSONObject(baseManifestJson)
        document.mutate()
        val json = document.toString()
        assertTrue(
            "$name: the parser accepted it",
            parsePluginManifest(json, APP_VERSION) is ManifestResult.Failure,
        )
        assertTrue(
            "$name: the schema accepted it: ${schemaErrors(manifestSchema, json)}",
            schemaErrors(manifestSchema, json).isNotEmpty(),
        )
    }

    @Test
    fun manifestSchemaRejectsWhatTheParserRejects() {
        assertManifestRejectedByBoth("text without en") {
            getJSONObject("name").remove("en")
        }
        assertManifestRejectedByBoth("bad plugin id") {
            put("id", "Bad Id")
        }
        assertManifestRejectedByBoth("bad version") {
            put("version", "1.2")
        }
        assertManifestRejectedByBoth("http source") {
            put("source", "http://example.com")
        }
        assertManifestRejectedByBoth("unknown capability") {
            put("capabilities", JSONArray().put("root"))
        }
        assertManifestRejectedByBoth("unknown package manager") {
            put(
                "requires",
                JSONObject().put(
                    "commands",
                    JSONArray().put(
                        JSONObject()
                            .put("name", "bash")
                            .put("packages", JSONObject().put("nix", "bash")),
                    ),
                ),
            )
        }
        assertManifestRejectedByBoth("toggle without script") {
            getJSONObject("contributes").put(
                "terminalActions",
                JSONArray().put(
                    JSONObject()
                        .put("id", "t")
                        .put("title", JSONObject().put("en", "T"))
                        .put("kind", "toggle")
                        .put("panel", "main"),
                ),
            )
        }
        assertManifestRejectedByBoth("script and panel together") {
            getJSONObject("contributes").put(
                "terminalActions",
                JSONArray().put(
                    JSONObject()
                        .put("id", "t")
                        .put("title", JSONObject().put("en", "T"))
                        .put("script", "s.sh")
                        .put("panel", "main"),
                ),
            )
        }
        assertManifestRejectedByBoth("data source with both file and script") {
            getJSONObject("contributes").put(
                "colorSchemes",
                JSONArray().put(
                    JSONObject()
                        .put("id", "dark")
                        .put("name", JSONObject().put("en", "Dark"))
                        .put("file", "colors/dark.json")
                        .put("script", "scripts/dark.sh"),
                ),
            )
        }
        assertManifestRejectedByBoth("empty key additions") {
            getJSONObject("contributes").put(
                "extraKeyAdditions",
                JSONArray().put(
                    JSONObject()
                        .put("id", "ops")
                        .put("name", JSONObject().put("en", "Ops"))
                        .put("keys", JSONArray()),
                ),
            )
        }
        assertManifestRejectedByBoth("action key without label or icon") {
            getJSONObject("contributes").put(
                "extraKeyAdditions",
                JSONArray().put(
                    JSONObject()
                        .put("id", "ops")
                        .put("name", JSONObject().put("en", "Ops"))
                        .put(
                            "keys",
                            JSONArray().put(
                                JSONObject().put("type", "script").put("script", "s.sh"),
                            ),
                        ),
                ),
            )
        }
        assertManifestRejectedByBoth("unknown mcp permission") {
            getJSONObject("contributes").put(
                "mcpTools",
                JSONArray().put(
                    JSONObject()
                        .put("id", "check")
                        .put("name", "check_mirror")
                        .put("description", JSONObject().put("en", "D"))
                        .put("inputSchema", JSONObject())
                        .put("script", "s.sh")
                        .put("permission", "admin"),
                ),
            )
        }
        assertManifestRejectedByBoth("bad package path") {
            getJSONObject("contributes").getJSONArray("pages").getJSONObject(0)
                .put("file", "../escape.json")
        }
        assertManifestRejectedByBoth("non-integer interval") {
            getJSONObject("contributes").put(
                "backgroundTasks",
                JSONArray().put(
                    JSONObject()
                        .put("id", "job")
                        .put("title", JSONObject().put("en", "Job"))
                        .put("script", "s.sh")
                        .put("everyMinutes", 10),
                ),
            )
        }
    }

    /** A page file the parser rejects must also fail the schema. */
    private fun assertPageRejectedByBoth(name: String, json: String) {
        assertTrue(
            "$name: the parser accepted it",
            PluginPages.parse(json, pageTargets) is PluginPages.PageResult.Failure,
        )
        assertTrue(
            "$name: the schema accepted it: ${schemaErrors(pageSchema, json)}",
            schemaErrors(pageSchema, json).isNotEmpty(),
        )
    }

    @Test
    fun pageSchemaRejectsWhatTheParserRejects() {
        assertPageRejectedByBoth("empty components", """{"components":[]}""")
        assertPageRejectedByBoth("unknown component type", """{"components":[{"type":"widget","id":"x"}]}""")
        assertPageRejectedByBoth("style field", """{"components":[{"type":"empty","id":"e","text":{"en":"T"},"color":"red"}]}""")
        assertPageRejectedByBoth("missing id", """{"components":[{"type":"empty","text":{"en":"T"}}]}""")
        assertPageRejectedByBoth("text without en", """{"components":[{"type":"empty","id":"e","text":{"zh":"空"}}]}""")
        assertPageRejectedByBoth("unknown icon", """{"components":[{"type":"action","id":"a","title":{"en":"A"},"icon":"nope","action":{"type":"submit"}}]}""")
        assertPageRejectedByBoth("bad option", """{"components":[{"type":"radio","id":"r","label":{"en":"R"},"options":[{"value":" ","label":{"en":"A"}}]}]}""")
        assertPageRejectedByBoth("empty buttons", """{"components":[{"type":"buttons","id":"b","buttons":[]}]}""")
        assertPageRejectedByBoth("slider step zero", """{"components":[{"type":"slider","id":"s","label":{"en":"S"},"min":0,"max":5,"step":0}]}""")
        assertPageRejectedByBoth("password with multiline", """{"components":[{"type":"text","id":"t","label":{"en":"T"},"multiline":true,"password":true}]}""")
        assertPageRejectedByBoth("action to undeclared target with empty id", """{"components":[{"type":"action","id":"a","title":{"en":"A"},"action":{"type":"page","page":""}}]}""")
        assertPageRejectedByBoth("unknown action type", """{"components":[{"type":"action","id":"a","title":{"en":"A"},"action":{"type":"teleport"}}]}""")
        assertPageRejectedByBoth("extra action key", """{"components":[{"type":"action","id":"a","title":{"en":"A"},"action":{"type":"submit","x":1}}]}""")
    }

    /**
     * Rules the schema deliberately leaves to the parser (its description says so): the schema
     * accepts these documents and the parser rejects them. Pinning them keeps a schema edit
     * from silently claiming to enforce what it cannot.
     */
    @Test
    fun parserOnlyRulesStayParserOnly() {
        // A page may not navigate to an undeclared id; the schema cannot see the manifest.
        val undeclared = """{"components":[{"type":"action","id":"a","title":{"en":"A"},"action":{"type":"page","page":"missing"}}]}"""
        assertTrue(PluginPages.parse(undeclared, pageTargets) is PluginPages.PageResult.Failure)
        assertTrue(schemaErrors(pageSchema, undeclared).isEmpty())

        // Component ids must be unique within the page; JSON Schema cannot compare siblings.
        val dup = """{"components":[{"type":"empty","id":"e","text":{"en":"A"}},{"type":"empty","id":"e","text":{"en":"B"}}]}"""
        assertTrue(PluginPages.parse(dup, pageTargets) is PluginPages.PageResult.Failure)
        assertTrue(schemaErrors(pageSchema, dup).isEmpty())

        // A slider's max must exceed its min; again a cross-field rule.
        val slider = """{"components":[{"type":"slider","id":"s","label":{"en":"S"},"min":5,"max":5}]}"""
        assertTrue(PluginPages.parse(slider, pageTargets) is PluginPages.PageResult.Failure)
        assertTrue(schemaErrors(pageSchema, slider).isEmpty())

        // `panel`/`page`/`settings` must name a declared contribution id.
        val dangling = JSONObject(baseManifestJson).apply {
            getJSONObject("contributes").put(
                "terminalActions",
                JSONArray().put(
                    JSONObject()
                        .put("id", "t")
                        .put("title", JSONObject().put("en", "T"))
                        .put("panel", "missing"),
                ),
            )
        }.toString()
        assertTrue(parsePluginManifest(dangling, APP_VERSION) is ManifestResult.Failure)
        assertTrue(schemaErrors(manifestSchema, dangling).isEmpty())

        // A page id may not repeat a panel id.
        val clash = JSONObject(baseManifestJson).apply {
            getJSONObject("contributes").put(
                "panels",
                JSONArray().put(
                    JSONObject()
                        .put("id", "main")
                        .put("title", JSONObject().put("en", "P"))
                        .put("schema", "panels/p.json")
                        .put("script", "scripts/p.sh"),
                ),
            )
        }.toString()
        assertTrue(parsePluginManifest(clash, APP_VERSION) is ManifestResult.Failure)
        assertTrue(schemaErrors(manifestSchema, clash).isEmpty())
    }

    /**
     * The schema is stricter than the parser where it enforces canonical spelling: `en` must be
     * lowercase in text objects. The parser accepts any letter case, so these documents parse
     * but fail the schema — the schema steers authors to the canonical form.
     */
    @Test
    fun schemaEnforcesCanonicalEnglishKey() {
        val upperEn = """{"components":[{"type":"empty","id":"e","text":{"EN":"T"}}]}"""
        assertTrue(PluginPages.parse(upperEn, pageTargets) is PluginPages.PageResult.Success)
        assertTrue(schemaErrors(pageSchema, upperEn).isNotEmpty())

        val manifest = JSONObject(baseManifestJson).apply {
            put("name", JSONObject().put("EN", "Mirror"))
        }.toString()
        assertTrue(parsePluginManifest(manifest, APP_VERSION) is ManifestResult.Success)
        assertTrue(schemaErrors(manifestSchema, manifest).isNotEmpty())
    }

    @Test
    fun schemasAreDraft2020_12() {
        // A regression guard: the files declare the draft the factory was built for.
        assertTrue(
            docFile("schema/plugin-manifest.schema.json").readText().contains("2020-12"),
        )
        assertTrue(
            docFile("schema/plugin-page.schema.json").readText().contains("2020-12"),
        )
    }
}
