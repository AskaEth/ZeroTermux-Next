package dev.zerotermux.update.data

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import dev.zerotermux.BuildConfig
import dev.zerotermux.catalog.AppRelease
import dev.zerotermux.catalog.Catalog
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.common.RepairMode
import dev.zerotermux.common.RepairSession
import dev.zerotermux.download.DownloadRequest
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.NetworkState
import dev.zerotermux.download.data.fetchDownload
import dev.zerotermux.download.data.resolveDownloadTarget
import dev.zerotermux.download.data.sha256Hex
import dev.zerotermux.update.AppUpdate
import dev.zerotermux.update.AppUpdateFailure
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Tracks app updates advertised in the signed catalog, downloads the APK into the app cache
 * directory through the shared segmented downloader, verifies size and SHA-256, and hands the
 * verified package to the system installer (or opens the unknown-app-sources settings page when
 * permission has not been granted yet).
 */
internal class AppUpdateManager(
    private val updateCacheDir: File,
    private val scope: CoroutineScope,
    private val catalogState: StateFlow<CatalogState>,
    private val refreshCatalog: suspend () -> Catalog? = { null },
    private val sites: List<DownloadSite>,
    private val currentVersionCode: Long = BuildConfig.VERSION_CODE.toLong(),
    private val networkState: StateFlow<NetworkState>? = null,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val fetch: suspend (List<DownloadSite>, DownloadRequest, File, (Long, Long) -> Unit) -> DownloadResult =
        { siteList, request, target, onProgress ->
            fetchDownload(siteList, request, target, networkState, onProgress)
        },
    private val canInstallPackages: () -> Boolean,
    private val openInstallSettings: () -> Unit,
    private val launchPackageInstaller: (File) -> Boolean,
    /**
     * Repair mode skips the automatic check: catalog refreshes are not evaluated while a
     * session runs, and the catalog as it stands then is evaluated when the session ends.
     */
    private val repairMode: StateFlow<RepairSession?> = RepairMode.session,
) {
    private val _state = MutableStateFlow<AppUpdate>(AppUpdate.None)
    val state: StateFlow<AppUpdate> = _state

    // Reference identity distinguishes retries and catalog A->B->A switches of the same release.
    private class DownloadAttempt(val release: AppRelease)

    /**
     * Guards [activeDownloadAttempt], [downloadJob], and atomic check-then-publish transitions
     * between download attempts, [cancel], and catalog updates. Never held across suspension
     * points, file IO, or coroutine cancellation.
     */
    private val downloadStateLock = Any()
    private var activeDownloadAttempt: DownloadAttempt? = null

    @Volatile
    private var activeRelease: AppRelease? = null
    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    /**
     * Serializes download attempts: a cancelled fetch can keep draining after its job is
     * cancelled, and the next attempt must not touch the cache files until that cleanup
     * has finished. Waiting on the lock is itself cancellable, so a queued attempt that
     * is cancelled before it starts never touches the files at all.
     */
    private val downloadMutex = Mutex()

    init {
        if (repairMode.value == null) evaluate(catalogState.value)
        scope.launch {
            combine(catalogState, repairMode) { catalog, repair -> catalog.takeIf { repair == null } }
                .collect { catalog -> catalog?.let(::evaluate) }
        }
    }

    /**
     * Re-fetches the catalog and transitions through [AppUpdate.Checking] to [AppUpdate.Available],
     * [AppUpdate.UpToDate], or [AppUpdate.CheckFailed]. Only manual checks emit [AppUpdate.UpToDate]
     * and [AppUpdate.CheckFailed].
     */
    fun checkForUpdate() {
        if (sites.isEmpty()) return
        val current = _state.value
        if (current is AppUpdate.Checking || current is AppUpdate.Downloading || current is AppUpdate.Ready) {
            return
        }
        checkJob?.cancel()
        _state.value = AppUpdate.Checking
        checkJob = scope.launch {
            val fresh = refreshCatalog()
            if (fresh == null) {
                _state.value = AppUpdate.CheckFailed
                return@launch
            }
            val candidate = fresh.app?.takeIf { it.versionCode > currentVersionCode }
            if (candidate == null) {
                activeRelease = null
                clearCacheDir()
                _state.value = AppUpdate.UpToDate
            } else {
                activeRelease = candidate
                clearCacheDir()
                _state.value = AppUpdate.Available(candidate)
            }
        }
    }

    /** Downloads the currently advertised update into [updateCacheDir] and verifies it. */
    fun download() {
        if (sites.isEmpty()) return
        val release = activeRelease ?: return
        val current = _state.value
        if (current is AppUpdate.Checking || current is AppUpdate.Downloading || current is AppUpdate.Ready) return
        val targetInfo = resolveDownloadTarget(release.url, sites)
        if (targetInfo == null || targetInfo.first.isEmpty()) {
            synchronized(downloadStateLock) {
                if (activeRelease == release) {
                    val state = _state.value
                    if (state !is AppUpdate.Checking && state !is AppUpdate.Downloading && state !is AppUpdate.Ready) {
                        _state.value = AppUpdate.Failed(AppUpdateFailure.Unreachable)
                    }
                }
            }
            return
        }
        val (siteList, path) = targetInfo
        val target = apkFileFor(release)
        val attempt = DownloadAttempt(release)
        val previousJob = synchronized(downloadStateLock) {
            if (activeRelease != release) return
            val state = _state.value
            if (state is AppUpdate.Checking || state is AppUpdate.Downloading || state is AppUpdate.Ready) return
            val prev = downloadJob
            downloadJob = null
            activeDownloadAttempt = attempt
            _state.value = AppUpdate.Downloading(0L, release.sizeBytes)
            prev
        }
        previousJob?.cancel()
        val job = scope.launch(dispatcher) {
            runDownloadAttempt(attempt, siteList, path, target)
        }
        // Under synchronous dispatchers, the attempt may already have finished or been cancelled
        // before launch returns; avoid overwriting downloadJob with a stale handle.
        val cancelStaleJob = synchronized(downloadStateLock) {
            if (activeDownloadAttempt === attempt) {
                downloadJob = job
                false
            } else {
                true
            }
        }
        if (cancelStaleJob) {
            job.cancel()
        }
    }

    private suspend fun runDownloadAttempt(
        attempt: DownloadAttempt,
        siteList: List<DownloadSite>,
        path: String,
        target: File,
    ) {
        val release = attempt.release
        val attemptContext = coroutineContext
        try {
            downloadMutex.withLock {
                if (!isAttemptActive(attempt, attemptContext)) return@withLock
                updateCacheDir.mkdirs()
                val request = DownloadRequest(
                    path = path,
                    sha256 = release.sha256,
                    size = release.sizeBytes,
                )
                val result = try {
                    fetch(siteList, request, target) { done, total ->
                        publishProgress(attempt, attemptContext, done, total)
                    }
                } catch (e: CancellationException) {
                    deleteDownloadArtifacts(target)
                    throw e
                }
                if (!isAttemptActive(attempt, attemptContext)) {
                    deleteDownloadArtifacts(target)
                    return@withLock
                }
                val next = when (result) {
                    is DownloadResult.Success -> verifyDownloadedFile(result.file, release)
                    is DownloadResult.Cancelled -> {
                        deleteDownloadArtifacts(target)
                        AppUpdate.Available(release)
                    }
                    is DownloadResult.ChecksumMismatch -> {
                        deleteDownloadArtifacts(target)
                        AppUpdate.Failed(AppUpdateFailure.Verify)
                    }
                    is DownloadResult.InsufficientSpace -> AppUpdate.Failed(AppUpdateFailure.Space)
                    is DownloadResult.NoProgress -> AppUpdate.Failed(AppUpdateFailure.NoProgress)
                    is DownloadResult.IoError -> AppUpdate.Failed(AppUpdateFailure.Failed)
                }
                // Verification suspends; commit atomically against cancel and catalog changes.
                if (!commitDownloadResult(attempt, attemptContext, next)) {
                    deleteDownloadArtifacts(target)
                }
            }
        } finally {
            synchronized(downloadStateLock) {
                if (activeDownloadAttempt === attempt) {
                    activeDownloadAttempt = null
                    downloadJob = null
                }
            }
        }
    }

    private fun isAttemptActive(attempt: DownloadAttempt, context: CoroutineContext): Boolean =
        synchronized(downloadStateLock) {
            context.isActive &&
                activeDownloadAttempt === attempt &&
                activeRelease == attempt.release &&
                _state.value is AppUpdate.Downloading
        }

    private fun publishProgress(
        attempt: DownloadAttempt,
        context: CoroutineContext,
        done: Long,
        total: Long,
    ) {
        synchronized(downloadStateLock) {
            if (!context.isActive || activeDownloadAttempt !== attempt || activeRelease != attempt.release) return
            if (_state.value !is AppUpdate.Downloading) return
            _state.value = AppUpdate.Downloading(done, total)
        }
    }

    private fun commitDownloadResult(
        attempt: DownloadAttempt,
        context: CoroutineContext,
        next: AppUpdate,
    ): Boolean = synchronized(downloadStateLock) {
        if (!context.isActive || activeDownloadAttempt !== attempt || activeRelease != attempt.release) {
            return@synchronized false
        }
        if (_state.value !is AppUpdate.Downloading) {
            return@synchronized false
        }
        activeDownloadAttempt = null
        downloadJob = null
        _state.value = next
        true
    }

    /**
     * Cancels any active download and removes partial or finished files from [updateCacheDir].
     */
    fun cancel() {
        val job: Job?
        val release: AppRelease?
        synchronized(downloadStateLock) {
            job = downloadJob
            downloadJob = null
            activeDownloadAttempt = null
            release = activeRelease
        }
        job?.cancel()
        clearCacheDir()
        synchronized(downloadStateLock) {
            if (activeDownloadAttempt == null && activeRelease == release) {
                _state.value = if (release != null) AppUpdate.Available(release) else AppUpdate.None
            }
        }
    }

    /**
     * Launches the system package installer for a verified update, or opens the system settings
     * page for unknown app sources when install permission is not yet granted.
     */
    fun install() {
        if (sites.isEmpty()) return
        val ready = _state.value as? AppUpdate.Ready ?: return
        if (!ready.file.isFile) {
            val release = activeRelease
            _state.value = if (release != null) AppUpdate.Available(release) else AppUpdate.None
            return
        }
        if (!canInstallPackages()) {
            openInstallSettings()
            return
        }
        if (!launchPackageInstaller(ready.file)) {
            _state.value = AppUpdate.Failed(AppUpdateFailure.Failed)
        }
    }

    private fun evaluate(catalog: CatalogState) {
        if (sites.isEmpty()) {
            val downloadToCancel: Job?
            synchronized(downloadStateLock) {
                activeRelease = null
                activeDownloadAttempt = null
                downloadToCancel = downloadJob
                downloadJob = null
                _state.value = AppUpdate.None
            }
            checkJob?.cancel()
            checkJob = null
            downloadToCancel?.cancel()
            return
        }
        // Let an in-flight manual check finish without intermediate catalog emissions overwriting Checking.
        if (_state.value is AppUpdate.Checking) return
        when (catalog) {
            is CatalogState.Unconfigured -> {
                val downloadToCancel: Job?
                synchronized(downloadStateLock) {
                    if (_state.value is AppUpdate.Checking) return
                    activeRelease = null
                    activeDownloadAttempt = null
                    downloadToCancel = downloadJob
                    downloadJob = null
                }
                checkJob?.cancel()
                checkJob = null
                downloadToCancel?.cancel()
                clearCacheDir()
                synchronized(downloadStateLock) {
                    if (activeDownloadAttempt == null && activeRelease == null && _state.value !is AppUpdate.Checking) {
                        _state.value = AppUpdate.None
                    }
                }
            }
            is CatalogState.Loading, is CatalogState.Unreachable -> {
                // Keep any active download/ready state while a refresh is in flight or offline.
            }
            is CatalogState.Ready -> {
                val candidate = catalog.catalog.app?.takeIf { it.versionCode > currentVersionCode }
                if (candidate == null) {
                    val downloadToCancel: Job?
                    synchronized(downloadStateLock) {
                        if (_state.value is AppUpdate.Checking) return
                        activeRelease = null
                        activeDownloadAttempt = null
                        downloadToCancel = downloadJob
                        downloadJob = null
                    }
                    downloadToCancel?.cancel()
                    clearCacheDir()
                    synchronized(downloadStateLock) {
                        if (activeDownloadAttempt == null && activeRelease == null && _state.value !is AppUpdate.Checking) {
                            _state.value = AppUpdate.None
                        }
                    }
                    return
                }
                val downloadToCancel: Job?
                synchronized(downloadStateLock) {
                    if (_state.value is AppUpdate.Checking) return
                    val previous = activeRelease
                    if (previous == candidate) {
                        val current = _state.value
                        if (current is AppUpdate.Downloading || current is AppUpdate.Ready) return
                    }
                    activeRelease = candidate
                    activeDownloadAttempt = null
                    downloadToCancel = downloadJob
                    downloadJob = null
                }
                downloadToCancel?.cancel()
                clearCacheDir()
                synchronized(downloadStateLock) {
                    if (activeDownloadAttempt == null && activeRelease == candidate && _state.value !is AppUpdate.Checking) {
                        _state.value = AppUpdate.Available(candidate)
                    }
                }
            }
        }
    }

    private suspend fun verifyDownloadedFile(file: File, release: AppRelease): AppUpdate =
        withContext(dispatcher) {
            val valid = try {
                file.isFile &&
                    file.length() == release.sizeBytes &&
                    sha256Hex(file) == release.sha256
            } catch (_: IOException) {
                false
            }
            if (valid) {
                AppUpdate.Ready(file)
            } else {
                deleteDownloadArtifacts(file)
                AppUpdate.Failed(AppUpdateFailure.Verify)
            }
        }

    // Content-keyed so a same-versionCode release with a different digest never shares
    // files; retrying the same release keeps the name so the downloader can resume `.part`.
    private fun apkFileFor(release: AppRelease): File =
        File(updateCacheDir, "zerotermux-update-${release.versionCode}-${release.sha256}.apk")

    private fun deleteDownloadArtifacts(target: File) {
        target.delete()
        File(target.parentFile, "${target.name}.part").delete()
        File(target.parentFile, "${target.name}.part.json").delete()
    }

    private fun clearCacheDir() {
        updateCacheDir.listFiles()?.forEach { it.delete() }
    }

    companion object {
        private const val CACHE_DIR_NAME = "app-update"
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

        fun cacheDir(context: Context): File = File(context.cacheDir, CACHE_DIR_NAME)

        fun create(
            context: Context,
            scope: CoroutineScope,
            catalogState: StateFlow<CatalogState>,
            refreshCatalog: suspend () -> Catalog? = { null },
            sites: List<DownloadSite>,
            networkState: StateFlow<NetworkState>?,
        ): AppUpdateManager {
            val app = context.applicationContext
            return AppUpdateManager(
                updateCacheDir = cacheDir(app),
                scope = scope,
                catalogState = catalogState,
                refreshCatalog = refreshCatalog,
                sites = sites,
                networkState = networkState,
                canInstallPackages = { app.packageManager.canRequestPackageInstalls() },
                openInstallSettings = { openUnknownAppSourcesSettings(app) },
                launchPackageInstaller = { apk -> startApkInstall(app, apk) },
            )
        }

        private fun openUnknownAppSourcesSettings(context: Context) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                // Settings activity unavailable on this device.
            }
        }

        private fun startApkInstall(context: Context, apkFile: File): Boolean {
            val authority = "${context.packageName}.hostfiles"
            val uri = try {
                FileProvider.getUriForFile(context, authority, apkFile)
            } catch (_: IllegalArgumentException) {
                return false
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME_TYPE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            return try {
                context.startActivity(intent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            }
        }
    }
}
