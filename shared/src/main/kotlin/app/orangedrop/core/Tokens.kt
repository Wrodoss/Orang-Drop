package app.orangedrop.core

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Cryptographically secure random values and comparisons used for sessions, join links and PINs. */
object Tokens {
    private val rng = SecureRandom()

    fun randomUrlSafe(bytes: Int): String {
        val buf = ByteArray(bytes)
        rng.nextBytes(buf)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf)
    }

    fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        rng.nextBytes(buf)
        return buf.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    fun randomPin(digits: Int = 6): String {
        require(digits in 4..9) { "PIN length must be 4..9" }
        var max = 1
        repeat(digits) { max *= 10 }
        return rng.nextInt(max).toString().padStart(digits, '0')
    }

    /** Constant-time for equal-length inputs (MessageDigest.isEqual). */
    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }
}
