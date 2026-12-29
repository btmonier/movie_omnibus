package org.btmonier.server

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TotpTest {

    private val secret = "12345678901234567890".toByteArray()
    private var now = 1_700_000_010_000L // the start of a 30-second step
    private val totp = Totp(secret) { now }

    /** RFC 6238 appendix B, SHA-1, cut from 8 digits to the last 6. */
    @Test
    fun `matches the published test codes`() {
        val expected = mapOf(
            59L to "287082",
            1111111109L to "081804",
            1111111111L to "050471",
            1234567890L to "005924",
            2000000000L to "279037",
            20000000000L to "353130"
        )
        expected.forEach { (seconds, code) -> assertEquals(code, totp.codeFor(seconds * 1000), "at $seconds") }
    }

    @Test
    fun `accepts one step either side and no further`() {
        for (offset in listOf(-30_000L, 0L, 30_000L)) {
            assertTrue(Totp(secret) { now }.accept(totp.codeFor(now + offset)), "offset $offset")
        }
        for (offset in listOf(-60_000L, 60_000L)) {
            assertFalse(Totp(secret) { now }.accept(totp.codeFor(now + offset)), "offset $offset")
        }
    }

    @Test
    fun `a used code and any older one stop working`() {
        val older = totp.codeFor(now - 30_000)
        val current = totp.codeFor(now)
        assertTrue(totp.accept(current))
        assertFalse(totp.accept(current))
        assertFalse(totp.accept(older))
        now += 30_000
        assertTrue(totp.accept(totp.codeFor(now)))
    }

    @Test
    fun `accepts the space some apps show in the middle`() {
        assertTrue(totp.accept(totp.codeFor(now).chunked(3).joinToString(" ")))
    }

    @Test
    fun `base32 matches the published examples and reads back`() {
        // RFC 4648 section 10
        val examples = mapOf("f" to "MY", "fo" to "MZXQ", "foo" to "MZXW6", "foob" to "MZXW6YQ", "fooba" to "MZXW6YTB", "foobar" to "MZXW6YTBOI")
        examples.forEach { (text, encoded) ->
            assertEquals(encoded, encodeBase32(text.toByteArray()))
            assertContentEquals(text.toByteArray(), decodeBase32(encoded))
        }
        assertContentEquals("foobar".toByteArray(), decodeBase32("mzxw 6ytb oi======"))
        assertFailsWith<IllegalArgumentException> { decodeBase32("not base32!") }
    }
}
