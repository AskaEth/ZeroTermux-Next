package dev.zerotermux.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Copies a picked `.ztplugin` into the app's files directory so the store can read it as a
 * plain File. cacheDir is off limits — installd may purge its contents at any time, and the
 * confirm page can sit on the copy for a while. The document grant only lives as long as
 * the activity, so the copy must happen now.
 */
internal suspend fun copyPluginPackage(context: Context, uri: Uri): File? = withContext(Dispatchers.IO) {
    try {
        val dir = File(context.filesDir, "plugin-import").apply { mkdirs() }
        // Copies from interrupted imports are swept once they are too old to still be in use.
        val staleBefore = System.currentTimeMillis() - STALE_IMPORT_MS
        dir.listFiles()?.forEach { if (it.lastModified() < staleBefore) it.delete() }
        // Keep the picked name readable but strip anything that is not a plain file name.
        val name = (uri.lastPathSegment?.substringAfterLast('/') ?: "plugin")
            .map { if (it.isLetterOrDigit() || it == '.' || it == '-' || it == '_') it else '_' }
            .joinToString("")
            .takeLast(80)
            .ifEmpty { "plugin" }
            .let { if (it.endsWith(".ztplugin")) it else "$it.ztplugin" }
        val file = File(dir, name)
        context.contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { input.copyTo(it) }
        } ?: return@withContext null
        file
    } catch (e: IOException) {
        Log.w(TAG, "could not copy plugin package", e)
        null
    } catch (e: SecurityException) {
        Log.w(TAG, "plugin package URI is not readable", e)
        null
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "invalid plugin package URI", e)
        null
    }
}

private const val TAG = "PluginFiles"

/** How long a copied package may sit unimported before the next import sweeps it. */
private const val STALE_IMPORT_MS = 24L * 60 * 60 * 1000

/**
 * What an external app asks the launcher activity to open: a `.ztplugin` package a file
 * manager hands over through ACTION_VIEW. The manifest's intent filters decide which
 * intents reach the activity, but the activity is exported so explicit intents skip
 * filter matching entirely — [uri] re-checks the essentials before anything is copied.
 */
internal object PluginFileOpen {
    private const val EXTENSION = ".ztplugin"

    /**
     * [data] when [action] is a fresh ACTION_VIEW naming a `.ztplugin` file, else null.
     * The MIME type is not consulted: the extension is the contract, and providers
     * report octet-stream, zip, a wildcard type or nothing for the same package.
     */
    fun uri(action: String?, data: String?, flags: Int): String? {
        // Recents can redeliver an old launch; only a new intent may start an import.
        if (action != Intent.ACTION_VIEW) return null
        if (flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
        val parsed = data?.let {
            try {
                URI(it)
            } catch (_: URISyntaxException) {
                null
            }
        } ?: return null
        val scheme = parsed.scheme?.lowercase() ?: return null
        if (scheme != "content" && scheme != "file") return null
        return if (parsed.path?.endsWith(EXTENSION) == true) data else null
    }

    /** The [Intent] half of [uri]: reads the fields it validates. */
    fun from(intent: Intent): Uri? {
        val data = intent.data ?: return null
        return if (uri(intent.action, data.toString(), intent.flags) != null) data else null
    }
}
