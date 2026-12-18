package dev.zerotermux.update.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import dev.zerotermux.BuildConfig
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.data.CatalogRepository
import dev.zerotermux.catalog.data.CatalogStore
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.data.SegmentedDownloader
import dev.zerotermux.download.data.SiteSelector
import dev.zerotermux.download.data.sha256Hex
import dev.zerotermux.update.AppUpdate
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/**
 * On-device end-to-end check for app update discovery, segmented download, checksum verification,
 * and system package installer launch against an ephemeral P-384 keypair and local HTTP server.
 */
internal object AppUpdateCheck {

    fun run(context: Context) {
        val apkSource = File(context.packageCodePath)
        check(apkSource.isFile && apkSource.length() > 0L) {
            "missing base APK at ${apkSource.path}"
        }
        val apkBytes = apkSource.readBytes()
        val apkSha256 = sha256Hex(apkSource)
        val expectedVersionCode = BuildConfig.VERSION_CODE.toLong() + 1L

        val keyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"))
        }.generateKeyPair()
        val publicKeyBase64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)

        val catalogJson = JSONObject()
            .put("schema", 1)
            .put("generatedAt", System.currentTimeMillis() / 1000L)
            .put("items", JSONArray())
            .put(
                "app",
                JSONObject()
                    .put("versionName", "1.0.0-test-update")
                    .put("versionCode", expectedVersionCode)
                    .put("url", "app/update.apk")
                    .put("sizeBytes", apkBytes.size.toLong())
                    .put("sha256", apkSha256)
                    .put("publishedAt", System.currentTimeMillis() / 1000L)
                    .put(
                        "notes",
                        JSONObject()
                            .put("zh", "设备端测试更新")
                            .put("en", "Instrumented update test"),
                    ),
            )
            .toString()
            .toByteArray(Charsets.UTF_8)

        val sigBytes = Signature.getInstance("SHA384withECDSA").run {
            initSign(keyPair.private)
            update(catalogJson)
            sign()
        }
        val sigBase64 = Base64.getEncoder().encodeToString(sigBytes)

        val server = LocalUpdateServer(catalogJson, sigBase64.toByteArray(Charsets.UTF_8), apkBytes)
        val testRoot = File(context.cacheDir, "app-update-instrumented-test").apply {
            deleteRecursively()
            mkdirs()
        }
        val catalogCacheDir = File(testRoot, "catalog-cache")
        val catalogBaselineDir = File(testRoot, "catalog-baseline")
        val updateCacheDir = AppUpdateManager.cacheDir(context).apply {
            deleteRecursively()
            mkdirs()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        try {
            server.start()
            val sites = listOf(DownloadSite("http://127.0.0.1:${server.port}"))
            val repository = CatalogRepository(
                cacheDir = catalogCacheDir,
                baselineDir = catalogBaselineDir,
                scope = scope,
                sites = sites,
                publicKey = publicKeyBase64,
                selector = SiteSelector(
                    allowInsecureHttp = true,
                    maxContentBytes = CatalogStore.MAX_CATALOG_BYTES,
                ),
            )

            var installerLaunched = false
            val downloader = SegmentedDownloader(
                sites = sites,
                allowInsecureHttp = true,
            )
            val manager = AppUpdateManager(
                updateCacheDir = updateCacheDir,
                scope = scope,
                catalogState = repository.state,
                sites = sites,
                currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
                fetch = { _, request, target, onProgress ->
                    val session = downloader.download(request, target)
                    coroutineScope {
                        val collector = launch {
                            session.progress.collect {
                                onProgress(it.downloadedBytes, it.totalBytes)
                            }
                        }
                        try {
                            session.await()
                        } finally {
                            collector.cancel()
                        }
                    }
                },
                canInstallPackages = { context.packageManager.canRequestPackageInstalls() },
                openInstallSettings = {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                },
                launchPackageInstaller = { file ->
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.hostfiles",
                        file,
                    )
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(intent)
                    installerLaunched = true
                    true
                },
            )

            runBlocking {
                withTimeout(30_000L) {
                    val readyCatalog = repository.state.first { it is CatalogState.Ready }
                        as CatalogState.Ready
                    check(readyCatalog.catalog.app?.versionCode == expectedVersionCode) {
                        "expected catalog app versionCode $expectedVersionCode, got ${readyCatalog.catalog.app}"
                    }

                    val available = manager.state.first { it is AppUpdate.Available }
                        as AppUpdate.Available
                    check(available.release.versionCode == expectedVersionCode)

                    manager.download()
                    val settled = manager.state.first {
                        it is AppUpdate.Ready || it is AppUpdate.Failed
                    }
                    check(settled is AppUpdate.Ready) {
                        "download did not reach Ready: $settled"
                    }
                    check(settled.file.isFile && settled.file.length() == apkBytes.size.toLong())
                    check(sha256Hex(settled.file) == apkSha256)

                    // Launch the system installer via FileProvider so the UI appears on emulator.
                    manager.install()
                    check(installerLaunched) {
                        "installer was not launched (check REQUEST_INSTALL_PACKAGES appop)"
                    }
                }
            }
        } finally {
            scope.cancel()
            server.close()
            testRoot.deleteRecursively()
        }
    }
}

private class LocalUpdateServer(
    private val catalogJson: ByteArray,
    private val catalogSig: ByteArray,
    private val apkBytes: ByteArray,
) : AutoCloseable {

    private val running = AtomicBoolean(true)
    private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort

    fun start() {
        thread(isDaemon = true, name = "local-update-server") {
            while (running.get()) {
                val client = try {
                    socket.accept()
                } catch (_: SocketException) {
                    break
                }
                thread(isDaemon = true) {
                    client.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                        val requestLine = reader.readLine() ?: return@use
                        val parts = requestLine.split(' ')
                        if (parts.size < 2) return@use
                        val path = parts[1]
                        var rangeHeader: String? = null
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Range:", ignoreCase = true)) {
                                rangeHeader = line.substringAfter(':').trim()
                            }
                        }
                        val out = s.getOutputStream()
                        when (path) {
                            "/catalog.json" -> writeResponse(out, 200, "OK", "application/json", catalogJson)
                            "/catalog.json.sig" -> writeResponse(out, 200, "OK", "text/plain", catalogSig)
                            "/app/update.apk" -> serveApk(out, rangeHeader)
                            else -> writeResponse(out, 404, "Not Found", "text/plain", ByteArray(0))
                        }
                    }
                }
            }
        }
    }

    private fun serveApk(out: OutputStream, rangeHeader: String?) {
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").split('-')
            val start = spec[0].toIntOrNull() ?: 0
            val end = spec.getOrNull(1)?.toIntOrNull()?.coerceAtMost(apkBytes.lastIndex)
                ?: apkBytes.lastIndex
            val slice = apkBytes.copyOfRange(start, end + 1)
            val headers = buildString {
                append("HTTP/1.1 206 Partial Content\r\n")
                append("Content-Type: application/vnd.android.package-archive\r\n")
                append("Content-Length: ${slice.size}\r\n")
                append("Content-Range: bytes $start-$end/${apkBytes.size}\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(headers.toByteArray(Charsets.US_ASCII))
            out.write(slice)
            out.flush()
        } else {
            writeResponse(out, 200, "OK", "application/vnd.android.package-archive", apkBytes)
        }
    }

    private fun writeResponse(
        out: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
    ) {
        val headers = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    override fun close() {
        running.set(false)
        socket.close()
    }
}
