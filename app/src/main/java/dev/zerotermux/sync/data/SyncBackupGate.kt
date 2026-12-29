package dev.zerotermux.sync.data

import kotlinx.coroutines.sync.Mutex

/**
 * Keeps an automatic sync and a full data package export or import from overlapping. The
 * package reads the whole data directory and the import then replaces it, while an
 * automatic run writes the sync baseline and the run bookkeeping under the same root —
 * overlapping them could capture a half-written file or lose a write to the swapped-out
 * tree.
 *
 * The backup side [holdForBackup] waits out an automatic run already in flight — it never
 * waits on a person, so the wait ends with the run — and then keeps [tryAutoSync] callers
 * out until [releaseBackup]. An import that commits never calls [releaseBackup]: the
 * process is ending and the protection lasts until it does. The automatic side never
 * queues: a held gate skips the check, and the next return to the foreground asks again,
 * so nothing is lost by passing it by.
 */
internal object SyncBackupGate {
    private val mutex = Mutex()

    /** Runs [block] only while no backup holds the gate; a held gate skips the check. */
    suspend fun tryAutoSync(block: suspend () -> Unit) {
        if (!mutex.tryLock()) return
        try {
            block()
        } finally {
            mutex.unlock()
        }
    }

    /** Suspends until any in-flight automatic sync finishes, then holds the gate. */
    suspend fun holdForBackup() {
        mutex.lock()
    }

    /** Releases a [holdForBackup]; pairing is the caller's try/finally, like ExportGate's. */
    fun releaseBackup() {
        mutex.unlock()
    }
}
