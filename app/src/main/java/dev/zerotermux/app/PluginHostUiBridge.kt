package dev.zerotermux.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import dev.zerotermux.plugins.host.HostCallException
import dev.zerotermux.plugins.host.PickedFile
import dev.zerotermux.plugins.host.PluginHostUi
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Activity-backed implementation of [PluginHostUi]. Attached to [MainActivity] in
 * `onCreate`, tracks `foreground` across `onResume`/`onPause`, and detaches in
 * `onDestroy` while keeping the ActivityResult launchers' references safe.
 */
internal class PluginHostUiBridge : PluginHostUi {

    @Volatile
    override var foreground: Boolean = false

    @Volatile
    private var activity: ComponentActivity? = null

    private var pickLauncher: ActivityResultLauncher<Array<String>>? = null
    private var saveLauncher: ActivityResultLauncher<Intent>? = null
    private var pendingPick: CompletableDeferred<Uri?>? = null
    private var pendingSave: CompletableDeferred<Uri?>? = null
    private val pickerMutex = Mutex()

    fun attach(host: ComponentActivity) {
        activity = host
        pickLauncher = host.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            pendingPick?.complete(uri)
        }
        saveLauncher = host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
            pendingSave?.complete(uri)
        }
    }

    fun detach() {
        foreground = false
        pendingPick?.complete(null)
        pendingSave?.complete(null)
        pickLauncher = null
        saveLauncher = null
        activity = null
    }

    override suspend fun shareText(text: String, title: String?) {
        val host = requireForegroundActivity()
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            if (!title.isNullOrBlank()) putExtra(Intent.EXTRA_SUBJECT, title)
        }
        withContext(Dispatchers.Main) {
            try {
                host.startActivity(Intent.createChooser(send, title))
            } catch (e: ActivityNotFoundException) {
                throw HostCallException("no app can share text")
            }
        }
    }

    override suspend fun shareFile(file: File, title: String?) {
        val host = requireForegroundActivity()
        val authority = "${host.packageName}.hostfiles"
        val uri = try {
            FileProvider.getUriForFile(host, authority, file)
        } catch (e: IllegalArgumentException) {
            throw HostCallException("file cannot be shared")
        }
        val mime = mimeTypeFor(file.name) ?: "application/octet-stream"
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            if (!title.isNullOrBlank()) putExtra(Intent.EXTRA_SUBJECT, title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        withContext(Dispatchers.Main) {
            try {
                host.startActivity(Intent.createChooser(send, title))
            } catch (e: ActivityNotFoundException) {
                throw HostCallException("no app can share this file")
            }
        }
    }

    override suspend fun open(uri: String): Boolean {
        val host = activity ?: return false
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return withContext(Dispatchers.Main) {
            try {
                host.startActivity(intent)
                true
            } catch (e: ActivityNotFoundException) {
                false
            }
        }
    }

    override suspend fun pickFile(destDir: File): PickedFile? = pickerMutex.withLock {
        val host = requireForegroundActivity()
        val launcher = pickLauncher ?: throw HostCallException("the app is not in the foreground")
        val deferred = CompletableDeferred<Uri?>()
        pendingPick = deferred
        val pickedUri = try {
            withContext(Dispatchers.Main) {
                launcher.launch(arrayOf("*/*"))
            }
            deferred.await()
        } finally {
            pendingPick = null
        } ?: return@withLock null

        return@withLock withContext(Dispatchers.IO) {
            copyIntoPluginData(host, pickedUri, destDir)
        }
    }

    override suspend fun saveFile(
        file: File,
        suggestedName: String?,
        mimeType: String?,
    ): Boolean = pickerMutex.withLock {
        val host = requireForegroundActivity()
        val launcher = saveLauncher ?: throw HostCallException("the app is not in the foreground")
        val deferred = CompletableDeferred<Uri?>()
        pendingSave = deferred
        val targetUri = try {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = mimeType ?: mimeTypeFor(suggestedName ?: file.name) ?: "application/octet-stream"
                putExtra(Intent.EXTRA_TITLE, suggestedName ?: file.name)
            }
            withContext(Dispatchers.Main) {
                launcher.launch(intent)
            }
            deferred.await()
        } finally {
            pendingSave = null
        } ?: return@withLock false

        withContext(Dispatchers.IO) {
            try {
                host.contentResolver.openOutputStream(targetUri)?.use { out ->
                    file.inputStream().use { input -> input.copyTo(out) }
                } ?: throw HostCallException("cannot open destination")
            } catch (e: IOException) {
                throw HostCallException("cannot write destination")
            }
        }
        true
    }

    private fun requireForegroundActivity(): ComponentActivity {
        val host = activity
        if (!foreground || host == null) {
            throw HostCallException("the app is not in the foreground")
        }
        return host
    }

    private fun copyIntoPluginData(
        host: ComponentActivity,
        uri: Uri,
        destDir: File,
    ): PickedFile {
        if (!destDir.isDirectory && !destDir.mkdirs()) {
            throw HostCallException("cannot access plugin data directory")
        }
        var displayName: String? = null
        host.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) displayName = cursor.getString(idx)
            }
        }
        val mime = host.contentResolver.getType(uri)
        val safeBase = sanitizeSegment(displayName ?: "picked-file")
        val destFile = uniqueDestFile(destDir, safeBase)
        try {
            host.contentResolver.openInputStream(uri)?.use { input ->
                destFile.outputStream().use { out -> input.copyTo(out) }
            } ?: throw HostCallException("cannot read picked file")
        } catch (e: IOException) {
            destFile.delete()
            throw HostCallException("cannot read picked file")
        }
        return PickedFile(
            storedName = destFile.name,
            displayName = displayName,
            mimeType = mime,
            sizeBytes = destFile.length(),
        )
    }

    private fun sanitizeSegment(raw: String): String {
        val cleaned = raw.replace('/', '_').replace('\\', '_').trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
            "picked-${UUID.randomUUID().toString().take(8)}"
        } else {
            cleaned
        }
    }

    private fun uniqueDestFile(dir: File, baseName: String): File {
        val candidate = File(dir, baseName)
        if (!candidate.exists()) return candidate
        val dot = baseName.lastIndexOf('.')
        val stem = if (dot > 0) baseName.substring(0, dot) else baseName
        val ext = if (dot > 0) baseName.substring(dot) else ""
        return File(dir, "$stem-${UUID.randomUUID().toString().take(8)}$ext")
    }

    private fun mimeTypeFor(name: String): String? {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return null
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    }
}
