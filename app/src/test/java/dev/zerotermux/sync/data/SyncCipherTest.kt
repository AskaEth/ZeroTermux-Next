package dev.zerotermux.sync.data

import dev.zerotermux.sync.SyncFailure
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test

/**
 * The `keys.ztenc` envelope: passphrase sealing round-trips, a wrong passphrase and a tampered
 * file fail identically, and a malformed envelope is a format failure rather than a passphrase one.
 */
class SyncCipherTest {

    @Test
    fun `seal then open returns the plaintext`() {
        val plain = "private-key-material".toByteArray()
        val sealed = SyncCipher.seal(plain, PASSPHRASE)
        assertArrayEquals(plain, SyncCipher.open(sealed, PASSPHRASE))
    }

    @Test
    fun `sealing twice produces different envelopes`() {
        val plain = "same".toByteArray()
        assertFalse(
            SyncCipher.seal(plain, PASSPHRASE).contentEquals(
                SyncCipher.seal(plain, PASSPHRASE),
            ),
        )
    }

    @Test
    fun `a wrong passphrase fails as Passphrase`() {
        val sealed = SyncCipher.seal("data".toByteArray(), PASSPHRASE)
        assertFailure(SyncFailure.Passphrase) { SyncCipher.open(sealed, "wrong") }
    }

    @Test
    fun `a tampered ciphertext fails as Passphrase`() {
        val sealed = SyncCipher.seal("data".toByteArray(), PASSPHRASE)
        val text = String(sealed, Charsets.UTF_8)
        // Flip a character inside the base64 data field; the envelope stays valid JSON.
        val marker = "\"data\":\""
        val start = text.indexOf(marker) + marker.length
        val tampered = text.substring(0, start) +
            (if (text[start] == 'A') 'B' else 'A') +
            text.substring(start + 1)
        assertFailure(SyncFailure.Passphrase) {
            SyncCipher.open(tampered.toByteArray(), PASSPHRASE)
        }
    }

    @Test
    fun `non-JSON input is a format failure`() {
        assertFailure(SyncFailure.Format) {
            SyncCipher.open("garbage".toByteArray(), PASSPHRASE)
        }
    }

    @Test
    fun `an unknown format or schema is a format failure`() {
        val wrongFormat = """{"format":"other","schema":1,"kdf":"PBKDF2-HMAC-SHA256",""" +
            """"iterations":1,"salt":"","iv":"","data":""}"""
        assertFailure(SyncFailure.Format) {
            SyncCipher.open(wrongFormat.toByteArray(), PASSPHRASE)
        }
    }

    @Test
    fun `an absurd iteration count is refused before deriving`() {
        val sealed = String(SyncCipher.seal("x".toByteArray(), PASSPHRASE), Charsets.UTF_8)
            .replace("\"iterations\":210000", "\"iterations\":99999999")
        assertFailure(SyncFailure.Format) { SyncCipher.open(sealed.toByteArray(), PASSPHRASE) }
    }


    private fun assertFailure(kind: SyncFailure, block: () -> Unit) {
        try {
            block()
            fail("expected a SyncException with $kind")
        } catch (e: SyncException) {
            assertEquals(kind, e.failure)
        }
    }

    private companion object {
        const val PASSPHRASE = "correct horse battery staple"
    }
}
