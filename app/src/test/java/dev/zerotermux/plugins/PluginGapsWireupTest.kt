package dev.zerotermux.plugins

import dev.zerotermux.plugins.data.ManifestResult
import dev.zerotermux.plugins.data.parsePluginManifest
import dev.zerotermux.plugins.deps.PluginDependency
import dev.zerotermux.plugins.host.HostCapability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginGapsWireupTest {

    private fun baseManifestJson(extraTop: String = "", extraContributes: String = ""): String = """
        {
          "schema": 2,
          "id": "dev.example.wireup",
          "version": "1.0.0",
          "minAppVersion": 1,
          "name": {"en": "Wireup"},
          "summary": {"en": "Summary"},
          "description": {"en": "Description"},
          "developer": "Test",
          "license": "MIT",
          "source": "https://example.com/plugin"
          $extraTop,
          "contributes": {
            "terminalActions": [
              {"id": "run-it", "title": {"en": "Run"}, "script": "scripts/run.sh"}
            ]
            $extraContributes
          }
        }
    """.trimIndent()

    @Test
    fun `parses host capabilities, dependencies, exports and new contributions`() {
        val json = baseManifestJson(
            extraTop = """
                ,
                "capabilities": ["notify", "clipboard", "share", "open", "pick-file", "save-file", "vibrate"],
                "dependencies": [{"id": "dev.example.base", "minVersion": "1.2.0"}],
                "exports": [{"id": "ping", "script": "scripts/ping.sh"}]
            """.trimIndent(),
            extraContributes = """
                ,
                "hooks": {
                  "environment.created": "scripts/h_created.sh",
                  "environment.beforeStart": "scripts/h_bstart.sh",
                  "environment.started": "scripts/h_started.sh",
                  "environment.beforeStop": "scripts/h_bstop.sh",
                  "session.opened": "scripts/h_session.sh"
                },
                "shortcuts": [
                  {"id": "sc1", "title": {"en": "Quick"}, "target": "run-it", "icon": "play"}
                ],
                "onBoot": [
                  {"id": "boot1", "title": {"en": "Warm"}, "script": "scripts/boot.sh"}
                ],
                "secrets": [
                  {"name": "api_token", "description": {"en": "API token"}}
                ],
                "terminalStatus": {
                  "script": "scripts/status.sh"
                }
            """.trimIndent(),
        )
        val res = parsePluginManifest(json, appVersionCode = 10)
        assertTrue("expected Success, got $res", res is ManifestResult.Success)
        val m = (res as ManifestResult.Success).manifest
        assertEquals(HostCapability.entries.toSet(), m.hostCapabilities)
        assertEquals(listOf(PluginDependency("dev.example.base", "1.2.0")), m.dependencies)
        assertEquals(listOf(ExportedOperation("ping", "scripts/ping.sh")), m.exports)
        assertEquals(5, m.contributions.hooks.size)
        assertEquals("scripts/h_session.sh", m.contributions.hooks[PluginHookEvent.SessionOpened])
        assertEquals(1, m.contributions.shortcuts.size)
        assertEquals("run-it", m.contributions.shortcuts[0].target)
        assertEquals(1, m.contributions.onBoot.size)
        assertEquals(1, m.contributions.secrets.size)
        assertEquals("api_token", m.contributions.secrets[0].name)
        assertEquals("scripts/status.sh", m.contributions.terminalStatus?.script)

        val changes = declaredChanges(m)
        assertEquals(HostCapability.entries, changes.hostCapabilities)
        assertTrue(m.hasScriptContributions)
    }

    @Test
    fun `rejects invalid dependency, shortcut target, hook event and secret name`() {
        val json = baseManifestJson(
            extraTop = """
                ,
                "dependencies": [
                  {"id": "dev.example.wireup", "minVersion": "1.0.0"},
                  {"id": "dev.example.other", "minVersion": "bad"}
                ],
                "exports": [
                  {"id": "op", "script": "scripts/a.sh"},
                  {"id": "op", "script": "scripts/b.sh"}
                ]
            """.trimIndent(),
            extraContributes = """
                ,
                "hooks": {"unknown.hook": "scripts/h.sh"},
                "shortcuts": [{"id": "sc", "title": {"en": "Sc"}, "target": "missing"}],
                "secrets": [{"name": "BAD_NAME", "description": {"en": "Desc"}}]
            """.trimIndent(),
        )
        val res = parsePluginManifest(json, appVersionCode = 10)
        assertTrue(res is ManifestResult.Failure)
        val problems = (res as ManifestResult.Failure).problems
        assertTrue(problems.any { it.path == "dependencies[0].id" && it.kind == ManifestProblem.Kind.InvalidId })
        assertTrue(problems.any { it.path == "dependencies[1].minVersion" && it.kind == ManifestProblem.Kind.InvalidVersion })
        assertTrue(problems.any { it.path == "exports[1].id" && it.kind == ManifestProblem.Kind.DuplicateId })
        assertTrue(problems.any { it.path == "contributes.hooks.unknown.hook" && it.kind == ManifestProblem.Kind.UnknownValue })
        assertTrue(problems.any { it.path == "contributes.shortcuts[0].target" && it.kind == ManifestProblem.Kind.UnknownPanel })
        assertTrue(problems.any { it.path == "contributes.secrets[0].name" && it.kind == ManifestProblem.Kind.InvalidId })
    }

    @Test
    fun `capabilityChanges surfaces added host capabilities and dependencies`() {
        val old = (parsePluginManifest(baseManifestJson(), 10) as ManifestResult.Success).manifest
        val new = (parsePluginManifest(
            baseManifestJson(
                extraTop = """
                    ,
                    "capabilities": ["notify", "save-file"],
                    "dependencies": [{"id": "dev.example.base", "minVersion": "1.0.0"}]
                """.trimIndent(),
            ),
            10,
        ) as ManifestResult.Success).manifest
        val diff = capabilityChanges(old, new)
        assertEquals(listOf(HostCapability.Notify, HostCapability.SaveFile), diff.addedHostCapabilities)
        assertEquals(listOf(PluginDependency("dev.example.base", "1.0.0")), diff.addedDependencies)
    }
}
