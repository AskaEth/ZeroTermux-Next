package dev.zerotermux.server.data

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Process-local tickets for completed backups in a dedicated private directory. */
internal class McpBackupStaging(
    val directory: File,
    private val scope: CoroutineScope,
    private val lifetimeMs: Long = TimeUnit.MINUTES.toMillis(30),
    private val now: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
) {
    internal class Entry(
        val token: String,
        val file: File,
        val fileName: String,
        val expiresAt: Long,
    ) {
        var reserved = false
        var reading = false
        var expiration: Job? = null
    }

    private val entries = mutableMapOf<String, Entry>()
    private val startup = scope.async(Dispatchers.IO) {
        val path = directory.toPath()
        Files.createDirectories(path)
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) throw IOException("Invalid backup directory")
        Files.newDirectoryStream(path).use { files ->
            // Process-local tickets disappear on restart, including those for complete backups.
            for (file in files) Files.deleteIfExists(file)
        }
    }

    suspend fun createFile(): File {
        startup.await()
        return Files.createTempFile(directory.toPath(), "backup-", ".tmp").toFile()
    }

    @Synchronized
    fun publish(file: File, fileName: String): Entry {
        val entry = Entry(UUID.randomUUID().toString(), file, fileName, now() + lifetimeMs)
        entries[entry.token] = entry
        entry.expiration = scope.launch(Dispatchers.IO) {
            delay((entry.expiresAt - now()).coerceAtLeast(0))
            expire(entry)
        }
        return entry
    }

    @Synchronized
    fun reserve(token: String, deferReading: Boolean = false): Entry? {
        val entry = entries[token] ?: return null
        if (entry.reserved) return null
        if (now() >= entry.expiresAt) {
            expire(entry)
            return null
        }
        entry.reserved = true
        entry.reading = !deferReading
        return entry
    }

    @Synchronized
    fun beginReading(entry: Entry): Boolean {
        if (entries[entry.token] !== entry || !entry.reserved || entry.reading) return false
        if (now() >= entry.expiresAt) {
            remove(entry)
            return false
        }
        entry.reading = true
        return true
    }

    @Synchronized
    fun finish(entry: Entry, consumed: Boolean) {
        if (entries[entry.token] !== entry) return
        entry.reserved = false
        entry.reading = false
        if (consumed || now() >= entry.expiresAt) remove(entry)
    }

    @Synchronized
    private fun expire(entry: Entry) {
        if (!entry.reading && entries[entry.token] === entry) remove(entry)
    }

    private fun remove(entry: Entry) {
        entries.remove(entry.token)
        entry.expiration?.cancel()
        try {
            Files.deleteIfExists(entry.file.toPath())
        } catch (e: IOException) {
            // A failed unlink cannot make a consumed ticket usable again. Startup retries it.
            Logger.getLogger("McpBackupStaging").warning("Backup cleanup failed (${e.javaClass.simpleName})")
        }
    }
}
