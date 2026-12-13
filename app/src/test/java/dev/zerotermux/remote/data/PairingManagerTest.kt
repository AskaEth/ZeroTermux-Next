package dev.zerotermux.remote.data

import dev.zerotermux.access.data.AccessSealer
import dev.zerotermux.access.data.RemoteAccessStore
import dev.zerotermux.remote.PairingResult
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingManagerTest {

    private class MemoryStorage : KeyValueStorage {
        val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    private class ReversingSealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.reversedArray()
        override fun open(sealed: ByteArray): ByteArray = sealed.reversedArray()
    }

    private var now = 1_000_000L
    private val store = RemoteAccessStore(MemoryStorage(), AccessSealer(ReversingSealer()))
    private val pairing = PairingManager(store, now = { now }, random = SecureRandom())

    private fun startOffer() = pairing.start()

    @Test
    fun issuesSixDigitCodeValidForFiveMinutes() {
        val offer = startOffer()
        assertTrue(offer.code.matches(Regex("\\d{6}")))
        assertEquals(now + 5 * 60 * 1000, offer.expiresAt)
        assertEquals(offer, pairing.current())
    }

    @Test
    fun correctCodePairsBrowserOnce() {
        val offer = startOffer()
        val result = pairing.submit(offer.code, "Mozilla/5.0 (Linux; Android 14) Chrome/120.0")
        val paired = result as PairingResult.Paired
        assertTrue(paired.credential.isNotBlank())
        assertEquals("Chrome on Android", paired.browser.displayName)
        // The credential authenticates and only its digest is stored.
        assertNotNull(store.pairedBrowserForCredential(paired.credential))
        assertFalse(
            store.config.value.pairedBrowsers.single().credentialDigest
                .contains(paired.credential),
        )
        // The code is consumed: a second submission finds nothing.
        assertEquals(PairingResult.Unavailable, pairing.submit(offer.code, null))
        assertNull(pairing.current())
    }

    @Test
    fun newCodeVoidsTheOldOne() {
        val first = startOffer()
        var second = startOffer()
        while (second.code == first.code) second = startOffer()
        assertEquals(PairingResult.Unavailable, pairing.submit(first.code, null))
        assertTrue(pairing.submit(second.code, null) is PairingResult.Paired)
    }

    @Test
    fun wrongCodesCountDownAndLock() {
        val offer = startOffer()
        val wrong = if (offer.code == "000000") "111111" else "000000"
        repeat(4) { attempt ->
            val result = pairing.submit(wrong, null) as PairingResult.WrongCode
            assertEquals(4 - attempt, result.attemptsLeft)
        }
        // The fifth wrong submission retires the offer.
        val fifth = pairing.submit(wrong, null) as PairingResult.WrongCode
        assertEquals(0, fifth.attemptsLeft)
        assertEquals(PairingResult.Unavailable, pairing.submit(offer.code, null))
        assertNull(pairing.current())
    }

    @Test
    fun expiredCodeReportsExpired() {
        val offer = startOffer()
        now += 5 * 60 * 1000 + 1
        assertNull(pairing.current())
        assertEquals(PairingResult.Expired, pairing.submit(offer.code, null))
    }

    @Test
    fun cancelRetiresTheCode() {
        startOffer()
        pairing.cancel()
        assertNull(pairing.current())
        assertEquals(PairingResult.Unavailable, pairing.submit("123456", null))
    }

    @Test
    fun unknownUserAgentGetsGenericName() {
        val offer = startOffer()
        val paired = pairing.submit(offer.code, "curl/8.0") as PairingResult.Paired
        assertEquals("Browser", paired.browser.displayName)
    }
}
