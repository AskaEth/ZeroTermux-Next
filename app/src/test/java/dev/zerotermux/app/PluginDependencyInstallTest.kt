package dev.zerotermux.app

import dev.zerotermux.catalog.CatalogOrigin
import dev.zerotermux.catalog.PluginItem
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginDependencyFailure
import dev.zerotermux.plugins.PluginDependencyProgress
import dev.zerotermux.plugins.PluginDownloadFailure
import dev.zerotermux.plugins.PluginImportResult
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRejectReason
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.data.PluginIntegrityRecords
import dev.zerotermux.plugins.data.PluginPackageDownloads
import dev.zerotermux.plugins.data.PluginStateStore
import dev.zerotermux.plugins.data.PluginStates
import dev.zerotermux.plugins.data.PluginStore
import dev.zerotermux.plugins.data.SavedPluginState
import dev.zerotermux.plugins.deps.PluginDependency
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The dependency half of a confirmed `.ztplugin` import: catalog-supplied dependencies
 * download and install in dependency order before the picked package, an
 * already-satisfied dependency is left alone, and any failure stops the pass with the
 * picked package uninstalled while earlier dependencies stay.
 */
class PluginDependencyInstallTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var pluginsRoot: File
    private lateinit var dataRoot: File
    private lateinit var downloadDir: File
    private lateinit var store: PluginStore
    private val catalog = mutableListOf<PluginItem>()
    private val packages = mutableMapOf<String, ByteArray>()
    private val fetchFailures = mutableMapOf<String, DownloadResult>()
    private val fetchOrder = mutableListOf<String>()

    private class MemoryStateStore : PluginStateStore {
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

    private fun manifest(id: String, version: String, deps: List<PluginDependency>) = PluginManifest(
        id = id,
        version = version,
        minAppVersion = 1,
        name = LocalizedText(mapOf("en" to id)),
        summary = LocalizedText(mapOf("en" to "s")),
        description = LocalizedText(mapOf("en" to "d")),
        developer = "test",
        license = "MIT",
        sourceUrl = "https://example.com/$id",
        environments = null,
        capabilities = emptySet(),
        requires = PluginRequires(),
        contributions = PluginContributions(),
        dependencies = deps,
    )

    private fun item(id: String, deps: List<PluginDependency> = emptyList()) = PluginItem(
        id = id,
        origin = CatalogOrigin.Official,
        version = "1.0.0",
        url = "plugins/$id.ztplugin",
        sha256 = "a".repeat(64),
        size = 100,
        chunks = null,
        sharedBy = null,
        publishedAt = null,
        runtimes = null,
        manifest = manifest(id, "1.0.0", deps),
        developerVerified = true,
        installs = 0,
    )

    private fun packageBytes(id: String, depsJson: String = "[]"): ByteArray {
        val manifestJson = """
            {"schema":2,"id":"$id","version":"1.0.0","minAppVersion":1,
             "name":{"en":"$id"},"summary":{"en":"s"},"description":{"en":"d"},
             "developer":"test","license":"MIT","source":"https://example.com/$id",
             "dependencies":$depsJson}
        """.trimIndent()
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("plugin.json"))
            zip.write(manifestJson.toByteArray())
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    private fun newInstaller(): PluginDependencyInstaller {
        pluginsRoot = File(temporaryFolder.root, "plugins")
        dataRoot = File(temporaryFolder.root, "plugin-data")
        downloadDir = File(temporaryFolder.root, "plugin-downloads")
        store = PluginStore(pluginsRoot, dataRoot, MemoryStateStore())
        val downloads = PluginPackageDownloads(
            downloadDir = downloadDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            sites = listOf(DownloadSite("https://a.example")),
            networkState = null,
            fetch = { _, _, target, onProgress ->
                val id = target.name.removeSuffix(".ztplugin")
                fetchOrder += id
                val failure = fetchFailures[id]
                if (failure != null) {
                    failure
                } else {
                    val bytes = packages.getValue(id)
                    target.writeBytes(bytes)
                    onProgress(bytes.size.toLong(), bytes.size.toLong())
                    DownloadResult.Success(target, singleConnectionFallback = false)
                }
            },
        )
        return PluginDependencyInstaller(store, downloads) { catalog }
    }

    /** dev.example.app needs dev.example.dep.b, which needs dev.example.dep.c. */
    private fun chainCatalog() {
        catalog += item("dev.example.dep.b", deps = listOf(PluginDependency("dev.example.dep.c", "1.0.0")))
        catalog += item("dev.example.dep.c")
        packages["dev.example.dep.b"] = packageBytes(
            "dev.example.dep.b",
            """[{"id":"dev.example.dep.c","minVersion":"1.0.0"}]""",
        )
        packages["dev.example.dep.c"] = packageBytes("dev.example.dep.c")
    }

    private fun targetFile(): File = File(temporaryFolder.root, "target.ztplugin").apply {
        writeBytes(packageBytes("dev.example.app", """[{"id":"dev.example.dep.b","minVersion":"1.0.0"}]"""))
    }

    @Test
    fun twoLevelDependenciesInstallInOrder() = runBlocking {
        val installer = newInstaller()
        store.refresh()
        chainCatalog()

        val result = installer.install(targetFile())

        assertTrue(result is PluginImportResult.Installed)
        assertEquals("dev.example.app", (result as PluginImportResult.Installed).pluginId)
        // C is B's dependency, so it downloads first; the picked package itself is
        // the file on disk and never goes through the downloader.
        assertEquals(listOf("dev.example.dep.c", "dev.example.dep.b"), fetchOrder)
        assertEquals(
            setOf("dev.example.app", "dev.example.dep.b", "dev.example.dep.c"),
            store.plugins.value.map { it.id }.toSet(),
        )
        assertNull(installer.progress.value)
    }

    @Test
    fun satisfiedInstalledDependencyIsNotDownloadedAgain() = runBlocking {
        val installer = newInstaller()
        store.refresh()
        chainCatalog()
        // C is already installed and meets B's minimum, so only B downloads.
        val depFile = File(temporaryFolder.root, "dep-c.ztplugin")
        depFile.writeBytes(packages.getValue("dev.example.dep.c"))
        assertTrue(store.importPackage(depFile) is PluginImportResult.Installed)

        val result = installer.install(targetFile())

        assertTrue(result is PluginImportResult.Installed)
        assertEquals(listOf("dev.example.dep.b"), fetchOrder)
        assertEquals(
            setOf("dev.example.app", "dev.example.dep.b", "dev.example.dep.c"),
            store.plugins.value.map { it.id }.toSet(),
        )
    }

    @Test
    fun downloadFailureMidChainStopsBeforeTarget() = runBlocking {
        val installer = newInstaller()
        store.refresh()
        chainCatalog()
        fetchFailures["dev.example.dep.b"] = DownloadResult.ChecksumMismatch("e", "a")

        val result = installer.install(targetFile())

        assertNull(result)
        // C installed before B failed; B and the picked package never landed.
        assertEquals(setOf("dev.example.dep.c"), store.plugins.value.map { it.id }.toSet())
        val progress = installer.progress.value
        assertTrue(progress is PluginDependencyProgress.Failed)
        progress as PluginDependencyProgress.Failed
        assertEquals("dev.example.dep.b", progress.pluginId)
        assertEquals("1.0.0", progress.version)
        assertEquals(
            PluginDependencyFailure.Download(PluginDownloadFailure.Verify),
            progress.failure,
        )
    }

    @Test
    fun installFailureMidChainKeepsEarlierDependencies() = runBlocking {
        val installer = newInstaller()
        store.refresh()
        chainCatalog()
        // B's downloaded bytes are not a package, so its install is rejected.
        packages["dev.example.dep.b"] = "not a zip".toByteArray()

        val result = installer.install(targetFile())

        assertNull(result)
        assertEquals(setOf("dev.example.dep.c"), store.plugins.value.map { it.id }.toSet())
        val progress = installer.progress.value
        assertTrue(progress is PluginDependencyProgress.Failed)
        progress as PluginDependencyProgress.Failed
        assertEquals("dev.example.dep.b", progress.pluginId)
        assertEquals(
            PluginDependencyFailure.Install(
                PluginImportResult.Rejected(PluginRejectReason.NotAZip),
            ),
            progress.failure,
        )
    }
}
