package dev.zerotermux.fullbackup.data

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The directories one import works in under a storage root; each root keeps its own beside the data it replaces. */
internal class SwapRoot(
    /** The directory whose children are replaced: the app's data directory or `Android/data/<package>`. */
    val live: Path,
    /** Children that stay as they are: the system rebuilds them or the platform owns them (`lib`, `code_cache`). */
    val keep: Set<String> = emptySet(),
) {
    /** Everything the feature writes under [live]. It sits inside the replaced directory, so it is never replaced itself. */
    val control: Path = live.resolve(CONTROL_NAME)
    val staging: Path = control.resolve("staging")
    val old: Path = control.resolve("old")

    companion object {
        const val CONTROL_NAME = "full-backup"
    }
}

/**
 * Replaces the children of one or two storage roots with their staged copies. The switch runs at
 * the start of the next process, before any store or database is open, because nothing else can
 * replace `shared_prefs` and `databases` that a running process has loaded. It is driven by a
 * journal written only after the staged copy verified: with no journal there is nothing to switch
 * and the original data was never touched; with one the switch rolls forward, step by step, and
 * every step is safe to run again after a kill.
 */
internal class DataSwap(
    private val roots: List<SwapRoot>,
    /** Forces the journal temp file's bytes to storage before the rename commits them; tests inject failures at this step. */
    private val sync: (Path) -> Unit = Companion::syncFile,
    /** Forces the control directory's entries to storage after a journal rename or delete commits them; tests inject failures at this step. */
    private val syncDir: (Path) -> Unit = Companion::syncDirectory,
    /** Every rename the journal and the switch perform; tests inject failures at chosen steps. */
    private val move: (Path, Path) -> Unit = Companion::atomicMove,
) {
    /** Names per root: staged children replace live ones; live children the package lacks are removed. */
    fun writeJournal() {
        val array = JSONArray()
        roots.forEachIndexed { index, root ->
            val staged = childNames(root.staging)
            val removed = childNames(root.live).filter { it !in staged && it !in root.keep && it != SwapRoot.CONTROL_NAME }
            val part = JSONObject()
                .put("root", index)
                .put("replace", JSONArray(staged.toList()))
                .put("remove", JSONArray(removed))
            array.put(part)
        }
        val journal = JSONObject().put("v", 1).put("parts", array)
        val file = roots[0].control.resolve(JOURNAL)
        Files.createDirectories(file.parent)
        val temp = file.resolveSibling("$JOURNAL.tmp")
        writeSynced(temp, journal.toString().toByteArray(Charsets.UTF_8))
        move(temp, file)
        syncDir(roots[0].control)
    }

    fun hasJournal(): Boolean = Files.exists(roots[0].control.resolve(JOURNAL), LinkOption.NOFOLLOW_LINKS)

    /** Ends the journal once the caller has finished what depends on the switch (sealing the secrets again). */
    fun complete() {
        val journal = roots[0].control.resolve(JOURNAL)
        if (Files.deleteIfExists(journal)) syncDir(roots[0].control)
    }

    /**
     * Runs or resumes the switch. A root that [available] reports unreadable keeps its part in the
     * journal for the next start; the rest finish now. Returns whether every part is done; the journal
     * stays until [complete].
     */
    fun run(available: (Int) -> Boolean = { true }): Boolean {
        val file = roots[0].control.resolve(JOURNAL)
        val parts = readParts(file)
        val remaining = JSONArray()
        for (part in parts) {
            val index = part.getInt("root")
            val root = roots.getOrNull(index)
            if (root == null || !available(index)) {
                remaining.put(part)
                continue
            }
            val replace = part.getJSONArray("replace").strings()
            val remove = part.getJSONArray("remove").strings()
            replace.forEach { replaceChild(root, it) }
            remove.forEach { removeChild(root, it) }
        }
        if (remaining.length() == 0) return true
        val rewritten = JSONObject().put("v", 1).put("parts", remaining)
        val temp = file.resolveSibling("$JOURNAL.tmp")
        writeSynced(temp, rewritten.toString().toByteArray(Charsets.UTF_8))
        move(temp, file)
        syncDir(roots[0].control)
        return false
    }

    /**
     * The journal's parts, each checked against every field the switch reads. JSON that is
     * valid but misses one — a torn rewrite, a hand edit — fails here as an [IOException]
     * before any child moves, and the file itself stays for the next start.
     */
    private fun readParts(file: Path): List<JSONObject> {
        val array = try {
            JSONObject(String(Files.readAllBytes(file), Charsets.UTF_8)).getJSONArray("parts")
        } catch (e: JSONException) {
            throw IOException("the switch journal is not readable", e)
        }
        return try {
            (0 until array.length()).map { i ->
                val part = array.getJSONObject(i)
                part.getInt("root")
                part.getJSONArray("replace").strings()
                part.getJSONArray("remove").strings()
                part
            }
        } catch (e: JSONException) {
            throw IOException("the switch journal is not readable", e)
        }
    }

    /**
     * The journal's bytes must reach storage before the rename commits them: a rename can
     * outlive the process while the file's data is still only in memory, and the next start
     * then finds a journal that exists but reads as empty. A failed sync propagates before
     * [move] runs, leaving the previous journal — or its absence — exactly as it was.
     */
    private fun writeSynced(temp: Path, bytes: ByteArray) {
        Files.write(temp, bytes)
        sync(temp)
    }

    /**
     * One child. States after a kill: both present (not started), only staged (the old one is
     * already aside), neither (done). Each branch moves forward without needing the earlier ones.
     */
    private fun replaceChild(root: SwapRoot, name: String) {
        val live = root.live.resolve(name)
        val staged = root.staging.resolve(name)
        val old = root.old.resolve(name)
        if (!exists(staged)) return
        if (exists(live)) {
            Files.createDirectories(old.parent)
            if (exists(old)) throw IOException("an earlier switch left $old behind")
            move(live, old)
        }
        move(staged, live)
    }

    private fun removeChild(root: SwapRoot, name: String) {
        val live = root.live.resolve(name)
        if (!exists(live)) return
        val old = root.old.resolve(name)
        Files.createDirectories(old.parent)
        move(live, old)
    }

    private fun childNames(dir: Path): Set<String> =
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            dir.toFile().list()?.toSortedSet() ?: throw IOException("cannot list $dir")
        } else {
            emptySet()
        }

    private fun exists(path: Path) = Files.exists(path, LinkOption.NOFOLLOW_LINKS)

    private fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }

    companion object {
        const val JOURNAL = "journal.json"

        internal fun atomicMove(from: Path, to: Path) {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                throw IOException("$from and $to are on different file systems", e)
            }
        }

        /** Forces [path]'s content and metadata to storage; the journal and the handed-off secrets rely on it before their commit points. */
        internal fun syncFile(path: Path) {
            FileChannel.open(path, StandardOpenOption.WRITE).use { it.force(true) }
        }

        /**
         * fsyncs the directory holding the journal so the rename or delete inside it survives
         * a hard stop the way the file's synced bytes do: a directory entry is a separate write
         * from the file's data. This is the JVM/Linux form the unit tests run; the app passes
         * the `Os.fsync` form on Android.
         */
        internal fun syncDirectory(path: Path) {
            FileChannel.open(path, StandardOpenOption.READ).use { it.force(true) }
        }

        /** Staging and old directories are the feature's own; they go after the switch or after a failed import. */
        fun scratch(root: SwapRoot): List<Path> = listOf(root.staging, root.old)
    }
}
