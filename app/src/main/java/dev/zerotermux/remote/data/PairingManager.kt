package dev.zerotermux.remote.data

import dev.zerotermux.access.data.RemoteAccessStore
import dev.zerotermux.remote.PairingOffer
import dev.zerotermux.remote.PairingResult
import dev.zerotermux.remote.browserDisplayName
import java.security.SecureRandom
import java.util.Base64

/**
 * The phone side of browser pairing: [start] issues a six-digit code good for
 * [CODE_TTL_MS], and [submit] trades a correct code for a one-time browser credential.
 * All state is in memory — a process restart simply means the phone shows a fresh code,
 * and nothing about a live code is worth persisting.
 *
 * Rules, mirroring Android wireless debugging: one active code at a time ([start] retires
 * the previous one), a code works once, it dies after [CODE_TTL_MS] or after
 * [MAX_WRONG_ATTEMPTS] wrong submissions, and the issued credential is returned to the
 * browser exactly once while `RemoteAccessStore` keeps only its SHA-256 digest. Codes the
 * manager retires — superseded, consumed, locked out, cancelled or expired — are remembered
 * in [voidedCodes]: presenting one while a new code is live answers [PairingResult.Unavailable]
 * rather than burning an attempt, so a browser retrying an old code cannot lock out the
 * current pairing.
 */
internal class PairingManager(
    private val store: RemoteAccessStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    private var offer: PairingOffer? = null
    private var wrongAttempts = 0
    private val voidedCodes = ArrayDeque<String>()
    private val lock = Any()

    /**
     * Issues a fresh pairing code and retires whatever code was active. The phone's pairing
     * dialog calls this when opened (and again on "regenerate"); the returned offer carries
     * the display code and its expiry for the countdown.
     */
    fun start(): PairingOffer = synchronized(lock) {
        offer?.let { voidCode(it.code) }
        val created = PairingOffer(
            code = "%06d".format(random.nextInt(1_000_000)),
            expiresAt = now() + CODE_TTL_MS,
        )
        offer = created
        wrongAttempts = 0
        created
    }

    /**
     * The active offer while it is still usable — unexpired, unconsumed and unlocked — or
     * null. The dialog polls this for its countdown. An expired offer is hidden here but
     * kept until [submit] reports it as [PairingResult.Expired] or a new [start] replaces it.
     */
    fun current(): PairingOffer? = synchronized(lock) {
        val active = offer ?: return@synchronized null
        if (active.expiresAt <= now()) return@synchronized null
        active
    }

    /** Retires the active code without pairing, e.g. the dialog was dismissed. */
    fun cancel() = synchronized(lock) {
        retire()
    }

    /**
     * Trades [code] for a browser credential. [userAgent] becomes the paired device's
     * display name through [browserDisplayName]. Every non-matching submission that is not
     * a retired code counts toward [MAX_WRONG_ATTEMPTS]; the matching one consumes the code.
     */
    fun submit(code: String, userAgent: String?): PairingResult = synchronized(lock) {
        val active = offer ?: return PairingResult.Unavailable
        if (active.expiresAt <= now()) {
            retire()
            return PairingResult.Expired
        }
        val trimmed = code.trim()
        if (trimmed == active.code) {
            offer = null
            wrongAttempts = 0
            voidCode(active.code)
            val credential = newCredential()
            val browser = store.addPairedBrowser(browserDisplayName(userAgent), credential)
            return PairingResult.Paired(credential, browser)
        }
        if (trimmed in voidedCodes) return PairingResult.Unavailable
        wrongAttempts++
        if (wrongAttempts >= MAX_WRONG_ATTEMPTS) {
            offer = null
            wrongAttempts = 0
            voidCode(active.code)
            return PairingResult.WrongCode(attemptsLeft = 0)
        }
        return PairingResult.WrongCode(attemptsLeft = MAX_WRONG_ATTEMPTS - wrongAttempts)
    }

    /** Drops the live offer and remembers its code so it cannot count as a wrong guess later. */
    private fun retire() {
        offer?.let { voidCode(it.code) }
        offer = null
        wrongAttempts = 0
    }

    private fun voidCode(code: String) {
        voidedCodes.addLast(code)
        while (voidedCodes.size > MAX_VOIDED_CODES) voidedCodes.removeFirst()
    }

    private fun newCredential(): String {
        val bytes = ByteArray(CREDENTIAL_BYTES)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private companion object {
        /** Five minutes, like the wireless-debugging pairing code it mirrors. */
        const val CODE_TTL_MS = 5 * 60 * 1000L

        /** Wrong submissions before the active code is retired. */
        const val MAX_WRONG_ATTEMPTS = 5

        /** Retired codes remembered; pairing is user-paced, so this covers any real session. */
        const val MAX_VOIDED_CODES = 32

        /** 256 bits of randomness, URL-safe base64 without padding (43 characters). */
        const val CREDENTIAL_BYTES = 32
    }
}
