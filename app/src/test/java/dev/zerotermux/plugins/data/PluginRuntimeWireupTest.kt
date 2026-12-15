package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.deps.PluginDepNode
import dev.zerotermux.plugins.deps.RuntimeDependencyReason
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginRuntimeWireupTest {

    private fun buildPackage(
        dir: File,
        id: String,
        version: String,
        dependenciesJson: String = "[]",
    ): File {
        val manifest = """
            {
              "schema": 2,
              "id": "$id",
              "version": "$version",
              "minAppVersion": 1,
              "name": {"en": "$id"},
              "summary": {"en": "Summary"},
              "description": {"en": "Description"},
              "developer": "Test",
              "license": "MIT",
              "source": "https://example.com/$id",
              "dependencies": $dependenciesJson,
              "contributes": {
                "terminalActions": [
                  {"id": "act", "title": {"en": "Act"}, "script": "scripts/act.sh"}
                ]
              }
            }
        """.trimIndent()
        val zipFile = File(dir, "$id-$version.ztplugin")
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zos ->
            zos.putNextEntry(ZipEntry("plugin.json"))
            zos.write(manifest.toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("scripts/act.sh"))
            zos.write("#!/bin/sh\necho '{\"ok\":true}'\n".toByteArray())
            zos.closeEntry()
        }
        zipFile.writeBytes(bytes.toByteArray())
        return zipFile
    }

    @Test
    fun `store disables plugins with unmet dependencies and activates them once met`() = runBlocking {
        val temp = Files.createTempDirectory("plugin-deps-store").toFile()
        try {
            val pluginsRoot = File(temp, "plugins")
            val dataRoot = File(temp, "data")
            val pkgs = File(temp, "pkgs").apply { mkdirs() }
            val stateStore = object : PluginStateStore {
                private var states = emptyMap<String, SavedPluginState>()
                private var integrity = emptyMap<String, Map<String, String>>()
                override fun readStates() = PluginStates.Loaded(states)
                override fun writeStates(states: Map<String, SavedPluginState>) { this.states = states }
                override fun readIntegrity() = PluginIntegrityRecords.Loaded(integrity)
                override fun writeIntegrity(integrity: Map<String, Map<String, String>>) { this.integrity = integrity }
                override fun readSelection(key: String): String? = null
                override fun writeSelection(key: String, value: String?) = Unit
                override fun readToggle(key: String): Boolean? = null
                override fun writeToggle(key: String, value: Boolean?) = Unit
            }
            val store = PluginStore(pluginsRoot, dataRoot, stateStore)
            val appPkg = buildPackage(
                pkgs,
                "dev.example.consumer",
                "1.0.0",
                """[{"id": "dev.example.provider", "minVersion": "1.0.0"}]""",
            )
            store.importPackage(
                appPkg,
                catalog = listOf(PluginDepNode("dev.example.provider", "1.0.0")),
            )

            val blocked = store.plugins.value.first { it.id == "dev.example.consumer" }
            assertFalse(blocked.enabled)
            assertTrue(blocked.dependencyBlocked)
            assertEquals(RuntimeDependencyReason.NotInstalled, blocked.dependencyIssues.first().reason)

            val basePkg = buildPackage(pkgs, "dev.example.provider", "1.0.0")
            store.importPackage(basePkg)

            val active = store.plugins.value.first { it.id == "dev.example.consumer" }
            assertTrue(active.enabled)
            assertFalse(active.dependencyBlocked)
            assertTrue(active.dependencyIssues.isEmpty())

            val uninstallImpact = store.affectedByUninstall("dev.example.provider")
            assertEquals(listOf("dev.example.consumer"), uninstallImpact.map { it.pluginId })

            val disableImpact = store.affectedByDisable("dev.example.provider")
            assertEquals(listOf("dev.example.consumer"), disableImpact.map { it.pluginId })
        } finally {
            temp.deleteRecursively()
        }
    }
}
