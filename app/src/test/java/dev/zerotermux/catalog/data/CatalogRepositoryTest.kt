package dev.zerotermux.catalog.data

import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.RootfsItem
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.data.SiteSelector
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The repository's contract: every configured site is raced, the first verified pair wins, a
 * broken signature or JSON never becomes the shown catalog, and the last verified copy is what
 * an offline launch falls back to.
 */
class CatalogRepositoryTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var baselineDir: File
    private lateinit var keyPair: java.security.KeyPair
    private lateinit var publicKey: String

    private val siteA = DownloadSite("https://a.example")
    private val siteB = DownloadSite("https://b.example")

    @Before
    fun setUp() {
        cacheDir = temporaryFolder.newFolder("catalog-cache")
        baselineDir = temporaryFolder.newFolder("catalog-files")
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp384r1"))
        keyPair = generator.generateKeyPair()
        publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded)
    }

    private fun sign(bytes: ByteArray): String {
        val signature = Signature.getInstance("SHA384withECDSA")
        signature.initSign(keyPair.private)
        signature.update(bytes)
        return Base64.getEncoder().encodeToString(signature.sign())
    }

    /** A catalog with one rootfs item whose id marks which site produced it. */
    private fun catalogBytes(itemId: String, generatedAt: Long = 1_700_000_000): ByteArray {
        val catalog = JSONObject()
            .put("schema", 1)
            .put("generatedAt", generatedAt)
            .put(
                "items",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("kind", "rootfs")
                        .put("id", itemId)
                        .put("origin", "official")
                        .put("version", "1.0")
                        .put("url", "rootfs/$itemId.tar.xz")
                        .put("sha256", "a".repeat(64))
                        .put("size", 1024)
                        .put("name", JSONObject().put("en", "Test $itemId").put("zh", "测试$itemId"))
                        .put("summary", JSONObject().put("en", "summary").put("zh", "简介"))
                        .put("distribution", "debian")
                        .put("release", "trixie")
                        .put("arch", org.json.JSONArray().put("arm64"))
                        .put("format", "rootfs-tar")
                        .put("compression", "xz")
                        .put("installedSize", 2048),
                ),
            )
        return catalog.toString().toByteArray(Charsets.UTF_8)
    }

    private fun repository(
        sites: List<DownloadSite>,
        fetch: suspend (DownloadSite) -> Pair<ByteArray, String>?,
    ) = CatalogRepository(
        cacheDir = cacheDir,
        baselineDir = baselineDir,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        sites = sites,
        publicKey = publicKey,
        fetchSite = fetch,
        dispatcher = Dispatchers.Default,
    )

    private fun awaitState(
        repository: CatalogRepository,
        timeoutMs: Long = 10_000,
        until: (CatalogState) -> Boolean = { it !is CatalogState.Loading },
    ): CatalogState {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val state = repository.state.value
            if (until(state)) return state
            Thread.sleep(10)
        }
        return repository.state.value
    }

    private fun rootfsIds(state: CatalogState): List<String> =
        (state as? CatalogState.Ready)?.catalog?.items
            ?.filterIsInstance<RootfsItem>()
            ?.map { it.id }
            .orEmpty()

    @Test
    fun failingSiteDoesNotHideTheWorkingOne() = runBlocking {
        val bytesB = catalogBytes("from-b")
        val repository = repository(listOf(siteA, siteB)) { site ->
            when (site) {
                siteA -> {
                    delay(150) // still in flight while B answers
                    null
                }
                else -> bytesB to sign(bytesB)
            }
        }
        val state = awaitState(repository)
        assertEquals(listOf("from-b"), rootfsIds(state))
        assertTrue(File(cacheDir, CatalogStore.CACHE_FILE).isFile)
    }

    @Test
    fun fasterValidSiteWinsTheRace() = runBlocking {
        val bytesA = catalogBytes("slow-a")
        val bytesB = catalogBytes("fast-b")
        val repository = repository(listOf(siteA, siteB)) { site ->
            when (site) {
                siteA -> {
                    delay(200)
                    bytesA to sign(bytesA)
                }
                else -> bytesB to sign(bytesB)
            }
        }
        val state = awaitState(repository)
        assertEquals(listOf("fast-b"), rootfsIds(state))
    }

    @Test
    fun badSignatureIsUnreachableAndNeverCached() = runBlocking {
        val bytes = catalogBytes("item")
        val repository = repository(listOf(siteA)) { bytes to "AAAA" }
        val state = awaitState(repository)
        assertEquals(CatalogState.Unreachable, state)
        assertTrue(!File(cacheDir, CatalogStore.CACHE_FILE).exists())
    }

    @Test
    fun tamperedCatalogJsonIsUnreachable() = runBlocking {
        val bytes = catalogBytes("item")
        val other = catalogBytes("other")
        // Signature is valid for `bytes`, but the pair fetch hands back `other` — impossible
        // over HTTP, possible through the injected hook; verification must still reject it.
        val repository = repository(listOf(siteA)) { other to sign(bytes) }
        assertEquals(CatalogState.Unreachable, awaitState(repository))
    }

    @Test
    fun verifiedCacheIsShownWhenEverySiteFails() = runBlocking {
        val bytes = catalogBytes("cached")
        assertTrue(CatalogStore.writeCache(cacheDir, bytes, sign(bytes), publicKey))
        val repository = repository(listOf(siteA)) { null }
        val state = awaitState(repository)
        assertEquals(listOf("cached"), rootfsIds(state))
        assertTrue((state as CatalogState.Ready).cachedAt != null)
    }

    @Test
    fun unreachableWithoutCache() = runBlocking {
        val repository = repository(listOf(siteA, siteB)) { null }
        assertEquals(CatalogState.Unreachable, awaitState(repository))
    }

    @Test
    fun aSiteThrowingUnexpectedlyDoesNotAbortTheRace() = runBlocking {
        // A platform-level exception inside one site's fetch must read as "this site
        // failed": before the guard it escaped fetchVerified, surfaced through the
        // race's onAwait and killed load(), leaving the state Loading forever.
        val bytesB = catalogBytes("from-b")
        val repository = repository(listOf(siteA, siteB)) { site ->
            when (site) {
                siteA -> throw RuntimeException("platform blew up")
                else -> {
                    delay(50)
                    bytesB to sign(bytesB)
                }
            }
        }
        val state = awaitState(repository)
        assertEquals(listOf("from-b"), rootfsIds(state))
    }

    @Test
    fun aSiteThrowingUnexpectedlyLeavesUnreachableNotACrash() = runBlocking {
        val repository = repository(listOf(siteA)) { throw RuntimeException("boom") }
        assertEquals(CatalogState.Unreachable, awaitState(repository))
    }

    @Test
    fun noSitesMeansUnconfigured() = runBlocking {
        val repository = repository(emptyList()) { null }
        assertEquals(CatalogState.Unconfigured, awaitState(repository))
        assertTrue(!repository.configured)
    }

    @Test
    fun corruptCacheIsIgnored() = runBlocking {
        val bytes = catalogBytes("cached")
        assertTrue(CatalogStore.writeCache(cacheDir, bytes, sign(bytes), publicKey))
        // Damage the stored record; the signature no longer verifies so the cache is dead.
        File(cacheDir, CatalogStore.CACHE_FILE).writeBytes(ByteArray(64) { 7 })
        val repository = repository(listOf(siteA)) { null }
        assertEquals(CatalogState.Unreachable, awaitState(repository))
    }

    @Test
    fun skippedEntriesDoNotFailTheCatalog() = runBlocking {
        // A catalog whose only item is invalid parses to an empty item list plus a skipped entry.
        val broken = """{"schema":1,"generatedAt":0,"items":[{"kind":"rootfs","id":"x"}]}"""
            .toByteArray(Charsets.UTF_8)
        val repository = repository(listOf(siteA)) { broken to sign(broken) }
        val state = awaitState(repository)
        assertTrue(rootfsIds(state).isEmpty())
        assertEquals(1, (state as CatalogState.Ready).catalog.skipped.size)
        assertNull(state.catalog.items.firstOrNull() as? RootfsItem)
    }

    @Test
    fun catalogWithoutGeneratedAtIsUnreachable() = runBlocking {
        // generatedAt is required: without it there is no rollback baseline to trust,
        // so even a validly signed catalog is refused.
        val broken = """{"schema":1,"items":[]}""".toByteArray(Charsets.UTF_8)
        val repository = repository(listOf(siteA)) { broken to sign(broken) }
        assertEquals(CatalogState.Unreachable, awaitState(repository))
        assertTrue(!File(cacheDir, CatalogStore.CACHE_FILE).exists())
    }

    @Test
    fun olderSignedCatalogDoesNotReplaceTheCache() = runBlocking {
        // A still-valid signature on an older catalog is a replayed rollback: it must not
        // be adopted even though it verifies.
        val rollback = catalogBytes("rollback", generatedAt = 1_000)
        val current = catalogBytes("current", generatedAt = 2_000)
        assertTrue(CatalogStore.writeCache(cacheDir, current, sign(current), publicKey))
        val repository = repository(listOf(siteA)) { rollback to sign(rollback) }
        val state = awaitState(repository)
        assertEquals(listOf("current"), rootfsIds(state))
        assertTrue((state as CatalogState.Ready).cachedAt != null)
        // The rejected fetch finishes shortly after the state settles; the cache on disk
        // must still hold the newer catalog.
        delay(300)
        assertEquals(2_000L, CatalogStore.readCache(cacheDir, publicKey)?.catalog?.generatedAt)
    }

    @Test
    fun rollbackBaselineSurvivesCacheLoss() = runBlocking {
        val fresh = catalogBytes("fresh", generatedAt = 2_000)
        val first = repository(listOf(siteA)) { fresh to sign(fresh) }
        awaitState(first) { it is CatalogState.Ready && it.cachedAt == null }
        assertEquals(2_000L, CatalogStore.readBaseline(baselineDir))
        assertTrue(!File(cacheDir, CatalogStore.BASELINE_FILE).exists())

        // Clearing the entire cache directory must leave the baseline intact; an older replay
        // must not come back even though there is no cached catalog left to compare against.
        assertTrue(cacheDir.deleteRecursively())
        assertTrue(cacheDir.mkdirs())
        val replay = catalogBytes("replay", generatedAt = 1_000)
        val second = repository(listOf(siteA)) { replay to sign(replay) }
        assertEquals(CatalogState.Unreachable, awaitState(second))
        assertTrue(!File(cacheDir, CatalogStore.CACHE_FILE).exists())
    }

    @Test
    fun migratesLegacyBaselineFromCacheDirOnce() = runBlocking {
        assertTrue(CatalogStore.writeBaseline(cacheDir, 3_000L))
        val replay = catalogBytes("replay", generatedAt = 1_000)
        val repository = repository(listOf(siteA)) { replay to sign(replay) }
        assertEquals(CatalogState.Unreachable, awaitState(repository))
        assertEquals(3_000L, CatalogStore.readBaseline(baselineDir))
        assertTrue(!File(cacheDir, CatalogStore.BASELINE_FILE).exists())
    }

    @Test
    fun legacyBaselineMigrationDoesNotDowngradeNewerBaseline() = runBlocking {
        assertTrue(CatalogStore.writeBaseline(baselineDir, 4_000L))
        assertTrue(CatalogStore.writeBaseline(cacheDir, 2_000L))
        val replay = catalogBytes("replay", generatedAt = 3_000)
        val repository = repository(listOf(siteA)) { replay to sign(replay) }
        assertEquals(CatalogState.Unreachable, awaitState(repository))
        assertEquals(4_000L, CatalogStore.readBaseline(baselineDir))
        assertTrue(!File(cacheDir, CatalogStore.BASELINE_FILE).exists())
    }

    @Test
    fun refreshReplacesStaleCache() = runBlocking {
        val oldBytes = catalogBytes("old")
        assertTrue(CatalogStore.writeCache(cacheDir, oldBytes, sign(oldBytes), publicKey))
        val newBytes = catalogBytes("new")
        val repository = repository(listOf(siteA)) { newBytes to sign(newBytes) }
        // The verified cache shows first; wait for the network answer that replaces it.
        val state = awaitState(repository) { it is CatalogState.Ready && it.cachedAt == null }
        assertEquals(listOf("new"), rootfsIds(state))
        assertNull((state as CatalogState.Ready).cachedAt)
        // The cache on disk now holds the fresh catalog too.
        val cached = CatalogStore.readCache(cacheDir, publicKey)
        assertEquals(listOf("new"), cached?.catalog?.items?.filterIsInstance<RootfsItem>()?.map { it.id })
    }

    @Test
    fun randomGarbageSignatureFails() {
        val bytes = catalogBytes("x")
        val random = Random(7)
        val garbage = ByteArray(64) { random.nextInt(256).toByte() }
        assertTrue(!CatalogStore.verifySignature(bytes, Base64.getEncoder().encodeToString(garbage), publicKey))
    }

    @Test
    fun refreshAwaitReturnsNullWhenFetchFailsEvenWithCache() = runBlocking {
        val cachedBytes = catalogBytes("cached", generatedAt = 1_700_000_000)
        assertTrue(CatalogStore.writeCache(cacheDir, cachedBytes, sign(cachedBytes), publicKey))

        var failFetch = true
        val freshBytes = catalogBytes("fresh", generatedAt = 1_700_000_100)
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val repository = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = {
                if (failFetch) null else freshBytes to sign(freshBytes)
            },
            dispatcher = Dispatchers.Unconfined,
        )

        // Initial silent fetch failed, so cache stays Ready.
        assertTrue(repository.state.value is CatalogState.Ready)
        assertNull(repository.refreshAwait())
        assertTrue(repository.state.value is CatalogState.Ready)

        failFetch = false
        val fresh = repository.refreshAwait()
        assertEquals(listOf("fresh"), fresh?.items?.filterIsInstance<RootfsItem>()?.map { it.id })
    }

    private class QueueDispatcher : CoroutineDispatcher() {
        val jobs = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            jobs.addLast(block)
        }
        fun drain() {
            while (jobs.isNotEmpty()) jobs.removeFirst().run()
        }
    }

    @Test
    fun refreshAwaitCompletesNullWhenPreemptedBeforeFirstDispatch() = runBlocking {
        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val freshBytes = catalogBytes("fresh", generatedAt = 200)
        var returnFresh = false
        val repository = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = { if (returnFresh) freshBytes to sign(freshBytes) else null },
            dispatcher = queue,
        )
        queue.drain()

        // Queue a refreshAwait, then immediately preempt it before its coroutine body runs.
        val caller = async(start = CoroutineStart.UNDISPATCHED) { repository.refreshAwait() }
        assertTrue(queue.jobs.isNotEmpty())
        repository.refresh()
        queue.drain()
        yield()

        assertTrue(caller.isCompleted)
        assertNull(caller.await())
        assertTrue(queue.jobs.isEmpty())

        // Subsequent checks continue to work normally.
        returnFresh = true
        val next = async(start = CoroutineStart.UNDISPATCHED) { repository.refreshAwait() }
        queue.drain()
        yield()
        assertTrue(next.isCompleted)
        assertEquals(listOf("fresh"), next.await()?.items?.filterIsInstance<RootfsItem>()?.map { it.id })
        repoScope.cancel()
    }

    @Test
    fun refreshAwaitCompletesNullWhenRepositoryScopeIsCancelled() = runBlocking {
        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val repository = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = { null },
            dispatcher = queue,
        )
        queue.drain()
        repoScope.cancel()

        val caller = async(start = CoroutineStart.UNDISPATCHED) { repository.refreshAwait() }
        assertTrue(caller.isCompleted)
        assertNull(caller.await())
        assertTrue(queue.jobs.isEmpty())
    }

    @Test
    fun refreshAwaitPropagatesCallerCancellation() = runBlocking {
        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val repository = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = { null },
            dispatcher = queue,
        )
        queue.drain()

        // Caller cancelled while awaiting completion.
        val awaitingCaller = async(start = CoroutineStart.UNDISPATCHED) { repository.refreshAwait() }
        assertFalse(awaitingCaller.isCompleted)
        awaitingCaller.cancelAndJoin()
        assertTrue(awaitingCaller.isCancelled)
        queue.drain()

        // Caller already cancelled before entering refreshAwait must throw without queueing work.
        var caught: CancellationException? = null
        val preCancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            cancel()
            try {
                repository.refreshAwait()
                fail("expected CancellationException")
            } catch (e: CancellationException) {
                caught = e
                throw e
            }
        }
        assertTrue(preCancelled.isCancelled)
        assertTrue(caught != null)
        assertTrue(queue.jobs.isEmpty())
        repoScope.cancel()
    }

    @Test
    fun injectedNullFetchSiteDoesNotFallBackToNetwork() = runBlocking {
        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val requestedUrls = mutableListOf<String>()
        val selector = SiteSelector(
            maxContentBytes = CatalogStore.MAX_CATALOG_BYTES,
            dispatcher = queue,
            openConnection = { url ->
                requestedUrls += url
                throw java.io.IOException("network disabled in test")
            },
        )
        val repository = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = { null },
            selector = selector,
            dispatcher = queue,
        )
        queue.drain()

        assertTrue("injected null hook must not call SiteSelector: $requestedUrls", requestedUrls.isEmpty())
        assertEquals(CatalogState.Unreachable, repository.state.value)
        repoScope.cancel()
    }

    @Test
    fun absentFetchSiteUsesSiteSelector() = runBlocking {
        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val requestedUrls = mutableListOf<String>()
        val selector = SiteSelector(
            maxContentBytes = CatalogStore.MAX_CATALOG_BYTES,
            dispatcher = queue,
            openConnection = { url ->
                requestedUrls += url
                throw java.io.IOException("network disabled in test")
            },
        )
        val repository = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = null,
            selector = selector,
            dispatcher = queue,
        )
        queue.drain()

        assertTrue("absent fetchSite hook must use SiteSelector", requestedUrls.isNotEmpty())
        assertEquals(CatalogState.Unreachable, repository.state.value)
        repoScope.cancel()
    }

    @Test
    fun offlineLoadRejectsCachedCatalogOlderThanPersistentBaseline() = runBlocking {
        val oldBytes = catalogBytes("old", generatedAt = 100)
        assertTrue(CatalogStore.writeCache(cacheDir, oldBytes, sign(oldBytes), publicKey))
        assertTrue(CatalogStore.writeBaseline(baselineDir, 200))

        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val repository = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = { null },
            dispatcher = queue,
        )
        queue.drain()

        assertEquals(CatalogState.Unreachable, repository.state.value)
        repoScope.cancel()
    }

    @Test
    fun offlineLoadAcceptsCachedCatalogEqualToPersistentBaseline() = runBlocking {
        val bytes = catalogBytes("equal", generatedAt = 200)
        assertTrue(CatalogStore.writeCache(cacheDir, bytes, sign(bytes), publicKey))
        assertTrue(CatalogStore.writeBaseline(baselineDir, 200))

        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val repository = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = { null },
            dispatcher = queue,
        )
        queue.drain()

        val state = repository.state.value as CatalogState.Ready
        assertEquals(200L, state.catalog.generatedAt)
        assertEquals(listOf("equal"), rootfsIds(state))
        assertTrue(state.cachedAt != null)
        repoScope.cancel()
    }

    @Test
    fun failedCacheWriteAfterBaselineAdvanceDoesNotExposeOldCacheOffline() = runBlocking {
        val oldBytes = catalogBytes("old", generatedAt = 100)
        assertTrue(CatalogStore.writeCache(cacheDir, oldBytes, sign(oldBytes), publicKey))

        // Block catalog.cache.tmp with a non-empty directory so writeCache fails while writeBaseline succeeds.
        val blockingTmp = File(cacheDir, "${CatalogStore.CACHE_FILE}.tmp")
        assertTrue(blockingTmp.mkdirs())
        File(blockingTmp, "blocker").writeText("locked")

        val newBytes = catalogBytes("new", generatedAt = 200)
        var online = true
        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val first = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = { if (online) newBytes to sign(newBytes) else null },
            dispatcher = queue,
        )
        queue.drain()

        assertEquals(200L, CatalogStore.readBaseline(baselineDir))
        assertEquals(200L, (first.state.value as CatalogState.Ready).catalog.generatedAt)

        // Same instance going offline keeps its in-memory Ready(200) instead of reverting to disk 100.
        online = false
        first.refresh()
        queue.drain()
        assertEquals(200L, (first.state.value as CatalogState.Ready).catalog.generatedAt)

        // A fresh instance going offline must reject the unreplaced cache(100) against baseline(200).
        val second = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = { null },
            dispatcher = queue,
        )
        queue.drain()
        assertEquals(CatalogState.Unreachable, second.state.value)
        repoScope.cancel()
    }

    @Test
    fun offlineLoadRespectsUnmigratedLegacyBaselineEvenWhenMigrationFails() = runBlocking {
        val oldBytes = catalogBytes("old", generatedAt = 100)
        assertTrue(CatalogStore.writeCache(cacheDir, oldBytes, sign(oldBytes), publicKey))
        assertTrue(CatalogStore.writeBaseline(cacheDir, 200))

        // Replace baselineDir with a regular file so migration cannot write into it.
        val blockedBaselineDir = File(temporaryFolder.root, "blocked-baseline-dir")
        blockedBaselineDir.writeText("not-a-directory")

        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val failingMigrationRepo = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = blockedBaselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = { null },
            dispatcher = queue,
        )
        queue.drain()
        assertEquals(CatalogState.Unreachable, failingMigrationRepo.state.value)
        assertTrue(File(cacheDir, CatalogStore.BASELINE_FILE).isFile)

        // Once baselineDir is writable, migration moves the legacy baseline and still rejects cache(100).
        val migratingRepo = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = { null },
            dispatcher = queue,
        )
        queue.drain()
        assertEquals(CatalogState.Unreachable, migratingRepo.state.value)
        assertEquals(200L, CatalogStore.readBaseline(baselineDir))
        assertFalse(File(cacheDir, CatalogStore.BASELINE_FILE).exists())
        repoScope.cancel()
    }

    @Test
    fun offlineRefreshDropsInMemoryReadyCatalogOlderThanAdvancedBaseline() = runBlocking {
        val oldBytes = catalogBytes("old", generatedAt = 100)
        assertTrue(CatalogStore.writeCache(cacheDir, oldBytes, sign(oldBytes), publicKey))

        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val repository = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = { null },
            dispatcher = queue,
        )
        queue.drain()
        assertEquals(100L, (repository.state.value as CatalogState.Ready).catalog.generatedAt)

        // Advance baseline externally, then refresh offline.
        assertTrue(CatalogStore.writeBaseline(baselineDir, 200))
        repository.refresh()
        queue.drain()
        assertEquals(CatalogState.Unreachable, repository.state.value)
        repoScope.cancel()
    }

    @Test
    fun staleFetchDoesNotOverwriteCacheOrPublishAfterBaselineAdvances() = runBlocking {
        val bytes100 = catalogBytes("v100", generatedAt = 100)
        val bytes150 = catalogBytes("v150", generatedAt = 150)
        val bytes200 = catalogBytes("v200", generatedAt = 200)
        assertTrue(CatalogStore.writeBaseline(baselineDir, 100))
        assertTrue(CatalogStore.writeCache(cacheDir, bytes100, sign(bytes100), publicKey))

        val attempt = AtomicInteger(0)
        val fetchStarted = CompletableDeferred<Unit>()
        val fetchGate = CompletableDeferred<Pair<ByteArray, String>?>()
        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val repository = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = {
                if (attempt.incrementAndGet() == 1) {
                    null
                } else {
                    fetchStarted.complete(Unit)
                    fetchGate.await()
                }
            },
            dispatcher = queue,
        )
        queue.drain()
        assertEquals(100L, (repository.state.value as CatalogState.Ready).catalog.generatedAt)

        // Start a refresh while the baseline is still 100, then pause fetchSite.
        val caller = async(start = CoroutineStart.UNDISPATCHED) { repository.refreshAwait() }
        queue.drain()
        assertTrue(fetchStarted.isCompleted)

        // Another refresh advances both the persistent baseline and cache to 200 before 150 returns.
        assertTrue(CatalogStore.writeBaseline(baselineDir, 200))
        assertTrue(CatalogStore.writeCache(cacheDir, bytes200, sign(bytes200), publicKey))

        fetchGate.complete(bytes150 to sign(bytes150))
        queue.drain()
        yield()

        assertTrue(caller.isCompleted)
        assertNull(caller.await())
        assertEquals(200L, CatalogStore.readBaseline(baselineDir))
        val cached = CatalogStore.readCache(cacheDir, publicKey, baselineDir)
        assertEquals(200L, cached?.catalog?.generatedAt)
        assertEquals(listOf("v200"), cached?.catalog?.items?.filterIsInstance<RootfsItem>()?.map { it.id })
        assertEquals(CatalogState.Unreachable, repository.state.value)
        repoScope.cancel()
    }

    @Test
    fun staleFetchRejectedWhenAnotherRepositoryAdvancesBaseline() = runBlocking {
        val bytes100 = catalogBytes("v100", generatedAt = 100)
        val bytes150 = catalogBytes("v150", generatedAt = 150)
        val bytes200 = catalogBytes("v200", generatedAt = 200)
        assertTrue(CatalogStore.writeBaseline(baselineDir, 100))
        assertTrue(CatalogStore.writeCache(cacheDir, bytes100, sign(bytes100), publicKey))

        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val fetchStarted = CompletableDeferred<Unit>()
        val fetchGate = CompletableDeferred<Pair<ByteArray, String>?>()
        val firstAttempt = AtomicInteger(0)
        val first = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = {
                if (firstAttempt.incrementAndGet() == 1) {
                    null
                } else {
                    fetchStarted.complete(Unit)
                    fetchGate.await()
                }
            },
            dispatcher = queue,
        )
        queue.drain()
        val caller = async(start = CoroutineStart.UNDISPATCHED) { first.refreshAwait() }
        queue.drain()
        assertTrue(fetchStarted.isCompleted)

        val second = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = { bytes200 to sign(bytes200) },
            dispatcher = queue,
        )
        queue.drain()
        assertEquals(200L, (second.state.value as CatalogState.Ready).catalog.generatedAt)

        fetchGate.complete(bytes150 to sign(bytes150))
        queue.drain()
        yield()

        assertNull(caller.await())
        assertEquals(200L, CatalogStore.readBaseline(baselineDir))
        assertEquals(200L, CatalogStore.readCache(cacheDir, publicKey, baselineDir)?.catalog?.generatedAt)
        assertEquals(200L, (second.state.value as CatalogState.Ready).catalog.generatedAt)
        assertEquals(CatalogState.Unreachable, first.state.value)
        repoScope.cancel()
    }

    @Test
    fun equalGeneratedAtRestoresMissingCacheAfterBaselineAdvance() = runBlocking {
        val bytes200 = catalogBytes("v200", generatedAt = 200)
        assertTrue(CatalogStore.writeBaseline(baselineDir, 100))

        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val attempt = AtomicInteger(0)
        val fetchStarted = CompletableDeferred<Unit>()
        val fetchGate = CompletableDeferred<Pair<ByteArray, String>?>()
        val repository = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = {
                if (attempt.incrementAndGet() == 1) {
                    null
                } else {
                    fetchStarted.complete(Unit)
                    fetchGate.await()
                }
            },
            dispatcher = queue,
        )
        queue.drain()

        val caller = async(start = CoroutineStart.UNDISPATCHED) { repository.refreshAwait() }
        queue.drain()
        assertTrue(fetchStarted.isCompleted)

        // Baseline reaches 200 without a cache file; a valid catalog equal to 200 must restore cache.
        assertTrue(CatalogStore.writeBaseline(baselineDir, 200))
        fetchGate.complete(bytes200 to sign(bytes200))
        queue.drain()
        yield()

        val fresh = caller.await()
        assertEquals(200L, fresh?.generatedAt)
        assertEquals(200L, CatalogStore.readBaseline(baselineDir))
        assertEquals(200L, CatalogStore.readCache(cacheDir, publicKey, baselineDir)?.catalog?.generatedAt)
        val state = repository.state.value as CatalogState.Ready
        assertEquals(200L, state.catalog.generatedAt)
        assertNull(state.cachedAt)
        repoScope.cancel()
    }

    @Test
    fun offlineRefreshDropsStaleInMemoryReadyWhenBaselineAdvancesMidFlight() = runBlocking {
        val bytes100 = catalogBytes("v100", generatedAt = 100)
        assertTrue(CatalogStore.writeBaseline(baselineDir, 100))
        assertTrue(CatalogStore.writeCache(cacheDir, bytes100, sign(bytes100), publicKey))

        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val attempt = AtomicInteger(0)
        val fetchStarted = CompletableDeferred<Unit>()
        val fetchGate = CompletableDeferred<Pair<ByteArray, String>?>()
        val repository = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = {
                if (attempt.incrementAndGet() == 1) {
                    null
                } else {
                    fetchStarted.complete(Unit)
                    fetchGate.await()
                }
            },
            dispatcher = queue,
        )
        queue.drain()
        assertEquals(100L, (repository.state.value as CatalogState.Ready).catalog.generatedAt)

        val caller = async(start = CoroutineStart.UNDISPATCHED) { repository.refreshAwait() }
        queue.drain()
        assertTrue(fetchStarted.isCompleted)

        assertTrue(CatalogStore.writeBaseline(baselineDir, 200))
        fetchGate.complete(null)
        queue.drain()
        yield()

        assertNull(caller.await())
        assertEquals(200L, CatalogStore.readBaseline(baselineDir))
        assertEquals(CatalogState.Unreachable, repository.state.value)
        repoScope.cancel()
    }

    @Test
    fun cancelledFetchDoesNotWriteDiskOrOverwriteNewerCommit() = runBlocking {
        val bytes150 = catalogBytes("v150", generatedAt = 150)
        val bytes200 = catalogBytes("v200", generatedAt = 200)
        val queue = QueueDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + queue)
        val attempt = AtomicInteger(0)
        val fetchGateA = CompletableDeferred<Pair<ByteArray, String>?>()
        val repository = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = {
                when (attempt.incrementAndGet()) {
                    1 -> null
                    2 -> fetchGateA.await()
                    else -> bytes200 to sign(bytes200)
                }
            },
            dispatcher = queue,
        )
        queue.drain()

        val callerA = async(start = CoroutineStart.UNDISPATCHED) { repository.refreshAwait() }
        queue.drain()
        fetchGateA.complete(bytes150 to sign(bytes150))

        // Cancel A right after its fetch is ready to enter the commit region, then run B (200).
        val callerB = async(start = CoroutineStart.UNDISPATCHED) { repository.refreshAwait() }
        queue.drain()
        yield()

        assertNull(callerA.await())
        assertEquals(200L, callerB.await()?.generatedAt)
        assertEquals(200L, CatalogStore.readBaseline(baselineDir))
        assertEquals(200L, CatalogStore.readCache(cacheDir, publicKey, baselineDir)?.catalog?.generatedAt)
        assertEquals(200L, (repository.state.value as CatalogState.Ready).catalog.generatedAt)
        repoScope.cancel()
    }

    @Test(timeout = 10_000)
    fun refreshWaitsForInFlightCommitBeforeReadingAndRejectsOlderFetch() = runBlocking {
        val bytes100 = catalogBytes("v100", generatedAt = 100)
        val bytes150 = catalogBytes("v150", generatedAt = 150)
        val bytes200 = catalogBytes("v200", generatedAt = 200)
        assertTrue(CatalogStore.writeBaseline(baselineDir, 100))
        assertTrue(CatalogStore.writeCache(cacheDir, bytes100, sign(bytes100), publicKey))

        val executor = Executors.newCachedThreadPool()
        val ioDispatcher = executor.asCoroutineDispatcher()
        val commitWritten = CountDownLatch(1)
        val bEntered = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        val pausedOnce = AtomicBoolean(false)
        val bDispatched = AtomicBoolean(false)
        val scopeDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                executor.execute {
                    // Hold A's resume right after its synchronous commit wrote 200, before it
                    // releases commitMutex, so B must wait for A's IO completion.
                    if (CatalogStore.readBaseline(baselineDir) == 200L) {
                        if (pausedOnce.compareAndSet(false, true)) {
                            commitWritten.countDown()
                            releaseCommit.await(5, TimeUnit.SECONDS)
                        } else if (bDispatched.compareAndSet(false, true)) {
                            bEntered.countDown()
                        }
                    }
                    block.run()
                }
            }
        }
        val repoScope = CoroutineScope(SupervisorJob() + scopeDispatcher)
        val attempt = AtomicInteger(0)
        val initialDone = CompletableDeferred<Unit>()
        val repository = CatalogRepository(
            cacheDir = cacheDir,
            baselineDir = baselineDir,
            scope = repoScope,
            sites = listOf(siteA),
            publicKey = publicKey,
            fetchSite = {
                when (attempt.incrementAndGet()) {
                    1 -> {
                        initialDone.complete(Unit)
                        null
                    }
                    2 -> bytes200 to sign(bytes200)
                    else -> bytes150 to sign(bytes150)
                }
            },
            dispatcher = ioDispatcher,
        )
        try {
            initialDone.await()
            awaitState(repository) { it is CatalogState.Ready && it.catalog.generatedAt == 100L }

            val callerA = async(start = CoroutineStart.UNDISPATCHED) { repository.refreshAwait() }
            assertTrue(commitWritten.await(5, TimeUnit.SECONDS))

            // Cancelling A does not release commitMutex until A's synchronous write finishes resuming.
            val callerB = async(start = CoroutineStart.UNDISPATCHED) { repository.refreshAwait() }
            assertTrue(bEntered.await(5, TimeUnit.SECONDS))
            assertFalse(callerB.isCompleted)
            releaseCommit.countDown()

            assertNull(callerA.await())
            assertNull(callerB.await())
            assertEquals(200L, CatalogStore.readBaseline(baselineDir))
            assertEquals(200L, CatalogStore.readCache(cacheDir, publicKey, baselineDir)?.catalog?.generatedAt)
            assertEquals(200L, (repository.state.value as CatalogState.Ready).catalog.generatedAt)
        } finally {
            releaseCommit.countDown()
            repoScope.cancel()
            executor.shutdownNow()
        }
    }
}
