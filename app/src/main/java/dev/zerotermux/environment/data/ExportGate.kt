package dev.zerotermux.environment.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Environment ids whose backup export is running. A session or plugin script
 * launch for one of them would write into the tree tar is reading — for chroot
 * it would also mount the rootfs mid-pack and leak the mounted content into
 * the package — so every launch path — terminal start, session attach, plugin
 * script — refuses while the id is registered. The exporter registers the id
 * for its whole run, plan through pack, and removes it in a finally; every
 * exportable runtime registers, so a hit always means a pack is in flight.
 * An export and a clone pack can hold the same id at once, so holds are
 * counted: the first finisher must not release the other's hold.
 */
internal object ExportGate {
    private val holds = HashMap<Long, Int>()
    private val ids = MutableStateFlow<Set<Long>>(emptySet())

    /** The environments being packed right now; the program host stops and holds their programs. */
    val exportingIds: StateFlow<Set<Long>> = ids.asStateFlow()

    @Synchronized
    fun begin(id: Long) {
        val count = (holds[id] ?: 0) + 1
        holds[id] = count
        if (count == 1) ids.value = ids.value + id
    }

    @Synchronized
    fun end(id: Long) {
        val count = holds[id] ?: return
        if (count > 1) {
            holds[id] = count - 1
        } else {
            holds.remove(id)
            ids.value = ids.value - id
        }
    }

    fun exporting(id: Long): Boolean = id in ids.value

    private val exclusiveHolds = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * True while a full data package is written or restored. It reads and then replaces the whole
     * data directory, so no environment may be created, removed, installed or repaired meanwhile,
     * whoever asks: a person, an MCP client, remote access or a plugin.
     */
    val exclusive: Boolean get() = exclusiveHolds.get() > 0

    fun beginExclusive() {
        exclusiveHolds.incrementAndGet()
    }

    fun endExclusive() {
        exclusiveHolds.decrementAndGet()
    }

    /** Refuses a structural change to the environment list while [exclusive]. */
    fun requireIdle() {
        check(!exclusive) { "a full data package is being written or restored" }
    }
}
