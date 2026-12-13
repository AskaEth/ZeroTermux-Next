package dev.zerotermux.plugins.host

/**
 * The Android services behind the phone capabilities. Each is a small interface so the
 * data layer stays testable; the `data` package holds the real implementations and
 * tests substitute fakes. Every method may throw [HostCallException] with a sentence
 * for the script (notifications disabled, no vibrator, clipboard refused).
 */

/** Posts notifications on the app's plugin channel; [notify] returns the tag used. */
internal interface HostNotifier {
    /**
     * Posts [title]/[body] under [tag]; posting again with the same tag replaces the
     * earlier notification. Returns the tag the notification was posted under.
     */
    fun notify(title: String, body: String, tag: String): String
}

/** Plain-text clipboard access. */
internal interface HostClipboard {
    /** The clipboard's text, or null when it holds none or cannot be read right now. */
    fun get(): String?

    /** Replaces the clipboard's content with [text]. */
    fun set(text: String)
}

/** Device vibration. */
internal interface HostVibrator {
    /** Vibrates for [ms] milliseconds; the caller has already applied the duration cap. */
    fun vibrate(ms: Long)
}
