package dev.zerotermux.access

/**
 * The pairing code the phone shows while its pairing dialog is open: six digits the browser
 * types in, and when the code stops working (epoch millis).
 */
internal data class PairingCode(val code: String, val expiresAt: Long)
