package dev.zerotermux.app

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.zerotermux.common.deleteTree
import dev.zerotermux.environment.data.ChrootOwnership
import dev.zerotermux.files.data.ProcessSuCommandRunner
import dev.zerotermux.fullbackup.data.DataSwap
import dev.zerotermux.fullbackup.data.SecretsDocumentException
import dev.zerotermux.fullbackup.data.SwapRoot
import dev.zerotermux.fullbackup.data.SwapScratch
import dev.zerotermux.runtime.data.findSuPath
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.ssh.data.AndroidKeyStoreSealer
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking

/**
 * What a full data package import leaves for the next process, and how that process finishes it.
 * The import writes a verified copy into staging and a journal; the switch itself runs here, at
 * the very start of the next process, before any store, preference file or database is open,
 * because nothing else can replace files a running process has already loaded.
 */
internal object FullBackupStartup {
    private const val TAG = "FullBackupStartup"
    private const val SECRETS_FILE = "secrets.sealed"

    /** The Keystore key that carries the plaintext secrets across the restart, so they are never on disk in the clear. */
    private const val HANDOFF_ALIAS = "dev.zerotermux.fullbackup.handoff"
    private const val SU_DELETE_TIMEOUT_MS = 10 * 60 * 1000L

    /** Whether the journal's parts are all switched; set by [switchData], read by [finish]. */
    @Volatile
    private var switched = false

    /** The scratch cleanup [finish] scheduled; [awaitCleanup] joins it before imports reuse the directories. */
    @Volatile
    private var cleanupThread: Thread? = null

    /** Arms once the journal is gone after a completed switch; [consumeCompletedRestore] hands it out once. */
    private val completedRestore = AtomicBoolean(false)

    /**
     * Step one, from `attachBaseContext`, before anything else in the process: with a journal the
     * verified copy replaces the data. Only file moves happen here, because the application
     * context does not exist yet and the Keystore needs it.
     */
    fun switchData(base: Context) {
        val roots = roots(base)
        val swap = DataSwap(roots, syncDir = ::syncDir)
        try {
            if (swap.hasJournal()) {
                val externalReady = roots.size > 1
                switched = swap.run(available = { index -> index == 0 || externalReady })
            }
        } catch (e: IOException) {
            // The data stays as the last step left it and the journal stays, so the next start
            // continues; the app still opens rather than failing before anything can report it.
            Log.w(TAG, "the data switch could not finish", e)
        }
    }

    /**
     * Step two, from `onCreate`: seals the secrets again with this device's keys and ends the
     * journal. With no journal, whatever a killed import left behind is deleted: the data was
     * never touched.
     */
    fun finish(context: Context) {
        val roots = roots(context)
        val control = roots[0].control
        val swap = DataSwap(roots, syncDir = ::syncDir)
        try {
            if (swap.hasJournal()) {
                // The journal stays until the secrets are sealed again, so a failure retries at
                // the next start. The secrets are rebound only when this process finished the
                // switch: rebinding into a half-switched tree would seal them under data the
                // journal is about to replace, and the handoff file must survive for the retry.
                completeRestore(swap, switched) {
                    rebindSecrets(context, control.resolve(SECRETS_FILE).toFile())
                }
            } else {
                Files.deleteIfExists(control.resolve(SECRETS_FILE))
            }
        } catch (e: IOException) {
            Log.w(TAG, "the data switch could not be ended", e)
            return
        }
        if (!swap.hasJournal()) {
            val thread = Thread {
                clearScratch(context, roots)
            }.apply { isDaemon = true; name = "full-backup-cleanup" }
            thread.start()
            cleanupThread = thread
        }
    }

    /**
     * Ends the journal once this process finished the switch and the secrets are sealed again,
     * and only then arms the one-shot announcement [consumeCompletedRestore] hands out. While
     * the switch is still owed, the secrets fail to rebind or the journal cannot be removed it
     * stays for the next start and nothing is announced; a removal failure propagates so the
     * caller's logging and retry handling still see it. Returns whether the journal is gone.
     */
    internal fun completeRestore(swap: DataSwap, switched: Boolean, rebindSecrets: () -> Boolean): Boolean {
        if (!swap.hasJournal() || !switched || !rebindSecrets()) return false
        swap.complete()
        completedRestore.set(true)
        return true
    }

    /**
     * The home page's single claim on a finished restore: true once after [completeRestore]
     * removed the journal, so a recomposition or a second visit does not announce it again.
     * An ordinary start, a journal still owed its switch or secrets and a removal that failed
     * all leave it false.
     */
    internal fun consumeCompletedRestore(): Boolean = completedRestore.getAndSet(false)

    /**
     * Blocks until the scratch cleanup [finish] scheduled has run, so an import cannot
     * recreate staging while the cleanup thread is still deleting it. Returns at once
     * when no cleanup was scheduled. An interrupted wait keeps the interrupt and reports
     * failure: the directories were never proven free, so the import must refuse them.
     */
    fun awaitCleanup(): Boolean {
        val thread = cleanupThread ?: return true
        return try {
            thread.join()
            true
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /**
     * fsyncs the directory holding the journal so the rename or delete inside it survives a
     * hard stop the way the journal's synced bytes do: a directory entry is a separate write
     * from the file's data, and [DataSwap] cannot reach `Os` itself and stay JVM-testable.
     * Every step surfaces as an [IOException] the callers already log and retry on.
     */
    internal fun syncDir(path: Path) {
        val fd = try {
            Os.open(path.toString(), OsConstants.O_RDONLY, 0)
        } catch (e: ErrnoException) {
            throw IOException("cannot open $path for syncing", e)
        }
        var failure: IOException? = null
        try {
            Os.fsync(fd)
        } catch (e: ErrnoException) {
            failure = IOException("cannot sync $path", e)
        }
        try {
            Os.close(fd)
        } catch (e: ErrnoException) {
            if (failure == null) failure = IOException("cannot close $path after syncing", e)
        }
        failure?.let { throw it }
    }

    /** Seals [secrets] with the handoff key for the next process; null when the package carried none. */
    fun handoff(context: Context, secrets: ByteArray?, expected: Boolean) {
        val file = roots(context)[0].control.resolve(SECRETS_FILE)
        Files.createDirectories(file.parent)
        if (!expected || secrets == null) {
            Files.deleteIfExists(file)
            return
        }
        // A keystore failure must surface as an I/O error so the import's failure
        // path still discards the scratch and the handoff file.
        val sealed = try {
            AndroidKeyStoreSealer(HANDOFF_ALIAS).seal(secrets)
        } catch (e: GeneralSecurityException) {
            throw IOException("the secrets cannot be sealed for the restart", e)
        }
        Files.write(file, sealed)
        // The journal written next is the commit point; a hard kill must not leave it
        // standing while these bytes are still only in memory, or the next start cannot
        // reopen them and the switch can never finish.
        DataSwap.syncFile(file)
    }

    fun discardHandoff(context: Context) {
        Files.deleteIfExists(roots(context)[0].control.resolve(SECRETS_FILE))
    }

    private fun rebindSecrets(context: Context, file: File): Boolean {
        if (!file.exists()) return true
        val plain = try {
            AndroidKeyStoreSealer(HANDOFF_ALIAS).open(file.readBytes())
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "the handed-off secrets cannot be opened", e)
            return false
        } catch (e: IllegalArgumentException) {
            // A blob too short to be a sealed secret, e.g. a write the last process did not finish.
            Log.w(TAG, "the handed-off secrets cannot be opened", e)
            return false
        }
        try {
            val result = FullBackupSecrets.rebind(context, plain)
            Log.i(TAG, "secrets sealed again: ${result.rebound} placed, ${result.missing} missing, ${result.changed} changed")
        } catch (e: SecretsDocumentException) {
            Log.w(TAG, "the handed-off secrets are not a secrets document", e)
            return false
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "the handed-off secrets cannot be sealed again", e)
            return false
        } finally {
            plain.fill(0)
        }
        if (!file.delete()) Log.w(TAG, "the handed-off secrets file could not be deleted")
        return true
    }

    private fun roots(context: Context): List<SwapRoot> {
        val data = SwapRoot(context.dataDir.toPath(), FullBackupController.DATA_RESERVED)
        val external = context.getExternalFilesDir(null)?.parentFile?.takeIf { it.isDirectory }
            ?.let { SwapRoot(it.toPath(), FullBackupController.EXTERNAL_RESERVED) }
        return listOfNotNull(data, external)
    }

    /**
     * Deletes staging and the replaced data; a root-owned tree plain deletion cannot remove goes
     * to su. Nothing under a root is touched while a mount sits on or below its control directory
     * ([SwapScratch]), and when the mount table cannot be read every root is kept. Returns the
     * scratch paths an import must not reuse: what survived the delete, plus every directory of
     * a root the mount check kept — its state is unverified even where a directory is missing.
     */
    fun clearScratch(context: Context, roots: List<SwapRoot>): List<Path> {
        val mounts = readMounts()
        val clearable = SwapScratch.clearable(roots, mounts)
        clearable.forEach { root ->
            DataSwap.scratch(root).forEach { dir ->
                deleteTree(dir)
                if (Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) deleteWithSu(context, dir.toString())
            }
            root.control.toFile().listFiles { f -> f.name.startsWith("su-") }?.forEach { it.delete() }
        }
        return roots.flatMap { root ->
            DataSwap.scratch(root).filter { dir ->
                root !in clearable || !Files.notExists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            }
        }
    }

    /** The mount table, or null when it cannot be read — cleanup then keeps everything. */
    private fun readMounts(): String? = try {
        File("/proc/mounts").readText()
    } catch (e: IOException) {
        null
    } catch (e: SecurityException) {
        null
    }

    private fun deleteWithSu(context: Context, path: String) {
        val paths = runtimePaths(context).copy(suPath = findSuPath())
        val spec = ChrootOwnership.deleteSpec(paths, path)
        if (spec == null) {
            Log.w(TAG, "root-owned leftovers at $path need su to delete")
            return
        }
        val result = runBlocking { ProcessSuCommandRunner.run(spec, SU_DELETE_TIMEOUT_MS) }
        if (result.exitCode != 0) Log.w(TAG, "su could not delete $path: ${result.stderr.take(300)}")
    }
}
