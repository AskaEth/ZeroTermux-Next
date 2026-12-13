package dev.zerotermux.remote

import dev.zerotermux.access.PairedBrowser

/**
 * The pairing code the phone shows while a browser waits to pair: six digits, valid until
 * [expiresAt] (epoch millis). One code pairs exactly one browser; generating a new one
 * invalidates the previous, and five wrong submissions lock it early.
 */
internal data class PairingOffer(
    val code: String,
    val expiresAt: Long,
)

/**
 * What a pairing submission came back with. [Paired] hands the browser its credential
 * exactly once — the store keeps only the digest — plus the [PairedBrowser] record.
 */
internal sealed interface PairingResult {
    data class Paired(val credential: String, val browser: PairedBrowser) : PairingResult

    /** The code did not match; [attemptsLeft] counts down to the lockout at zero. */
    data class WrongCode(val attemptsLeft: Int) : PairingResult

    /** The code passed its five minutes. */
    data object Expired : PairingResult

    /**
     * No usable code: none was generated, it was already consumed, cancelled, locked by
     * repeated wrong codes, superseded by a newer code, or its expiry was already reported.
     * The browser has to ask the phone for a new one.
     */
    data object Unavailable : PairingResult
}

/**
 * A short display name for the paired-devices list, derived from the browser's User-Agent:
 * the browser family and the operating system, like "Chrome on Android". Recognition is
 * deliberately shallow — an unknown agent becomes "Browser" rather than leaking the raw
 * header into the device list.
 */
internal fun browserDisplayName(userAgent: String?): String {
    val agent = userAgent?.trim().orEmpty()
    if (agent.isEmpty()) return "Browser"
    val browser = when {
        "Edg/" in agent || "EdgiOS/" in agent || "Edge/" in agent -> "Edge"
        "SamsungBrowser/" in agent -> "Samsung Internet"
        "OPR/" in agent || "Opera/" in agent || "OPT/" in agent -> "Opera"
        "Firefox/" in agent || "FxiOS/" in agent -> "Firefox"
        "Chrome/" in agent || "CriOS/" in agent -> "Chrome"
        "Safari/" in agent -> "Safari"
        else -> null
    } ?: return "Browser"
    val os = when {
        "Android" in agent -> "Android"
        "iPhone" in agent || "iPad" in agent || "iPod" in agent -> "iOS"
        "Windows" in agent -> "Windows"
        "Mac OS X" in agent || "Macintosh" in agent -> "macOS"
        "CrOS" in agent -> "ChromeOS"
        "Linux" in agent -> "Linux"
        else -> null
    }
    return if (os == null) browser else "$browser on $os"
}
