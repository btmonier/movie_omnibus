package org.btmonier.server

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class SetupLoginTest {

    @Test
    fun `fills named lines, leaves the rest, and writes LF`() {
        val filled = fillEnv(
            "# DB_PASSWORD=comment\r\nDB_PASSWORD=old\r\n\r\nGCS_BUCKET=movies\r\n",
            mapOf("DB_PASSWORD" to "a=b")
        )
        assertEquals("# DB_PASSWORD=comment\nDB_PASSWORD=a=b\n\nGCS_BUCKET=movies\n", filled)
    }

    @Test
    fun `a setting with no line to go on is an error`() {
        assertFailsWith<IllegalStateException> { fillEnv("OTHER=1", mapOf("DB_PASSWORD" to "x")) }
    }

    @Test
    fun `the real template has a line for every secret`() {
        val names = listOf(
            "DB_PASSWORD", "AUTH_USERNAME", "AUTH_PASSWORD_HASH",
            "AUTH_TOTP_SECRET", "SESSION_SIGN_KEY", "SESSION_ENCRYPT_KEY"
        )
        val filled = fillEnv(File("deploy/.env.example").readText(), names.associateWith { "x" })
        val leftover = filled.lines().filter { !it.startsWith("#") && "<" in it }
        assertFalse(leftover.isNotEmpty(), "Unfilled: $leftover")
    }
}
