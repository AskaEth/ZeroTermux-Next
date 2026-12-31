package dev.zerotermux.update

import dev.zerotermux.catalog.AppRelease
import dev.zerotermux.catalog.Catalog
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.common.RepairSession
import dev.zerotermux.download.DownloadRequest
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.update.data.AppUpdateManager
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppUpdateManagerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val sites = listOf(DownloadSite("https://example.com"))

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun release(
        versionCode: Long,
        payload: ByteArray = "apk-content-$versionCode".toByteArray(),
        sha256: String = sha256Hex(payload),
        sizeBytes: Long = payload.size.toLong(),
    ) = AppRelease(
        versionName = "1.0.$versionCode",
        versionCode = versionCode,
        url = "app/zerotermux-$versionCode.apk",
        sizeBytes = sizeBytes,
        sha256 = sha256,
        publishedAt = 1700000000L,
    )

    private fun readyCatalog(app: AppRelease?) = CatalogState.Ready(
        catalog = Catalog(
            schema = 1,
            generatedAt = 1700000000L,
            items = emptyList(),
            skipped = emptyList(),
            app = app,
        ),
        cachedAt = null,
    )

    @Test
    fun versionComparisonRequiresStrictlyGreaterVersionCode() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val catalogState = MutableStateFlow<CatalogState>(CatalogState.Loading)
        val cacheDir = temporaryFolder.newFolder("update-compare")
        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ -> DownloadResult.Success(target, false) },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        assertEquals(AppUpdate.None, manager.state.value)

        catalogState.value = readyCatalog(release(versionCode = 9L))
        assertEquals(AppUpdate.None, manager.state.value)

        catalogState.value = readyCatalog(release(versionCode = 10L))
        assertEquals(AppUpdate.None, manager.state.value)

        val newer = release(versionCode = 11L)
        catalogState.value = readyCatalog(newer)
        assertEquals(AppUpdate.Available(newer), manager.state.value)

        // Catalog refresh removing the update clears Available back to None.
        catalogState.value = readyCatalog(null)
        assertEquals(AppUpdate.None, manager.state.value)
        managerScope.cancel()
    }

    @Test
    fun repairModeSkipsTheAutomaticCheckUntilItEnds() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val newer = release(versionCode = 11L)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(newer))
        val repairMode = MutableStateFlow<RepairSession?>(RepairSession.Manual)
        val manager = AppUpdateManager(
            updateCacheDir = temporaryFolder.newFolder("update-repair"),
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ -> DownloadResult.Success(target, false) },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
            repairMode = repairMode,
        )

        // Neither the catalog at hand nor a refresh during the session is evaluated.
        assertEquals(AppUpdate.None, manager.state.value)
        catalogState.value = readyCatalog(release(versionCode = 12L))
        assertEquals(AppUpdate.None, manager.state.value)

        // Leaving repair mode evaluates the catalog as it stands then.
        repairMode.value = null
        assertEquals(AppUpdate.Available(release(versionCode = 12L)), manager.state.value)
        managerScope.cancel()
    }

    @Test
    fun unconfiguredSitesAlwaysStayNone() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(release(versionCode = 99L)))
        val cacheDir = temporaryFolder.newFolder("update-unconfigured")
        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = emptyList(),
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ -> DownloadResult.Success(target, false) },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        assertEquals(AppUpdate.None, manager.state.value)
        manager.download()
        assertEquals(AppUpdate.None, manager.state.value)
        managerScope.cancel()
    }

    @Test
    fun downloadVerificationFailureDeletesFileAndReportsFailed() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val validBytes = "expected-apk-bytes".toByteArray()
        val update = release(versionCode = 12L, payload = validBytes)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
        val cacheDir = temporaryFolder.newFolder("update-verify-fail")

        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ ->
                // Write corrupted bytes with matching length so SHA-256 verification fails.
                target.writeBytes("corrupted-apk-byte".toByteArray().copyOf(validBytes.size))
                DownloadResult.Success(target, false)
            },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        manager.download()
        val state = manager.state.first { it !is AppUpdate.Downloading }

        assertEquals(AppUpdate.Failed(AppUpdateFailure.Verify), state)
        assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
        managerScope.cancel()
    }

    @Test
    fun downloadSizeMismatchDeletesFileAndReportsFailed() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val validBytes = "expected-apk-bytes".toByteArray()
        val update = release(versionCode = 13L, payload = validBytes)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
        val cacheDir = temporaryFolder.newFolder("update-size-fail")

        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ ->
                target.writeBytes("short".toByteArray())
                DownloadResult.Success(target, false)
            },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        manager.download()
        val state = manager.state.first { it !is AppUpdate.Downloading }

        assertEquals(AppUpdate.Failed(AppUpdateFailure.Verify), state)
        assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
        managerScope.cancel()
    }

    @Test
    fun cancellingDownloadLeavesNoFilesInCacheDir() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val update = release(versionCode = 14L)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
        val cacheDir = temporaryFolder.newFolder("update-cancel")
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()

        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.IO,
            fetch = { _, _: DownloadRequest, target: File, _ ->
                File(target.parentFile, "${target.name}.part").writeBytes(byteArrayOf(1, 2, 3))
                File(target.parentFile, "${target.name}.part.json").writeText("{}")
                started.complete(Unit)
                hold.await()
                DownloadResult.Cancelled(3L)
            },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        manager.download()
        started.await()
        assertTrue(cacheDir.listFiles().orEmpty().isNotEmpty())

        manager.cancel()
        assertEquals(AppUpdate.Available(update), manager.state.value)
        assertTrue("cancelled download must leave no files", cacheDir.listFiles().orEmpty().isEmpty())
        managerScope.cancel()
    }

    @Test
    fun installOpensSettingsWhenUnpermittedAndLaunchesInstallerOncePermitted() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val payload = "real-apk-bytes".toByteArray()
        val update = release(versionCode = 15L, payload = payload)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
        val cacheDir = temporaryFolder.newFolder("update-install")
        var permitted = false
        var settingsOpened = 0
        val launchedFiles = mutableListOf<File>()

        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, onProgress ->
                onProgress(payload.size.toLong(), payload.size.toLong())
                target.writeBytes(payload)
                DownloadResult.Success(target, false)
            },
            canInstallPackages = { permitted },
            openInstallSettings = { settingsOpened++ },
            launchPackageInstaller = { file ->
                launchedFiles += file
                true
            },
        )

        manager.download()
        val ready = manager.state.first { it is AppUpdate.Ready } as AppUpdate.Ready
        assertTrue(ready.file.isFile)

        // First install attempt without permission opens system settings and stays Ready.
        manager.install()
        assertEquals(1, settingsOpened)
        assertTrue(launchedFiles.isEmpty())
        assertEquals(ready, manager.state.value)

        // After returning from settings with permission granted, tapping install launches installer.
        permitted = true
        manager.install()
        assertEquals(1, settingsOpened)
        assertEquals(listOf(ready.file), launchedFiles)
        assertFalse(launchedFiles.single().name.endsWith(".part"))
        managerScope.cancel()
    }

    @Test
    fun automaticCheckFailureStaysNone() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val catalogState = MutableStateFlow<CatalogState>(CatalogState.Loading)
        val cacheDir = temporaryFolder.newFolder("update-auto-fail")
        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ -> DownloadResult.Success(target, false) },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        assertEquals(AppUpdate.None, manager.state.value)

        catalogState.value = CatalogState.Unreachable
        assertEquals(AppUpdate.None, manager.state.value)

        catalogState.value = readyCatalog(release(versionCode = 10L))
        assertEquals(AppUpdate.None, manager.state.value)

        catalogState.value = CatalogState.Unreachable
        assertEquals(AppUpdate.None, manager.state.value)
        managerScope.cancel()
    }

    @Test
    fun manualCheckTransitionsThroughCheckingToAvailableUpToDateAndCheckFailed() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(null))
        val cacheDir = temporaryFolder.newFolder("update-manual-check")
        var pendingRefresh: CompletableDeferred<Catalog?>? = null
        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            refreshCatalog = { pendingRefresh!!.await() },
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ -> DownloadResult.Success(target, false) },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        assertEquals(AppUpdate.None, manager.state.value)

        // 1. Manual check finds a newer release.
        val newer = release(versionCode = 11L)
        pendingRefresh = CompletableDeferred()
        manager.checkForUpdate()
        assertEquals(AppUpdate.Checking, manager.state.value)
        // Cached catalog emissions during Checking must not overwrite Checking.
        catalogState.value = readyCatalog(release(versionCode = 10L))
        assertEquals(AppUpdate.Checking, manager.state.value)
        pendingRefresh.complete(readyCatalog(newer).catalog)
        assertEquals(AppUpdate.Available(newer), manager.state.value)

        // 2. Manual check with no newer release enters UpToDate.
        pendingRefresh = CompletableDeferred()
        manager.checkForUpdate()
        assertEquals(AppUpdate.Checking, manager.state.value)
        pendingRefresh.complete(readyCatalog(release(versionCode = 10L)).catalog)
        assertEquals(AppUpdate.UpToDate, manager.state.value)

        // 3. Manual check failure (network or signature error) enters CheckFailed.
        pendingRefresh = CompletableDeferred()
        manager.checkForUpdate()
        assertEquals(AppUpdate.Checking, manager.state.value)
        pendingRefresh.complete(null)
        assertEquals(AppUpdate.CheckFailed, manager.state.value)

        managerScope.cancel()
    }

    @Test
    fun retryAfterCancelKeepsTheRetryDownload() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val payload = "retry-apk-payload".toByteArray()
        val update = release(versionCode = 20L, payload = payload)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
        val cacheDir = temporaryFolder.newFolder("update-retry")
        val started = CompletableDeferred<Unit>()
        val drainOld = CompletableDeferred<Unit>()
        val installed = mutableListOf<File>()
        val seen = mutableListOf<AppUpdate>()
        var calls = 0
        var progressPublished = false
        lateinit var stateRef: StateFlow<AppUpdate>

        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, onProgress ->
                calls++
                if (calls == 1) {
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            // Like fetchDownload's drain, the cancelled attempt can still
                            // write residue and report progress after the cache was cleared.
                            File(target.parentFile, "${target.name}.part").writeBytes(byteArrayOf(1))
                            onProgress(1L, 2L)
                            drainOld.await()
                        }
                    }
                } else {
                    onProgress(3L, 10L)
                    progressPublished = stateRef.value == AppUpdate.Downloading(3L, 10L)
                    target.writeBytes(payload)
                    DownloadResult.Success(target, false)
                }
            },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { file ->
                installed += file
                true
            },
        )
        stateRef = manager.state
        managerScope.launch { manager.state.collect { seen += it } }

        manager.download()
        assertTrue(started.isCompleted)
        manager.cancel()
        assertEquals(AppUpdate.Available(update), manager.state.value)

        manager.download()
        // The retry waits on the download lock until the cancelled attempt finishes draining.
        assertEquals(1, calls)
        assertTrue(manager.state.value is AppUpdate.Downloading)

        drainOld.complete(Unit)
        val ready = manager.state.value as AppUpdate.Ready
        assertTrue(ready.file.isFile)
        assertTrue(payload.contentEquals(ready.file.readBytes()))
        // Neither attempt leaves residue behind.
        assertEquals(listOf(ready.file.name), cacheDir.listFiles()!!.map { it.name })
        // The cancelled attempt's late progress never reached the state, while the live
        // attempt's progress still publishes.
        assertTrue(seen.filterIsInstance<AppUpdate.Downloading>().none { it.done == 1L })
        assertTrue(progressPublished)

        manager.install()
        assertEquals(listOf(ready.file), installed)
        managerScope.cancel()
    }

    @Test
    fun fetchResultArrivingAfterCancelPublishesNothing() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val payload = "apk-content-21".toByteArray()
        val update = release(versionCode = 21L, payload = payload)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
        val cacheDir = temporaryFolder.newFolder("update-late-result")
        val started = CompletableDeferred<Unit>()
        val drainOld = CompletableDeferred<Unit>()
        var calls = 0

        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ ->
                calls++
                if (calls == 1) {
                    started.complete(Unit)
                    withContext(NonCancellable) { drainOld.await() }
                    // A fetch that finishes despite cancellation returns a result.
                    target.writeBytes("stale-apk".toByteArray())
                    DownloadResult.Success(target, false)
                } else {
                    target.writeBytes(payload)
                    DownloadResult.Success(target, false)
                }
            },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        manager.download()
        assertTrue(started.isCompleted)
        manager.cancel()
        assertEquals(AppUpdate.Available(update), manager.state.value)

        drainOld.complete(Unit)
        // The cancelled attempt's late success is discarded, not verified or published.
        assertEquals(AppUpdate.Available(update), manager.state.value)
        assertTrue(cacheDir.listFiles().orEmpty().isEmpty())

        manager.download()
        assertTrue(manager.state.value is AppUpdate.Ready)
        managerScope.cancel()
    }

    @Test
    fun sameVersionCodeWithDifferentSha256UsesSeparateFiles() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val payloadA = "apk-payload-A".toByteArray()
        val payloadB = "apk-payload-B".toByteArray()
        val releaseA = release(versionCode = 22L, payload = payloadA)
        val releaseB = release(versionCode = 22L, payload = payloadB)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(releaseA))
        val cacheDir = temporaryFolder.newFolder("update-sha-switch")
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        val targets = mutableListOf<File>()

        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ ->
                targets += target
                if (targets.size == 1) {
                    File(target.parentFile, "${target.name}.part").writeBytes(byteArrayOf(7))
                    started.complete(Unit)
                    hold.await()
                    DownloadResult.Cancelled(0L)
                } else {
                    target.writeBytes(payloadB)
                    DownloadResult.Success(target, false)
                }
            },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        manager.download()
        assertTrue(started.isCompleted)
        assertTrue(manager.state.value is AppUpdate.Downloading)

        // The catalog now advertises the same versionCode with a different digest.
        catalogState.value = readyCatalog(releaseB)
        assertEquals(AppUpdate.Available(releaseB), manager.state.value)

        manager.download()
        val ready = manager.state.value as AppUpdate.Ready
        assertTrue(payloadB.contentEquals(ready.file.readBytes()))
        assertEquals(2, targets.size)
        assertNotEquals(targets[0], targets[1])
        assertEquals(listOf(ready.file.name), cacheDir.listFiles()!!.map { it.name })
        managerScope.cancel()
    }

    @Test
    fun switchingToANewerVersionKeepsAttemptsApart() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val payloadA = "apk-payload-C".toByteArray()
        val payloadB = "apk-payload-D".toByteArray()
        val releaseA = release(versionCode = 23L, payload = payloadA)
        val releaseB = release(versionCode = 24L, payload = payloadB)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(releaseA))
        val cacheDir = temporaryFolder.newFolder("update-version-switch")
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        val targets = mutableListOf<File>()

        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ ->
                targets += target
                if (targets.size == 1) {
                    File(target.parentFile, "${target.name}.part").writeBytes(byteArrayOf(8))
                    started.complete(Unit)
                    hold.await()
                    DownloadResult.Cancelled(0L)
                } else {
                    target.writeBytes(payloadB)
                    DownloadResult.Success(target, false)
                }
            },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        manager.download()
        assertTrue(started.isCompleted)

        catalogState.value = readyCatalog(releaseB)
        assertEquals(AppUpdate.Available(releaseB), manager.state.value)

        manager.download()
        val ready = manager.state.value as AppUpdate.Ready
        assertTrue(payloadB.contentEquals(ready.file.readBytes()))
        assertEquals(2, targets.size)
        assertNotEquals(targets[0], targets[1])
        assertEquals(listOf(ready.file.name), cacheDir.listFiles()!!.map { it.name })
        managerScope.cancel()
    }

    @Test
    fun retryingTheSameReleaseKeepsItsTargetAndPartialFile() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val payload = "apk-content-25".toByteArray()
        val update = release(versionCode = 25L, payload = payload)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
        val cacheDir = temporaryFolder.newFolder("update-resume")
        val targets = mutableListOf<File>()

        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ ->
                targets += target
                if (targets.size == 1) {
                    File(target.parentFile, "${target.name}.part").writeBytes(byteArrayOf(5))
                    File(target.parentFile, "${target.name}.part.json").writeText("{}")
                    DownloadResult.NoProgress(0L, "stalled")
                } else {
                    target.writeBytes(payload)
                    DownloadResult.Success(target, false)
                }
            },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        manager.download()
        assertEquals(AppUpdate.Failed(AppUpdateFailure.NoProgress), manager.state.value)
        // A stalled attempt keeps its partial download for the retry to resume.
        assertTrue(File(cacheDir, "${targets[0].name}.part").isFile)

        manager.download()
        assertTrue(manager.state.value is AppUpdate.Ready)
        assertEquals(targets[0], targets[1])
        managerScope.cancel()
    }

    @Test
    fun attemptCancelledWhileQueuedOnTheDownloadLockNeverFetches() = runBlocking {
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val payload = "apk-content-26".toByteArray()
        val update = release(versionCode = 26L, payload = payload)
        val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
        val cacheDir = temporaryFolder.newFolder("update-queued-cancel")
        val started = CompletableDeferred<Unit>()
        val drainOld = CompletableDeferred<Unit>()
        var calls = 0

        val manager = AppUpdateManager(
            updateCacheDir = cacheDir,
            scope = managerScope,
            catalogState = catalogState,
            sites = sites,
            currentVersionCode = 10L,
            dispatcher = Dispatchers.Unconfined,
            fetch = { _, _, target, _ ->
                calls++
                if (calls == 1) {
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { drainOld.await() }
                    }
                } else {
                    target.writeBytes(payload)
                    DownloadResult.Success(target, false)
                }
            },
            canInstallPackages = { true },
            openInstallSettings = {},
            launchPackageInstaller = { true },
        )

        manager.download()
        assertTrue(started.isCompleted)
        manager.cancel()
        manager.download()
        // The second attempt is queued behind the draining first one.
        assertEquals(1, calls)
        assertTrue(manager.state.value is AppUpdate.Downloading)

        manager.cancel()
        assertEquals(AppUpdate.Available(update), manager.state.value)
        drainOld.complete(Unit)
        // The queued attempt was cancelled before it could fetch or write anything.
        assertEquals(1, calls)
        assertTrue(cacheDir.listFiles().orEmpty().isEmpty())

        manager.download()
        assertTrue(manager.state.value is AppUpdate.Ready)
        assertEquals(2, calls)
        managerScope.cancel()
    }

    @Test
    fun staleProgressCallbackCannotOverwriteCancelOrSameVersionRetry() = runBlocking {
        withTimeout(15_000L) {
            val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val payload = "apk-content-27".toByteArray()
            val update = release(versionCode = 27L, payload = payload)
            val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
            val cacheDir = temporaryFolder.newFolder("update-stale-progress-aba")
            val started = CompletableDeferred<Unit>()
            val holdSecond = CompletableDeferred<Unit>()
            val seen = mutableListOf<AppUpdate>()
            var staleProgress: ((Long, Long) -> Unit)? = null
            var calls = 0

            val manager = AppUpdateManager(
                updateCacheDir = cacheDir,
                scope = managerScope,
                catalogState = catalogState,
                sites = sites,
                currentVersionCode = 10L,
                dispatcher = Dispatchers.Unconfined,
                fetch = { _, _, target, onProgress ->
                    calls++
                    if (calls == 1) {
                        staleProgress = onProgress
                        started.complete(Unit)
                        awaitCancellation()
                    } else {
                        onProgress(5L, 100L)
                        holdSecond.await()
                        target.writeBytes(payload)
                        DownloadResult.Success(target, false)
                    }
                },
                canInstallPackages = { true },
                openInstallSettings = {},
                launchPackageInstaller = { true },
            )
            managerScope.launch { manager.state.collect { seen += it } }

            try {
                manager.download()
                started.await()
                manager.cancel()
                assertEquals(AppUpdate.Available(update), manager.state.value)

                // A late progress callback arriving after cancel must not restore Downloading.
                staleProgress!!.invoke(1L, 2L)
                assertEquals(AppUpdate.Available(update), manager.state.value)

                // Retry the exact same release; the old attempt's callback still must not publish.
                manager.download()
                assertEquals(AppUpdate.Downloading(5L, 100L), manager.state.value)
                staleProgress!!.invoke(1L, 2L)
                assertEquals(AppUpdate.Downloading(5L, 100L), manager.state.value)

                holdSecond.complete(Unit)
                val ready = manager.state.value as AppUpdate.Ready
                assertTrue(payload.contentEquals(ready.file.readBytes()))
                assertEquals(listOf(ready.file.name), cacheDir.listFiles()!!.map { it.name })
                assertTrue(seen.filterIsInstance<AppUpdate.Downloading>().none { it.done == 1L })
            } finally {
                holdSecond.complete(Unit)
                managerScope.cancel()
            }
        }
    }

    @Test
    fun lateFailureFromCancelledAttemptDoesNotOverwriteSameVersionRetry() = runBlocking {
        withTimeout(15_000L) {
            val lateFailures = listOf(
                DownloadResult.IoError("late-io"),
                DownloadResult.ChecksumMismatch("expected-sha256", "deadbeef"),
            )
            lateFailures.forEachIndexed { index, lateFailure ->
                val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                val versionCode = 28L + index
                val payload = "apk-content-$versionCode".toByteArray()
                val update = release(versionCode = versionCode, payload = payload)
                val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
                val cacheDir = temporaryFolder.newFolder("update-late-failure-$index")
                val started = CompletableDeferred<Unit>()
                val drainOld = CompletableDeferred<Unit>()
                val seen = mutableListOf<AppUpdate>()
                var calls = 0

                val manager = AppUpdateManager(
                    updateCacheDir = cacheDir,
                    scope = managerScope,
                    catalogState = catalogState,
                    sites = sites,
                    currentVersionCode = 10L,
                    dispatcher = Dispatchers.Unconfined,
                    fetch = { _, _, target, _ ->
                        calls++
                        if (calls == 1) {
                            started.complete(Unit)
                            withContext(NonCancellable) { drainOld.await() }
                            lateFailure
                        } else {
                            target.writeBytes(payload)
                            DownloadResult.Success(target, false)
                        }
                    },
                    canInstallPackages = { true },
                    openInstallSettings = {},
                    launchPackageInstaller = { true },
                )
                managerScope.launch { manager.state.collect { seen += it } }

                try {
                    manager.download()
                    started.await()
                    manager.cancel()
                    assertEquals(AppUpdate.Available(update), manager.state.value)

                    // Queue a retry for the exact same release while the cancelled attempt drains.
                    manager.download()
                    assertEquals(1, calls)
                    assertTrue(manager.state.value is AppUpdate.Downloading)

                    drainOld.complete(Unit)
                    val ready = manager.state.value as AppUpdate.Ready
                    assertEquals(2, calls)
                    assertTrue(payload.contentEquals(ready.file.readBytes()))
                    assertEquals(listOf(ready.file.name), cacheDir.listFiles()!!.map { it.name })
                    assertTrue(seen.none { it is AppUpdate.Failed })
                } finally {
                    drainOld.complete(Unit)
                    managerScope.cancel()
                }
            }
        }
    }

    @Test
    fun catalogAbaDiscardsLateProgressAndFailureFromPreviousAttempt() = runBlocking {
        withTimeout(15_000L) {
            val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val payloadA = "apk-content-aba-A".toByteArray()
            val payloadB = "apk-content-aba-B".toByteArray()
            val releaseA = release(versionCode = 30L, payload = payloadA)
            val releaseB = release(versionCode = 31L, payload = payloadB)
            val catalogState = MutableStateFlow<CatalogState>(readyCatalog(releaseA))
            val cacheDir = temporaryFolder.newFolder("update-catalog-aba")
            val started = CompletableDeferred<Unit>()
            val drainOld = CompletableDeferred<Unit>()
            val seen = mutableListOf<AppUpdate>()
            var staleProgress: ((Long, Long) -> Unit)? = null
            var calls = 0

            val manager = AppUpdateManager(
                updateCacheDir = cacheDir,
                scope = managerScope,
                catalogState = catalogState,
                sites = sites,
                currentVersionCode = 10L,
                dispatcher = Dispatchers.Unconfined,
                fetch = { _, _, target, onProgress ->
                    calls++
                    if (calls == 1) {
                        staleProgress = onProgress
                        started.complete(Unit)
                        withContext(NonCancellable) { drainOld.await() }
                        DownloadResult.IoError("late-aba")
                    } else {
                        onProgress(7L, 100L)
                        target.writeBytes(payloadA)
                        DownloadResult.Success(target, false)
                    }
                },
                canInstallPackages = { true },
                openInstallSettings = {},
                launchPackageInstaller = { true },
            )
            managerScope.launch { manager.state.collect { seen += it } }

            try {
                manager.download()
                started.await()

                // Switch away to releaseB and back to releaseA (same-release ABA).
                catalogState.value = readyCatalog(releaseB)
                assertEquals(AppUpdate.Available(releaseB), manager.state.value)
                catalogState.value = readyCatalog(releaseA)
                assertEquals(AppUpdate.Available(releaseA), manager.state.value)

                manager.download()
                assertEquals(1, calls)
                assertTrue(manager.state.value is AppUpdate.Downloading)

                staleProgress!!.invoke(1L, 99L)
                assertEquals(AppUpdate.Downloading(0L, releaseA.sizeBytes), manager.state.value)

                drainOld.complete(Unit)
                val ready = manager.state.value as AppUpdate.Ready
                assertEquals(2, calls)
                assertTrue(payloadA.contentEquals(ready.file.readBytes()))
                assertEquals(listOf(ready.file.name), cacheDir.listFiles()!!.map { it.name })
                assertTrue(seen.filterIsInstance<AppUpdate.Downloading>().none { it.done == 1L })
                assertTrue(seen.none { it is AppUpdate.Failed })
            } finally {
                drainOld.complete(Unit)
                managerScope.cancel()
            }
        }
    }

    @Test
    fun concurrentProgressCallbackNeverWritesDownloadingAfterCancel() = runBlocking {
        withTimeout(15_000L) {
            val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val update = release(versionCode = 32L)
            val catalogState = MutableStateFlow<CatalogState>(readyCatalog(update))
            val cacheDir = temporaryFolder.newFolder("update-concurrent-progress-cancel")
            val startedRef = AtomicReference(CompletableDeferred<Unit>())
            val holdRef = AtomicReference(CompletableDeferred<Unit>())
            val progressRef = AtomicReference<((Long, Long) -> Unit)?>(null)

            val manager = AppUpdateManager(
                updateCacheDir = cacheDir,
                scope = managerScope,
                catalogState = catalogState,
                sites = sites,
                currentVersionCode = 10L,
                dispatcher = Dispatchers.IO,
                fetch = { _, _, _, onProgress ->
                    val roundStarted = startedRef.get()
                    val roundHold = holdRef.get()
                    progressRef.set(onProgress)
                    roundStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { roundHold.await() }
                    }
                },
                canInstallPackages = { true },
                openInstallSettings = {},
                launchPackageInstaller = { true },
            )

            try {
                repeat(200) { round ->
                    val roundStarted = CompletableDeferred<Unit>()
                    val roundHold = CompletableDeferred<Unit>()
                    startedRef.set(roundStarted)
                    holdRef.set(roundHold)
                    progressRef.set(null)

                    manager.download()
                    roundStarted.await()
                    val onProgress = progressRef.get()!!

                    val barrier = CyclicBarrier(2)
                    val stopEmitting = AtomicBoolean(false)
                    val afterCancel = AtomicBoolean(false)
                    val postCancelDone = CountDownLatch(1)
                    val seq = AtomicLong(1L)

                    val emitter = thread(name = "progress-race-$round") {
                        barrier.await(5L, TimeUnit.SECONDS)
                        while (!stopEmitting.get()) {
                            onProgress(seq.getAndIncrement(), 1000L)
                            if (afterCancel.get()) {
                                repeat(50) {
                                    onProgress(seq.getAndIncrement(), 1000L)
                                }
                                postCancelDone.countDown()
                                break
                            }
                        }
                        postCancelDone.countDown()
                    }

                    try {
                        barrier.await(5L, TimeUnit.SECONDS)
                        manager.cancel()
                        assertEquals(
                            "round $round cancel must settle to Available",
                            AppUpdate.Available(update),
                            manager.state.value,
                        )
                        afterCancel.set(true)
                        assertTrue(postCancelDone.await(5L, TimeUnit.SECONDS))
                        assertEquals(
                            "round $round late progress must not restore Downloading",
                            AppUpdate.Available(update),
                            manager.state.value,
                        )
                    } finally {
                        stopEmitting.set(true)
                        afterCancel.set(true)
                        roundHold.complete(Unit)
                        emitter.join(5_000L)
                        assertFalse(emitter.isAlive)
                    }
                }
            } finally {
                managerScope.cancel()
            }
        }
    }
}
