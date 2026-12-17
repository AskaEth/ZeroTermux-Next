package dev.zerotermux.plugins.data

import dev.zerotermux.download.DownloadRequest
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.NetworkState
import dev.zerotermux.download.data.fetchDownload
import dev.zerotermux.download.data.resolveDownloadTarget
import dev.zerotermux.plugins.PluginDownloadFailure
import dev.zerotermux.plugins.PluginDownloadState
import dev.zerotermux.plugins.PluginPackageRequest
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Downloads the `.ztplugin` packages catalog entries point at (doc/runtime.md, Download site
 * and catalog). A finished download waits in [PluginDownloadState.Ready] for the install
 * confirm page; a failure keeps its kind so the page can say what went wrong. Cancelling
 * keeps the partial file, so starting the same plugin again resumes where it stopped.
 */
internal class PluginPackageDownloads(
    private val downloadDir: File,
    private val scope: CoroutineScope,
    private val sites: List<DownloadSite>,
    private val networkState: StateFlow<NetworkState>?,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    fetch: (suspend (List<DownloadSite>, DownloadRequest, File, (Long, Long) -> Unit) -> DownloadResult)? = null,
) {
    private val fetch = fetch ?: { siteList, request, target, onProgress ->
        fetchDownload(siteList, request, target, networkState, onProgress)
    }

    private val _states = MutableStateFlow<Map<String, PluginDownloadState>>(emptyMap())
    val states: StateFlow<Map<String, PluginDownloadState>> = _states
    private val jobs = ConcurrentHashMap<String, Job>()

    /** Starts the download unless this plugin already has one running or waiting for confirm. */
    fun start(request: PluginPackageRequest) {
        val id = request.pluginId
        val current = _states.value[id]
        if (current is PluginDownloadState.Downloading || current is PluginDownloadState.Ready) return
        jobs.remove(id)?.cancel()
        val (siteList, path) = resolveDownloadTarget(request.url, sites)
            ?: return fail(id, PluginDownloadFailure.Unreachable)
        if (siteList.isEmpty()) return fail(id, PluginDownloadFailure.Unreachable)
        downloadDir.mkdirs()
        val target = File(downloadDir, "$id.ztplugin")
        _states.update { it + (id to PluginDownloadState.Downloading(0, request.size)) }
        val job = scope.launch(dispatcher) {
            val download = DownloadRequest(path, request.sha256, request.size, request.chunks)
            // The downloader holds without a network; the page says so instead of sitting at 0 B.
            val networkWatch = networkState?.let { network ->
                launch { network.collect { reportNetwork(id, waiting = !it.available) } }
            }
            val result = try {
                fetch(siteList, download, target) { done, total -> report(id, done, total) }
            } catch (e: CancellationException) {
                _states.update { it - id }
                jobs.remove(id)
                throw e
            } finally {
                networkWatch?.cancel()
            }
            jobs.remove(id)
            _states.update { states ->
                when (result) {
                    is DownloadResult.Success ->
                        states + (id to PluginDownloadState.Ready(result.file, request.installScope))
                    is DownloadResult.Cancelled -> states - id
                    is DownloadResult.ChecksumMismatch ->
                        states + (id to PluginDownloadState.Failed(PluginDownloadFailure.Verify))
                    is DownloadResult.InsufficientSpace ->
                        states + (id to PluginDownloadState.Failed(PluginDownloadFailure.Space))
                    is DownloadResult.NoProgress ->
                        states + (id to PluginDownloadState.Failed(PluginDownloadFailure.NoProgress))
                    is DownloadResult.IoError ->
                        states + (id to PluginDownloadState.Failed(PluginDownloadFailure.Failed))
                }
            }
        }
        jobs[id] = job
    }

    /**
     * Stops the running download; its partial file stays for a later resume. The slot is
     * freed here too: a coroutine cancelled before its first dispatch never runs the body,
     * so the in-body cleanup cannot be relied on.
     */
    fun cancel(pluginId: String) {
        jobs.remove(pluginId)?.cancel()
        _states.update { states ->
            if (states[pluginId] is PluginDownloadState.Downloading) states - pluginId else states
        }
    }

    /** Drops the state once the confirm page took the file or the failure was dismissed. */
    fun consume(pluginId: String) {
        jobs.remove(pluginId)?.cancel()
        _states.update { it - pluginId }
    }

    /**
     * Downloads [request] for a caller that awaits the outcome — the dependency installs a
     * confirmed `.ztplugin` import runs go through this rather than [start], whose
     * [PluginDownloadState.Ready] hand-off belongs to the confirm page and must never see
     * these packages. The file lands under `deps/` so it cannot collide with a market
     * download of the same plugin, and its partial download still resumes on a later
     * attempt. The result is the same [PluginDownloadState] [start] would publish, with
     * [PluginDownloadState.Ready.installScope] unused; [onProgress] reports bytes like the
     * Downloading state does. A [DownloadResult.Cancelled] maps to
     * [PluginDownloadFailure.Failed]: the dependency pass has no cancel channel of its
     * own, so a stopped fetch is just a failed one.
     */
    suspend fun download(
        request: PluginPackageRequest,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): PluginDownloadState {
        val (siteList, path) = resolveDownloadTarget(request.url, sites)
            ?: return PluginDownloadState.Failed(PluginDownloadFailure.Unreachable)
        if (siteList.isEmpty()) return PluginDownloadState.Failed(PluginDownloadFailure.Unreachable)
        val depsDir = File(downloadDir, DEPS_DIR)
        depsDir.mkdirs()
        val target = File(depsDir, "${request.pluginId}.ztplugin")
        val download = DownloadRequest(path, request.sha256, request.size, request.chunks)
        val result = withContext(dispatcher) { fetch(siteList, download, target, onProgress) }
        return when (result) {
            is DownloadResult.Success ->
                PluginDownloadState.Ready(result.file, request.installScope)
            is DownloadResult.Cancelled -> PluginDownloadState.Failed(PluginDownloadFailure.Failed)
            is DownloadResult.ChecksumMismatch ->
                PluginDownloadState.Failed(PluginDownloadFailure.Verify)
            is DownloadResult.InsufficientSpace ->
                PluginDownloadState.Failed(PluginDownloadFailure.Space)
            is DownloadResult.NoProgress ->
                PluginDownloadState.Failed(PluginDownloadFailure.NoProgress)
            is DownloadResult.IoError -> PluginDownloadState.Failed(PluginDownloadFailure.Failed)
        }
    }

    private fun fail(pluginId: String, kind: PluginDownloadFailure) {
        _states.update { it + (pluginId to PluginDownloadState.Failed(kind)) }
    }

    private fun reportNetwork(pluginId: String, waiting: Boolean) {
        _states.update { states ->
            val current = states[pluginId] as? PluginDownloadState.Downloading ?: return@update states
            states + (pluginId to current.copy(waitingForNetwork = waiting))
        }
    }

    private fun report(pluginId: String, downloaded: Long, total: Long) {
        _states.update { states ->
            val current = states[pluginId] as? PluginDownloadState.Downloading ?: return@update states
            states + (pluginId to current.copy(downloadedBytes = downloaded, totalBytes = total))
        }
    }

    private companion object {
        /** Subdirectory [download] writes dependency packages into, apart from market downloads. */
        const val DEPS_DIR = "deps"
    }
}
