package dev.zerotermux.access

/**
 * What one persisted access document decoded to when its store loaded it, exposed as a
 * StateFlow so damage is observable instead of reading as "no data". [Damaged] freezes the
 * store's writes until the person clears the stored value and sets it up again: answering
 * damage with an empty value would let the next save overwrite what was actually stored.
 */
internal sealed interface AccessStorageState<out T> {
    /** The document was absent or decoded cleanly; [value] is what the store works with. */
    data class Loaded<T>(val value: T) : AccessStorageState<T>

    /**
     * The document exists but cannot be decoded — malformed JSON, an entry that does not
     * decode, or a sealed secret whose base64 is broken. [reason] says which part failed and
     * is for diagnostics; the interface picks its own copy for the damaged state.
     */
    data class Damaged(val reason: String) : AccessStorageState<Nothing>
}

/**
 * A write reached a store whose stored document is [AccessStorageState.Damaged]. Stores throw
 * it instead of writing so the unreadable bytes stay on disk for diagnosis or a later app
 * version; the interface clears them only through the store's explicit clear method.
 */
internal class AccessStorageDamagedException(document: String, reason: String) :
    Exception("access storage '$document' is damaged: $reason")
