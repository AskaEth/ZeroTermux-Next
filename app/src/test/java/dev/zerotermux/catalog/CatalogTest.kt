package dev.zerotermux.catalog

import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import dev.zerotermux.catalog.data.CatalogStore
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires

class CatalogTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val keyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp384r1"))
    }.generateKeyPair()

    private val publicKeyBase64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)

    private fun sign(data: ByteArray): String {
        val signature = Signature.getInstance("SHA384withECDSA")
        signature.initSign(keyPair.private)
        signature.update(data)
        return Base64.getEncoder().encodeToString(signature.sign())
    }

    private fun catalogBytes(vararg items: Any, schema: Any = 1, generatedAt: Any = 1700000000L): ByteArray {
        val itemsArray = JSONArray()
        items.forEach { itemsArray.put(it) }
        return JSONObject()
            .put("schema", schema)
            .put("generatedAt", generatedAt)
            .put("items", itemsArray)
            .toString()
            .toByteArray()
    }

    private fun parse(bytes: ByteArray) = CatalogStore.parse(bytes)

    private fun pluginManifestJson(id: String = "dev.example.plugin", version: String = "1.0.0") = """
        {"schema":2,"id":"$id","version":"$version","minAppVersion":1,
         "name":{"en":"Test plugin","zh":"测试插件"},"summary":{"en":"Summary","zh":"简介"},
         "description":{"en":"Description","zh":"描述"},"developer":"tester","license":"MIT",
         "source":"https://example.com/source"}
    """.trimIndent()

    private fun basePluginItem(): JSONObject = JSONObject()
        .put("kind", "plugin")
        .put("id", "dev.example.plugin")
        .put("origin", "official")
        .put("version", "1.0.0")
        .put("url", "plugins/dev.example.plugin.ztplugin")
        .put("sha256", "A".repeat(64))
        .put("size", 1234)
        .put("manifest", JSONObject(pluginManifestJson()))
        .put("developerVerified", true)
        .put("installs", 42)

    private fun baseRootfsItem(): JSONObject = JSONObject()
        .put("kind", "rootfs")
        .put("id", "debian-trixie-arm64")
        .put("origin", "official")
        .put("version", "2026.12.06")
        .put("url", "rootfs/debian-trixie-arm64.tar.xz")
        .put("sha256", "b".repeat(64))
        .put("size", 20L * 1024 * 1024)
        .put("chunks", JSONObject()
            .put("chunkSize", 4L * 1024 * 1024)
            .put("sha256", JSONArray(List(5) { "c".repeat(64) })))
        .put("name", JSONObject().put("en", "Debian 13").put("zh", "Debian 13"))
        .put("summary", JSONObject().put("en", "Debian rootfs").put("zh", "Debian 根文件系统"))
        .put("distribution", "debian")
        .put("release", "trixie")
        .put("arch", JSONArray(listOf("arm64-v8a")))
        .put("format", "zerotermux-rootfs")
        .put("compression", "xz")
        .put("installedSize", 800_000_000L)

    private fun baseBootstrapItem(): JSONObject = JSONObject()
        .put("kind", "bootstrap")
        .put("id", "termux-bootstrap-aarch64")
        .put("origin", "official")
        .put("version", "bootstrap-2026.12.06-r1")
        .put("url", "bootstrap/bootstrap-aarch64.zip")
        .put("sha256", "d".repeat(64))
        .put("size", 33L * 1024 * 1024)
        .put("chunks", JSONObject()
            .put("chunkSize", 4L * 1024 * 1024)
            .put("sha256", JSONArray(List(9) { "e".repeat(64) })))
        .put("runtimes", JSONArray(listOf("termux")))

    @Test
    fun signatureVerifiesAndRejectsTampering() {
        val catalog = "catalog".toByteArray()
        val signature = sign(catalog)
        assertTrue(CatalogStore.verifySignature(catalog, signature, publicKeyBase64))

        val tampered = catalog.copyOf().also { it[it.lastIndex] = (it[it.lastIndex] + 1).toByte() }
        assertFalse(CatalogStore.verifySignature(tampered, signature, publicKeyBase64))
    }

    @Test
    fun signatureRejectsWrongKeyAndMalformedInput() {
        val catalog = "catalog".toByteArray()
        val signature = sign(catalog)
        val otherKeyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"))
        }.generateKeyPair()
        val otherPublicKey = Base64.getEncoder().encodeToString(otherKeyPair.public.encoded)

        assertFalse(CatalogStore.verifySignature(catalog, signature, otherPublicKey))
        assertFalse(CatalogStore.verifySignature(catalog, "not base64!!!", publicKeyBase64))
        assertFalse(CatalogStore.verifySignature(catalog, "", publicKeyBase64))
        assertFalse(CatalogStore.verifySignature(catalog, signature, "not a key"))
    }

    @Test
    fun signatureRejectsP256KeysAndSha256Signatures() {
        val catalog = "catalog".toByteArray()

        fun signWith(keyPair: java.security.KeyPair, algorithm: String): String =
            Signature.getInstance(algorithm).run {
                initSign(keyPair.private)
                update(catalog)
                Base64.getEncoder().encodeToString(sign())
            }

        // The retired P-256 scheme end to end: its own key and signature verify nowhere.
        val p256 = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val p256Public = Base64.getEncoder().encodeToString(p256.public.encoded)
        val p256Signature = signWith(p256, "SHA256withECDSA")
        assertFalse(CatalogStore.verifySignature(catalog, p256Signature, p256Public))
        assertFalse(CatalogStore.verifySignature(catalog, p256Signature, publicKeyBase64))

        // A P-384 key with the old SHA-256 signature algorithm is refused too.
        val sha256Signature = signWith(keyPair, "SHA256withECDSA")
        assertFalse(CatalogStore.verifySignature(catalog, sha256Signature, publicKeyBase64))
    }

    @Test
    fun parseReadsPluginAndRootfsItems() {
        val communityPlugin = basePluginItem()
            .put("origin", "community")
            .put("sharedBy", "alice")
            .put("publishedAt", 1700000000L)
        val catalog = parse(catalogBytes(communityPlugin, baseRootfsItem().put("recommended", true)))

        assertEquals(1, catalog?.schema)
        assertEquals(1700000000L, catalog?.generatedAt)
        assertEquals(2, catalog?.items?.size)
        assertEquals(0, catalog?.skipped?.size)

        val plugin = catalog?.items?.get(0) as PluginItem
        assertEquals("dev.example.plugin", plugin.id)
        assertEquals(CatalogOrigin.Community, plugin.origin)
        assertEquals("1.0.0", plugin.version)
        assertEquals("plugins/dev.example.plugin.ztplugin", plugin.url)
        assertEquals("a".repeat(64), plugin.sha256)
        assertEquals(1234L, plugin.size)
        assertNull(plugin.chunks)
        assertEquals("alice", plugin.sharedBy)
        assertEquals(1700000000L, plugin.publishedAt)
        assertEquals("dev.example.plugin", plugin.manifest.id)
        assertTrue(plugin.developerVerified)
        assertEquals(42L, plugin.installs)

        val rootfs = catalog?.items?.get(1) as RootfsItem
        assertEquals("debian-trixie-arm64", rootfs.id)
        assertEquals(CatalogOrigin.Official, rootfs.origin)
        assertNull(rootfs.sharedBy)
        assertNull(rootfs.publishedAt)
        assertEquals(LocalizedText(mapOf("en" to "Debian 13", "zh" to "Debian 13")), rootfs.name)
        assertEquals("debian", rootfs.distribution)
        assertEquals("trixie", rootfs.release)
        assertEquals(listOf("arm64-v8a"), rootfs.arch)
        assertEquals(RootfsFormat.ZerotermuxRootfs, rootfs.format)
        assertEquals("xz", rootfs.compression)
        assertEquals(800_000_000L, rootfs.installedSize)
        assertTrue(rootfs.recommended)
        val chunks = rootfs.chunks
        assertEquals(4L * 1024 * 1024, chunks?.chunkSize)
        assertEquals(5, chunks?.sha256?.size)
    }

    @Test
    fun parseReadsBootstrapItem() {
        // The bootstrap entry carries only the download fields; no page lists it, so it
        // has no display text to validate.
        val catalog = parse(catalogBytes(baseBootstrapItem()))

        assertEquals(1, catalog?.items?.size)
        assertEquals(0, catalog?.skipped?.size)
        val item = catalog?.items?.get(0) as BootstrapItem
        assertEquals("termux-bootstrap-aarch64", item.id)
        assertEquals(CatalogOrigin.Official, item.origin)
        assertEquals("bootstrap-2026.12.06-r1", item.version)
        assertEquals("bootstrap/bootstrap-aarch64.zip", item.url)
        assertEquals("d".repeat(64), item.sha256)
        assertEquals(33L * 1024 * 1024, item.size)
        assertEquals(4L * 1024 * 1024, item.chunks?.chunkSize)
        assertEquals(9, item.chunks?.sha256?.size)
        assertEquals(setOf(RuntimeKind.Termux), item.runtimes)
        assertNull(item.sharedBy)
        assertNull(item.publishedAt)
    }

    @Test
    fun parseSkipsBadEntriesWithReasons() {
        val badManifest = JSONObject("""{"schema":2,"id":"dev.example.plugin"}""")
        val mismatchedId = JSONObject(pluginManifestJson(id = "dev.other.plugin"))
        val mismatchedVersion = JSONObject(pluginManifestJson(version = "2.0.0"))

        fun plugin(block: JSONObject.() -> Unit): JSONObject = basePluginItem().apply(block)
        fun rootfs(block: JSONObject.() -> Unit): JSONObject = baseRootfsItem().apply(block)

        val items = listOf<Any>(
            "just a string",
            plugin { put("kind", "tool") },
            plugin { remove("id") },
            plugin { put("origin", "crowd") },
            plugin { remove("version") },
            plugin { put("url", "ftp://example.com/x.ztplugin") },
            plugin { put("sha256", "xyz") },
            plugin { put("size", "big") },
            plugin { put("size", -1) },
            plugin {
                put("size", 200)
                put("chunks", JSONObject().put("chunkSize", 100).put("sha256", JSONArray(listOf("a".repeat(64)))))
            },
            plugin {
                put("size", 200)
                put("chunks", JSONObject().put("chunkSize", 100).put("sha256", JSONArray(listOf("not-hex"))))
            },
            plugin { put("size", 17L * 1024 * 1024) },
            plugin { put("origin", "community") },
            plugin { put("origin", "community").put("sharedBy", "alice") },
            plugin { put("manifest", "not an object") },
            plugin { put("manifest", badManifest) },
            plugin { put("manifest", mismatchedId) },
            plugin { put("manifest", mismatchedVersion) },
            plugin { put("developerVerified", "yes") },
            plugin { put("installs", "many") },
            rootfs {
                put("name", JSONObject().put("en", "Only English"))
            },
            rootfs {
                put("summary", JSONObject().put("zh", "只有中文"))
            },
            rootfs { put("arch", JSONArray(listOf("arm64-v8a", ""))) },
            rootfs { put("format", "iso") },
            rootfs { put("installedSize", "huge") },
            basePluginItem(),
            baseRootfsItem(),
        )

        val catalog = parse(catalogBytes(*items.toTypedArray()))

        assertEquals(
            listOf(
                "not an object",
                "invalid kind",
                "invalid id",
                "invalid origin",
                "invalid version",
                "invalid url",
                "invalid sha256",
                "invalid size",
                "invalid size",
                "chunk count mismatch",
                "invalid chunks",
                "missing chunks",
                "invalid sharedBy",
                "invalid publishedAt",
                "invalid manifest",
                "invalid manifest",
                "manifest id mismatch",
                "manifest version mismatch",
                "invalid developerVerified",
                "invalid installs",
                "invalid name",
                "invalid summary",
                "invalid arch",
                "invalid format",
                "invalid installedSize",
            ),
            catalog?.skipped?.map { it.reason },
        )
        assertEquals((0 until 25).toList(), catalog?.skipped?.map { it.position })
        assertEquals(listOf("dev.example.plugin", "debian-trixie-arm64"), catalog?.items?.map { it.id })
        assertNull(catalog?.skipped?.get(0)?.id)
        assertNull(catalog?.skipped?.get(2)?.id)
        assertEquals("dev.example.plugin", catalog?.skipped?.get(1)?.id)
    }

    @Test
    fun runtimesDefaultToAllAndUnknownBackendsAreIgnored() {
        val declared = baseRootfsItem().put("id", "declared").put("runtimes", JSONArray(listOf("proot", "future-engine")))
        val onlyUnknown = baseRootfsItem().put("id", "unknown").put("runtimes", JSONArray(listOf("future-engine")))
        val empty = baseRootfsItem().put("id", "empty").put("runtimes", JSONArray())
        val catalog = parse(catalogBytes(baseRootfsItem(), declared, onlyUnknown, empty))

        assertNull(catalog?.items?.get(0)?.runtimes)
        assertEquals(setOf(RuntimeKind.PRoot), catalog?.items?.get(1)?.runtimes)
        assertEquals(2, catalog?.items?.size)
        assertEquals(
            listOf("no supported runtime", "invalid runtimes"),
            catalog?.skipped?.map { it.reason },
        )
    }

    @Test
    fun parseFailsOnWrongSchemaOrBrokenJson() {
        fun parse(text: String) = CatalogStore.parse(text.toByteArray())
        assertNull(parse("""{"schema":2,"generatedAt":1,"items":[]}"""))
        assertNull(parse("""{"generatedAt":1,"items":[]}"""))
        assertNull(parse("""{"schema":"1","items":[]}"""))
        assertNull(parse("""{"schema":1.5,"items":[]}"""))
        assertNull(parse("""{"schema":1}"""))
        assertNull(parse("""{"schema":1,"items":{}}"""))
        assertNull(parse("""{"schema":1,"generatedAt":"soon","items":[]}"""))
        assertNull(parse("not json at all"))
        assertNull(parse(""))
    }

    @Test
    fun parseRequiresGeneratedAt() {
        // Rollback protection has no baseline without a timestamp, so a catalog missing
        // generatedAt — or carrying a null, fractional or negative one — is rejected whole.
        assertNull(CatalogStore.parse("""{"schema":1,"items":[]}""".toByteArray()))
        assertNull(CatalogStore.parse("""{"schema":1,"generatedAt":null,"items":[]}""".toByteArray()))
        assertNull(CatalogStore.parse("""{"schema":1,"generatedAt":"soon","items":[]}""".toByteArray()))
        assertNull(CatalogStore.parse("""{"schema":1,"generatedAt":-5,"items":[]}""".toByteArray()))
        assertNull(CatalogStore.parse("""{"schema":1,"generatedAt":1.5,"items":[]}""".toByteArray()))

        val empty = CatalogStore.parse("""{"schema":1,"generatedAt":0,"items":[]}""".toByteArray())
        assertEquals(0L, empty?.generatedAt)
        assertEquals(0, empty?.items?.size)
        assertEquals(0, empty?.skipped?.size)
    }

    @Test
    fun parseRejectsGeneratedAtTooFarInTheFuture() {
        // A maintainer clock error stamping years ahead would pin the rollback baseline
        // past every real catalog; the stamp is capped at a day of clock skew.
        val now = System.currentTimeMillis() / 1000
        assertNull(
            CatalogStore.parse(
                """{"schema":1,"generatedAt":${now + 25L * 60 * 60},"items":[]}""".toByteArray(),
            ),
        )
        val accepted = CatalogStore.parse(
            """{"schema":1,"generatedAt":${now + 60},"items":[]}""".toByteArray(),
        )
        assertEquals(now + 60, accepted?.generatedAt)
    }

    @Test
    fun itemUrlsMustBeFetchableByTheDownloader() {
        // CatalogStore.isCatalogUrl and the installers share parseDownloadUrl, so these
        // cases pin the contract from both ends: an accepted url must resolve at download
        // time, and the shapes the downloader rejects never reach it.
        fun pluginWith(url: String) = parse(catalogBytes(basePluginItem().put("url", url)))

        // Site-relative paths and full https addresses are accepted, case-insensitively.
        for (url in listOf(
            "plugins/dev.example.plugin.ztplugin",
            "plugins/dev.example.plugin.ztplugin?mirror=1",
            "HTTPS://Example.com/x.ztplugin",
            "https://example.com:8443/a/b.ztplugin",
        )) {
            val catalog = pluginWith(url)
            assertEquals(url, catalog?.items?.single()?.url)
            assertEquals(0, catalog?.skipped?.size)
        }

        // Everything the old validator accepted but the downloader could not fetch —
        // and the reverse — is now rejected while parsing.
        for (url in listOf(
            "/plugins/dev.example.plugin.ztplugin",
            "//example.com/x.ztplugin",
            "https://example.com",
            "https://example.com/",
            "http://example.com/x.ztplugin",
            "ftp://example.com/x.ztplugin",
            "not a url",
        )) {
            val catalog = pluginWith(url)
            assertEquals(emptyList<Any>(), catalog?.items)
            assertEquals("invalid url", catalog?.skipped?.single()?.reason)
        }
    }

    @Test
    fun cacheRoundTripsAndRejectsTampering() {
        val dir = temporaryFolder.newFolder("cache")
        assertNull(CatalogStore.readCache(dir, publicKeyBase64))

        val bytes = catalogBytes(basePluginItem())
        assertTrue(CatalogStore.writeCache(dir, bytes, sign(bytes), publicKeyBase64))

        val cached = CatalogStore.readCache(dir, publicKeyBase64)
        assertEquals(1, cached?.catalog?.items?.size)
        assertEquals("dev.example.plugin", cached?.catalog?.items?.first()?.id)
        assertTrue((cached?.writtenAt ?: 0L) > 0L)

        // A leftover temp file from an interrupted write is ignored.
        File(dir, "${CatalogStore.CACHE_FILE}.tmp").writeBytes(ByteArray(64) { 3 })
        assertEquals(1, CatalogStore.readCache(dir, publicKeyBase64)?.catalog?.items?.size)

        // Damage inside the catalog payload: the signature no longer verifies.
        val file = File(dir, CatalogStore.CACHE_FILE)
        val tampered = file.readBytes().also { it[it.lastIndex] = (it[it.lastIndex] + 1).toByte() }
        file.writeBytes(tampered)
        assertNull(CatalogStore.readCache(dir, publicKeyBase64))

        // Damage inside the signature line fails the same way.
        file.writeBytes(catalogRecord(bytes, "AAAA"))
        assertNull(CatalogStore.readCache(dir, publicKeyBase64))
    }

    @Test
    fun readCacheRejectsOlderThanBaselineAndAllowsEqual() {
        val cacheDir = temporaryFolder.newFolder("cache-rollback")
        val baselineDir = temporaryFolder.newFolder("baseline-rollback")
        val oldBytes = catalogBytes(basePluginItem(), generatedAt = 100)
        assertTrue(CatalogStore.writeCache(cacheDir, oldBytes, sign(oldBytes), publicKeyBase64))

        // Higher baseline in baselineDir rejects the older cache.
        assertTrue(CatalogStore.writeBaseline(baselineDir, 200))
        assertNull(CatalogStore.readCache(cacheDir, publicKeyBase64, baselineDir))

        // Equal generatedAt is accepted.
        val equalBytes = catalogBytes(basePluginItem(), generatedAt = 200)
        assertTrue(CatalogStore.writeCache(cacheDir, equalBytes, sign(equalBytes), publicKeyBase64))
        assertEquals(200L, CatalogStore.readCache(cacheDir, publicKeyBase64, baselineDir)?.catalog?.generatedAt)

        // Unmigrated legacy baseline in cacheDir also protects against older caches.
        val legacyCacheDir = temporaryFolder.newFolder("cache-legacy")
        val emptyBaselineDir = temporaryFolder.newFolder("baseline-empty")
        assertTrue(CatalogStore.writeCache(legacyCacheDir, oldBytes, sign(oldBytes), publicKeyBase64))
        assertTrue(CatalogStore.writeBaseline(legacyCacheDir, 200))
        assertNull(CatalogStore.readCache(legacyCacheDir, publicKeyBase64, emptyBaselineDir))
        assertNull(CatalogStore.readCache(legacyCacheDir, publicKeyBase64))
    }

    @Test
    fun writeVerifiedCatalogRejectsOlderAllowsEqualAndRespectsLegacyBaseline() {
        val cacheDir = temporaryFolder.newFolder("commit-cache")
        val baselineDir = temporaryFolder.newFolder("commit-baseline")
        val bytes150 = catalogBytes(basePluginItem(), generatedAt = 150)
        val bytes200 = catalogBytes(basePluginItem(), generatedAt = 200)
        val bytes300 = catalogBytes(basePluginItem(), generatedAt = 300)
        val bytes350 = catalogBytes(basePluginItem(), generatedAt = 350)
        val bytes380 = catalogBytes(basePluginItem(), generatedAt = 380)
        val bytes500 = catalogBytes(basePluginItem(), generatedAt = 500)

        assertTrue(CatalogStore.writeBaseline(baselineDir, 200))
        assertTrue(CatalogStore.writeCache(cacheDir, bytes200, sign(bytes200), publicKeyBase64))

        val rejected = CatalogStore.writeVerifiedCatalog(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            generatedAt = 150,
            catalogBytes = bytes150,
            signatureBase64 = sign(bytes150),
            publicKeyBase64 = publicKeyBase64,
        )
        assertEquals(CatalogStore.CommitResult.Rejected(200L), rejected)
        assertEquals(200L, CatalogStore.readBaseline(baselineDir))
        assertEquals(200L, CatalogStore.readCache(cacheDir, publicKeyBase64, baselineDir)?.catalog?.generatedAt)

        // Missing cache with equal generatedAt restores the cache file.
        assertTrue(File(cacheDir, CatalogStore.CACHE_FILE).delete())
        val equalCommit = CatalogStore.writeVerifiedCatalog(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            generatedAt = 200,
            catalogBytes = bytes200,
            signatureBase64 = sign(bytes200),
            publicKeyBase64 = publicKeyBase64,
        )
        assertEquals(CatalogStore.CommitResult.Accepted(baselineWritten = true, cacheWritten = true), equalCommit)
        assertEquals(200L, CatalogStore.readCache(cacheDir, publicKeyBase64, baselineDir)?.catalog?.generatedAt)

        // Newer catalog advances both baseline and cache.
        val newerCommit = CatalogStore.writeVerifiedCatalog(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            generatedAt = 300,
            catalogBytes = bytes300,
            signatureBase64 = sign(bytes300),
            publicKeyBase64 = publicKeyBase64,
        )
        assertEquals(CatalogStore.CommitResult.Accepted(baselineWritten = true, cacheWritten = true), newerCommit)
        assertEquals(300L, CatalogStore.readBaseline(baselineDir))
        assertEquals(300L, CatalogStore.readCache(cacheDir, publicKeyBase64, baselineDir)?.catalog?.generatedAt)

        // Blocked cache temp file still reports baselineWritten=true, cacheWritten=false.
        val blockingTmp = File(cacheDir, "${CatalogStore.CACHE_FILE}.tmp")
        assertTrue(blockingTmp.mkdirs())
        File(blockingTmp, "blocker").writeText("locked")
        val cacheFail = CatalogStore.writeVerifiedCatalog(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            generatedAt = 350,
            catalogBytes = bytes350,
            signatureBase64 = sign(bytes350),
            publicKeyBase64 = publicKeyBase64,
        )
        assertEquals(CatalogStore.CommitResult.Accepted(baselineWritten = true, cacheWritten = false), cacheFail)
        assertEquals(350L, CatalogStore.readBaseline(baselineDir))

        // Unmigrated legacy baseline in cacheDir also blocks older commits.
        assertTrue(CatalogStore.writeBaseline(cacheDir, 400))
        val legacyRejected = CatalogStore.writeVerifiedCatalog(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            generatedAt = 380,
            catalogBytes = bytes380,
            signatureBase64 = sign(bytes380),
            publicKeyBase64 = publicKeyBase64,
        )
        assertEquals(CatalogStore.CommitResult.Rejected(400L), legacyRejected)

        // Unwritable baselineDir still reports baselineWritten=false, cacheWritten=true.
        val writableCacheDir = temporaryFolder.newFolder("commit-writable-cache")
        val blockedBaselineDir = File(temporaryFolder.root, "commit-blocked-baseline")
        blockedBaselineDir.writeText("not-a-directory")
        val baselineFail = CatalogStore.writeVerifiedCatalog(
            cacheDir = writableCacheDir,
            baselineDir = blockedBaselineDir,
            generatedAt = 500,
            catalogBytes = bytes500,
            signatureBase64 = sign(bytes500),
            publicKeyBase64 = publicKeyBase64,
        )
        assertEquals(CatalogStore.CommitResult.Accepted(baselineWritten = false, cacheWritten = true), baselineFail)
        assertEquals(500L, CatalogStore.readCache(writableCacheDir, publicKeyBase64)?.catalog?.generatedAt)
    }

    @Test
    fun writeBaselineAndWriteVerifiedCatalogDoNotRegressUnderConcurrency() {
        val cacheDir = temporaryFolder.newFolder("concurrent-cache")
        val baselineDir = temporaryFolder.newFolder("concurrent-baseline")
        val versions = (100L..500L step 10L).toList()
        val prepared = versions.map { version ->
            val bytes = catalogBytes(basePluginItem(), generatedAt = version)
            Triple(version, bytes, sign(bytes))
        }
        val threads = 8
        val executor = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failures = CopyOnWriteArrayList<Throwable>()
        try {
            repeat(threads) { worker ->
                executor.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        val order = if (worker % 2 == 0) prepared else prepared.reversed()
                        for ((version, bytes, sig) in order) {
                            if (worker % 3 == 0) {
                                assertTrue(CatalogStore.writeBaseline(baselineDir, version))
                            }
                            CatalogStore.writeVerifiedCatalog(
                                cacheDir = cacheDir,
                                baselineDir = baselineDir,
                                generatedAt = version,
                                catalogBytes = bytes,
                                signatureBase64 = sig,
                                publicKeyBase64 = publicKeyBase64,
                            )
                        }
                    } catch (t: Throwable) {
                        failures += t
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue("concurrent commits timed out", done.await(15, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
        assertTrue("unexpected failures: $failures", failures.isEmpty())
        assertEquals(500L, CatalogStore.readBaseline(baselineDir))
        assertEquals(500L, CatalogStore.readCache(cacheDir, publicKeyBase64, baselineDir)?.catalog?.generatedAt)
    }

    /** A cache record as writeCache lays it out: signature line, then catalog bytes. */
    private fun catalogRecord(catalog: ByteArray, signature: String): ByteArray =
        (signature.toByteArray(Charsets.UTF_8) + byteArrayOf('\n'.code.toByte()) + catalog)

    @Test
    fun cacheIgnoresTheOldTwoFileLayoutAndOversizedRecords() {
        val dir = temporaryFolder.newFolder("cache-old")
        val bytes = catalogBytes(basePluginItem())
        // The previous layout stored catalog.json and catalog.json.sig separately; it is
        // not read anymore — the next refresh simply writes the new record.
        File(dir, CatalogStore.CATALOG_FILE).writeBytes(bytes)
        File(dir, CatalogStore.SIGNATURE_FILE).writeText(sign(bytes))
        assertNull(CatalogStore.readCache(dir, publicKeyBase64))

        val huge = ByteArray(CatalogStore.MAX_CATALOG_BYTES + 1) { 'x'.code.toByte() }
        assertFalse(CatalogStore.writeCache(dir, huge, sign(huge), publicKeyBase64))
        File(dir, CatalogStore.CACHE_FILE).writeBytes(huge)
        assertNull(CatalogStore.readCache(dir, publicKeyBase64))
    }

    @Test
    fun writeCacheRefusesUnverifiedData() {
        val dir = temporaryFolder.newFolder("cache2")
        val bytes = catalogBytes(basePluginItem())
        val otherKeyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"))
        }.generateKeyPair()
        val signature = Signature.getInstance("SHA384withECDSA").run {
            initSign(otherKeyPair.private)
            update(bytes)
            Base64.getEncoder().encodeToString(sign())
        }
        assertFalse(CatalogStore.writeCache(dir, bytes, signature, publicKeyBase64))
        assertFalse(File(dir, CatalogStore.CACHE_FILE).exists())
    }

    private fun manifest(id: String, version: String) = PluginManifest(
        id = id,
        version = version,
        minAppVersion = 1,
        name = LocalizedText(mapOf("en" to "Test")),
        summary = LocalizedText(mapOf("en" to "Test")),
        description = LocalizedText(mapOf("en" to "Test")),
        developer = "tester",
        license = "MIT",
        sourceUrl = "https://example.com/source",
        environments = null,
        capabilities = emptySet(),
        requires = PluginRequires(),
        contributions = PluginContributions(),
    )

    private fun pluginItem(id: String, version: String) = PluginItem(
        id = id,
        origin = CatalogOrigin.Official,
        version = version,
        url = "https://example.com/$id.ztplugin",
        sha256 = "a".repeat(64),
        size = 1,
        chunks = null,
        sharedBy = null,
        publishedAt = null,
        runtimes = null,
        manifest = manifest(id, version),
        developerVerified = false,
        installs = 0,
    )

    @Test
    fun availableUpdatesReportsOnlyNewerVersions() {
        val items = listOf(
            pluginItem("dev.example.a", "1.10.0"),
            pluginItem("dev.example.b", "1.2.0"),
            pluginItem("dev.example.c", "1.2.1-rc.1"),
            pluginItem("dev.example.d", "2.0.0-alpha"),
            pluginItem("dev.example.e", "0.9.0"),
            pluginItem("dev.example.f", "1.2.1-rc.1"),
            baseRootfsItem().let { CatalogStore.parse(catalogBytes(it))!!.items.single() },
        )
        val installed = mapOf(
            "dev.example.a" to "1.9.9",
            "dev.example.b" to "1.2.0",
            "dev.example.c" to "1.2.1",
            "dev.example.e" to "1.0.0",
            "dev.example.f" to "1.2.0",
        )

        val updates = CatalogStore.availableUpdates(items, installed)

        // 1.10.0 is newer than 1.9.9 numerically; 1.2.1-rc.1 is newer than 1.2.0 but older than
        // the installed 1.2.1 release; uninstalled plugins, older versions and rootfs items
        // produce no update.
        assertEquals(listOf("dev.example.a", "dev.example.f"), updates.map { it.id })
    }

    private fun baseAppObject(): JSONObject = JSONObject()
        .put("versionName", "1.1.0")
        .put("versionCode", 10)
        .put("url", "app/zerotermux-1.1.0.apk")
        .put("sizeBytes", 12_345_678L)
        .put("sha256", "F".repeat(64))
        .put("publishedAt", 1700000100L)
        .put("notes", JSONObject().put("zh", "修复若干问题").put("en", "Bug fixes"))

    private fun catalogBytesWithApp(app: Any?): ByteArray = JSONObject()
        .put("schema", 1)
        .put("generatedAt", 1700000000L)
        .put("items", JSONArray())
        .apply { if (app != null) put("app", app) }
        .toString()
        .toByteArray()

    @Test
    fun parsesCompleteAppReleaseAndCachesWithSignature() {
        val bytes = catalogBytesWithApp(baseAppObject())
        val parsed = parse(bytes)!!
        val app = parsed.app!!
        assertEquals("1.1.0", app.versionName)
        assertEquals(10L, app.versionCode)
        assertEquals("app/zerotermux-1.1.0.apk", app.url)
        assertEquals(12_345_678L, app.sizeBytes)
        assertEquals("f".repeat(64), app.sha256)
        assertEquals(1700000100L, app.publishedAt)
        assertEquals(LocalizedText(mapOf("zh" to "修复若干问题", "en" to "Bug fixes")), app.notes)

        val dir = temporaryFolder.newFolder("app-cache")
        val signature = sign(bytes)
        assertTrue(CatalogStore.writeCache(dir, bytes, signature, publicKeyBase64))
        val cached = CatalogStore.readCache(dir, publicKeyBase64)!!
        assertEquals(app, cached.catalog.app)
    }

    @Test
    fun parsesAppReleaseWithoutOptionalNotes() {
        val appJson = baseAppObject().apply { remove("notes") }
        val app = parse(catalogBytesWithApp(appJson))!!.app!!
        assertNull(app.notes)
    }

    @Test
    fun rejectsMalformedOrIncompleteAppReleaseWithoutFailingCatalog() {
        assertNull(parse(catalogBytesWithApp(null))!!.app)
        assertNull(parse(catalogBytesWithApp("not-an-object"))!!.app)

        listOf("versionName", "versionCode", "url", "sizeBytes", "sha256", "publishedAt").forEach { key ->
            val missing = baseAppObject().apply { remove(key) }
            assertNull("missing $key should clear app", parse(catalogBytesWithApp(missing))!!.app)
        }

        val wrongTypes = listOf(
            baseAppObject().put("versionName", 123),
            baseAppObject().put("versionName", "   "),
            baseAppObject().put("versionCode", "10"),
            baseAppObject().put("versionCode", 10.5),
            baseAppObject().put("versionCode", 0),
            baseAppObject().put("sizeBytes", "123"),
            baseAppObject().put("sizeBytes", 0),
            baseAppObject().put("sizeBytes", -1),
            baseAppObject().put("sha256", "abc"),
            baseAppObject().put("sha256", "g".repeat(64)),
            baseAppObject().put("publishedAt", -1),
            baseAppObject().put("publishedAt", "now"),
            baseAppObject().put("notes", "plain text"),
            baseAppObject().put("notes", JSONObject().put("zh", "仅中文")),
            baseAppObject().put("notes", JSONObject().put("en", "only english")),
        )
        wrongTypes.forEach { bad ->
            assertNull(parse(catalogBytesWithApp(bad))!!.app)
        }
    }

    @Test
    fun rejectsDisallowedAppReleaseUrls() {
        val badUrls = listOf(
            "http://example.com/app.apk",
            "/leading/slash.apk",
            "ftp://example.com/app.apk",
            "https://example.com",
            "https://example.com/",
            "//example.com/app.apk",
            "   ",
        )
        badUrls.forEach { badUrl ->
            val obj = baseAppObject().put("url", badUrl)
            assertNull("bad url $badUrl should be rejected", parse(catalogBytesWithApp(obj))!!.app)
        }
        val httpsObj = baseAppObject().put("url", "https://cdn.example.com/releases/app.apk")
        assertEquals(
            "https://cdn.example.com/releases/app.apk",
            parse(catalogBytesWithApp(httpsObj))!!.app?.url,
        )
    }
}
