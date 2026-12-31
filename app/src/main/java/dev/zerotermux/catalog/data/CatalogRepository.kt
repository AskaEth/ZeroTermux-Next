package dev.zerotermux.catalog.data

import android.content.Context
import android.util.Log
import dev.zerotermux.BuildConfig
import dev.zerotermux.catalog.Catalog
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.data.SiteSelector
import dev.zerotermux.download.data.SiteSelector.Fetch
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The download-site catalog for the app: catalog.json plus catalog.json.sig are fetched from
 * every configured site in parallel and the first pair that verifies wins; the verified bytes go
 * to [cacheDir] through [CatalogStore.writeCache] so a later offline launch still shows the last
 * good list, timestamped. A site that fails never hides a working one, and when every site fails
 * the cache — or an honest "unreachable" — is what remains (doc/runtime.md, "Download site and
 * catalog").
 */
internal class CatalogRepository(
    private val cacheDir: File,
    private val baselineDir: File = cacheDir,
    private val scope: CoroutineScope,
    private val sites: List<DownloadSite>,
    /** The build's catalog signing key, injected like the site addresses; empty without sites. */
    private val publicKey: String = BuildConfig.CATALOG_PUBLIC_KEY,
    /** Test hook: replaces the per-site HTTP pair fetch; null uses [SiteSelector]. */
    private val fetchSite: (suspend (DownloadSite) -> Pair<ByteArray, String>?)? = null,
    private val selector: SiteSelector = SiteSelector(
        // The same cap CatalogStore enforces on the cache, so a catalog that verifies is
        // never too big to store.
        maxContentBytes = CatalogStore.MAX_CATALOG_BYTES,
    ),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    private val _state = MutableStateFlow<CatalogState>(CatalogState.Loading)
    val state: StateFlow<CatalogState> = _state

    /** False when the build has no download sites; the creation page then offers local sources only. */
    val configured: Boolean get() = sites.isNotEmpty()

    // Cancelling an old job does not interrupt synchronous disk I/O already running on
    // [dispatcher]; serialize baseline/cache reads and commits so a newer refresh waits for
    // any in-flight write and always observes the latest baseline.
    private val commitMutex = Mutex()
    private var job: Job? = null

    init {
        refresh()
    }

    /** Re-runs the fetch; a verified cache is shown while the network answer is pending. */
    fun refresh() {
        launchLoad()
    }

    /**
     * Re-runs the fetch and suspends until the network attempt finishes, returning the freshly
     * verified [Catalog] or `null` when unconfigured, unreachable, or signature verification fails.
     */
    suspend fun refreshAwait(): Catalog? {
        // Honour caller cancellation before replacing any in-flight load.
        currentCoroutineContext().ensureActive()
        val result = CompletableDeferred<Catalog?>()
        launchLoad(result)
        return result.await()
    }

    private fun launchLoad(completion: CompletableDeferred<Catalog?>? = null) {
        job?.cancel()
        if (!scope.isActive) {
            completion?.complete(null)
            return
        }
        val next = scope.launch {
            var fresh: Catalog? = null
            try {
                fresh = load()
            } finally {
                completion?.complete(fresh)
            }
        }
        job = next
        // invokeOnCompletion covers cancellation before the first dispatch and an already
        // cancelled parent scope, where the coroutine body (and its finally block) never runs.
        completion?.let { deferred ->
            next.invokeOnCompletion { deferred.complete(null) }
        }
    }

    private suspend fun load(): Catalog? {
        if (sites.isEmpty()) {
            _state.value = CatalogState.Unconfigured
            return null
        }
        val baseline = commitMutex.withLock {
            currentCoroutineContext().ensureActive()
            withContext(dispatcher) {
                currentCoroutineContext().ensureActive()
                migrateBaselineIfNeeded()
                val recordedBaseline = CatalogStore.readEffectiveBaseline(cacheDir, baselineDir)
                val cached = CatalogStore.readCache(cacheDir, publicKey, baselineDir)
                // A cache file that no longer verifies or predates the rollback baseline reads
                // exactly like no cache; without this line an offline launch's Unreachable hides it.
                if (cached == null && File(cacheDir, CatalogStore.CACHE_FILE).isFile) {
                    logWarn(
                        "cached catalog rejected: verification failed or older than baseline $recordedBaseline",
                    )
                }
                currentCoroutineContext().ensureActive()
                if (cached != null) {
                    _state.update { current ->
                        // Never replace a newer in-memory Ready catalog with an older cached snapshot.
                        if (current !is CatalogState.Ready || cached.catalog.generatedAt >= current.catalog.generatedAt) {
                            CatalogState.Ready(cached.catalog, cached.writtenAt)
                        } else {
                            current
                        }
                    }
                } else {
                    _state.update { current ->
                        // If the baseline moved past an in-memory Ready catalog (for example after a
                        // migration or another write), drop the stale snapshot so offline fallback fails closed.
                        if (current is CatalogState.Ready && current.catalog.generatedAt < recordedBaseline) {
                            CatalogState.Loading
                        } else {
                            current
                        }
                    }
                }
                // Rollback protection: a catalog is only adopted when it is at least as new as the
                // newest generatedAt this device accepted — the cached catalog's, or the baseline
                // recorded on device when the cache itself is gone.
                maxOf(cached?.catalog?.generatedAt ?: 0L, recordedBaseline)
            }
        }
        val fresh = fetchFresh(baseline)
        return commitMutex.withLock {
            currentCoroutineContext().ensureActive()
            withContext(dispatcher) {
                currentCoroutineContext().ensureActive()
                if (fresh != null) {
                    // Re-check the effective baseline inside the serialized commit region and write
                    // baseline + cache under CatalogStore's lock so a baseline advanced while
                    // fetchSite was suspended cannot be overwritten by an older catalog.
                    when (
                        val commit = CatalogStore.writeVerifiedCatalog(
                            cacheDir = cacheDir,
                            baselineDir = baselineDir,
                            generatedAt = fresh.catalog.generatedAt,
                            catalogBytes = fresh.bytes,
                            signatureBase64 = fresh.signature,
                            publicKeyBase64 = publicKey,
                        )
                    ) {
                        is CatalogStore.CommitResult.Accepted -> {
                            if (!commit.baselineWritten) {
                                logWarn("catalog baseline write failed")
                            }
                            if (!commit.cacheWritten) {
                                logWarn("verified catalog cache write failed")
                            }
                            currentCoroutineContext().ensureActive()
                            _state.update { current ->
                                if (current !is CatalogState.Ready || fresh.catalog.generatedAt >= current.catalog.generatedAt) {
                                    CatalogState.Ready(fresh.catalog, cachedAt = null)
                                } else {
                                    current
                                }
                            }
                            fresh.catalog
                        }
                        is CatalogStore.CommitResult.Rejected -> {
                            logWarn(
                                "catalog rejected before commit: generatedAt ${fresh.catalog.generatedAt} " +
                                    "is older than the accepted ${commit.effectiveBaseline}",
                            )
                            currentCoroutineContext().ensureActive()
                            _state.update { current ->
                                if (current !is CatalogState.Ready || current.catalog.generatedAt < commit.effectiveBaseline) {
                                    CatalogState.Unreachable
                                } else {
                                    current
                                }
                            }
                            null
                        }
                    }
                } else {
                    val latestBaseline = CatalogStore.readEffectiveBaseline(cacheDir, baselineDir)
                    currentCoroutineContext().ensureActive()
                    _state.update { current ->
                        if (current !is CatalogState.Ready || current.catalog.generatedAt < latestBaseline) {
                            CatalogState.Unreachable
                        } else {
                            current
                        }
                    }
                    null
                }
            }
        }
    }

    /**
     * The first site whose catalog.json and catalog.json.sig pair arrives complete,
     * verifies, and is not older than [minGeneratedAt]; losing sites are cancelled as soon
     * as a winner is known.
     */
    private suspend fun fetchFresh(minGeneratedAt: Long): VerifiedCatalog? = coroutineScope {
        val pending = sites
            .map { site -> async(dispatcher) { fetchVerified(site, minGeneratedAt) } }
            .toMutableList()
        var found: VerifiedCatalog? = null
        while (found == null && pending.isNotEmpty()) {
            val (winner, result) = select<Pair<Deferred<VerifiedCatalog?>, VerifiedCatalog?>> {
                pending.forEach { deferred -> deferred.onAwait { deferred to it } }
            }
            pending.remove(winner)
            found = result
        }
        pending.forEach { it.cancel() }
        found
    }

    /**
     * One site's pair: both files must arrive, the signature must verify, the JSON must
     * parse, and the catalog must not be older than [minGeneratedAt] — an older one is a
     * replayed rollback, so the site counts as failed and the race moves on. Any
     * unexpected exception also counts as this site failing: letting it escape would
     * surface through `select`'s onAwait and kill load() instead of degrading to the
     * next site or an honest Unreachable.
     */
    private suspend fun fetchVerified(site: DownloadSite, minGeneratedAt: Long): VerifiedCatalog? = try {
        // Distinguish an absent hook from an injected hook that intentionally returns null.
        val pair = if (fetchSite != null) {
            fetchSite.invoke(site)
        } else {
            fetchSitePair(site)
        }
        val (bytes, sig) = pair ?: return null
        if (!CatalogStore.verifySignature(bytes, sig, publicKey)) {
            logWarn("catalog signature verification failed for site ${site.rootUrl}")
            return null
        }
        val catalog = CatalogStore.parse(bytes)
        if (catalog == null) {
            logWarn("catalog parse failed for site ${site.rootUrl}")
            return null
        }
        if (catalog.generatedAt < minGeneratedAt) {
            logWarn(
                "catalog from ${site.rootUrl} rejected: generatedAt ${catalog.generatedAt} " +
                    "is older than the accepted ${minGeneratedAt}",
            )
            return null
        }
        VerifiedCatalog(catalog, bytes, sig)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logWarn("catalog fetch from ${site.rootUrl} failed unexpectedly", e)
        null
    }

    /**
     * catalog.json and catalog.json.sig from one site over HTTP; null on any failure — the
     * reason is logged here so a losing or broken site leaves a trace in logcat.
     */
    private suspend fun fetchSitePair(site: DownloadSite): Pair<ByteArray, String>? = coroutineScope {
        val catalogBytes = async(dispatcher) {
            selector.get(site, CatalogStore.CATALOG_FILE)
        }
        val signature = async(dispatcher) {
            selector.get(site, CatalogStore.SIGNATURE_FILE)
        }
        // The signature is tiny and answers first; when it fails the pair is dead, so
        // the catalog download is cancelled — its socket disconnects instead of
        // running out the read timeout.
        val sigText = when (val sig = signature.await()) {
            is Fetch.Failed -> {
                catalogBytes.cancel()
                logWarn("catalog signature fetch from ${site.rootUrl} failed: ${sig.reason}")
                return@coroutineScope null
            }
            is Fetch.Bytes -> sig.data.toString(Charsets.UTF_8)
        }
        when (val bytes = catalogBytes.await()) {
            is Fetch.Failed -> {
                logWarn("catalog fetch from ${site.rootUrl} failed: ${bytes.reason}")
                null
            }
            is Fetch.Bytes -> bytes.data to sigText
        }
    }

    /**
     * Moves any pre-existing `catalog.baseline` out of [cacheDir] into [baselineDir] once,
     * so clearing the app cache no longer resets rollback protection.
     */
    private fun migrateBaselineIfNeeded() {
        if (baselineDir.absolutePath == cacheDir.absolutePath) return
        val legacyFile = File(cacheDir, CatalogStore.BASELINE_FILE)
        if (!legacyFile.isFile) return
        val legacyBaseline = CatalogStore.readBaseline(cacheDir)
        if (legacyBaseline == 0L || CatalogStore.writeBaseline(baselineDir, legacyBaseline)) {
            legacyFile.delete()
        } else {
            logWarn("legacy catalog baseline migration failed")
        }
    }

    private data class VerifiedCatalog(val catalog: Catalog, val bytes: ByteArray, val signature: String)

    companion object {
        /**
         * The on-device catalog cache every reader shares: the repository writes it on each
         * verified fetch and other installs (the Termux bootstrap) read the last verified
         * copy back through [CatalogStore.readCache].
         */
        fun cacheDir(context: Context): File = File(context.cacheDir, "catalog")

        /**
         * The persistent directory for the rollback baseline (`catalog.baseline`), stored under
         * `filesDir` so clearing the app cache never resets rollback protection.
         */
        fun baselineDir(context: Context): File = File(context.filesDir, "catalog")
    }
}

private const val TAG = "CatalogRepository"

private fun logWarn(message: String, error: Throwable? = null) {
    if (error == null) Log.w(TAG, message) else Log.w(TAG, message, error)
}

/** The one catalog repository of the process, shared by the creation page and access servers. */
internal object CatalogRepositories {
    @Volatile
    private var instance: CatalogRepository? = null

    fun repository(context: Context): CatalogRepository = instance ?: synchronized(this) {
        val app = context.applicationContext
        instance ?: CatalogRepository(
            cacheDir = CatalogRepository.cacheDir(app),
            baselineDir = CatalogRepository.baselineDir(app),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            sites = DownloadSite.all(app),
        ).also { instance = it }
    }
}
