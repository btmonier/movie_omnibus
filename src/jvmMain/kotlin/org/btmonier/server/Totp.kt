package org.btmonier.server

import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val STEP_MILLIS = 30_000L
private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

/**
 * Checks the 6-digit codes an authenticator app shows (RFC 6238: SHA-1, a new
 * code every 30 seconds). The code before and after the current one also count,
 * to allow for clocks that disagree a little, and no code is accepted twice.
 */
class Totp(
    private val secret: ByteArray,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private var lastUsedStep = Long.MIN_VALUE

    init {
        require(secret.size >= 16) {
            "AUTH_TOTP_SECRET must be at least 16 bytes (26 base32 characters). Make one with ./gradlew -q setupLogin"
        }
    }

    /** True when [code] is current and unused. Accepting a code uses it up. */
    @Synchronized
    fun accept(code: String): Boolean {
        val digits = code.filterNot { it.isWhitespace() }
        val now = clock() / STEP_MILLIS
        val step = (now - 1..now + 1).firstOrNull { step ->
            step > lastUsedStep && MessageDigest.isEqual(codeAt(step).toByteArray(), digits.toByteArray())
        } ?: return false
        lastUsedStep = step
        return true
    }

    /** The code shown at [timeMillis]. */
    fun codeFor(timeMillis: Long): String = codeAt(timeMillis / STEP_MILLIS)

    private fun codeAt(step: Long): String {
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(secret, "HmacSHA1")) }
        val hash = mac.doFinal(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(step).array())
        val offset = hash.last().toInt() and 0x0F
        val number = ByteBuffer.wrap(hash, offset, Int.SIZE_BYTES).int and Int.MAX_VALUE
        return (number % 1_000_000).toString().padStart(6, '0')
    }
}

/** Base32 without padding, the form authenticator apps take a key in. */
fun encodeBase32(bytes: ByteArray): String = buildString {
    var buffer = 0
    var bits = 0
    for (byte in bytes) {
        buffer = (buffer shl 8) or (byte.toInt() and 0xFF)
        bits += 8
        while (bits >= 5) {
            bits -= 5
            append(BASE32[(buffer shr bits) and 31])
        }
        buffer = buffer and ((1 shl bits) - 1)
    }
    if (bits > 0) append(BASE32[(buffer shl (5 - bits)) and 31])
}

/** Reads base32 in either case, ignoring spaces and padding. */
fun decodeBase32(text: String): ByteArray {
    val out = ArrayList<Byte>()
    var buffer = 0
    var bits = 0
    for (char in text.uppercase().filterNot { it.isWhitespace() || it == '=' }) {
        val value = BASE32.indexOf(char)
        require(value >= 0) { "not a base32 string" }
        buffer = (buffer shl 5) or value
        bits += 5
        if (bits >= 8) {
            bits -= 8
            out.add((buffer shr bits).toByte())
        }
        buffer = buffer and ((1 shl bits) - 1)
    }
    return out.toByteArray()
}
