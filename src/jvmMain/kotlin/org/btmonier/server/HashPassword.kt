package org.btmonier.server

import at.favre.lib.crypto.bcrypt.BCrypt
import kotlin.system.exitProcess

private const val MIN_PASSWORD_LENGTH = 12
private const val BCRYPT_COST = 12

/**
 * Prints a bcrypt hash of a password for AUTH_PASSWORD_HASH.
 *
 * Usage: ./gradlew -q hashPassword
 */
fun main() {
    val console = System.console()
    val (password, again) = if (console != null) {
        val first = console.readPassword("Password: ") ?: exitProcess(1)
        val second = console.readPassword("Same password again: ") ?: exitProcess(1)
        first to second
    } else {
        // Gradle runs this without a terminal, so the input cannot be hidden
        System.err.println("(The password will be visible as you type it.)")
        System.err.print("Password: ")
        val first = readlnOrNull()?.toCharArray() ?: exitProcess(1)
        System.err.print("Same password again: ")
        val second = readlnOrNull()?.toCharArray() ?: exitProcess(1)
        first to second
    }

    when {
        !password.contentEquals(again) -> fail("The two passwords don't match.")
        password.size < MIN_PASSWORD_LENGTH -> fail("Use at least $MIN_PASSWORD_LENGTH characters.")
        String(password).toByteArray(Charsets.UTF_8).size > 72 -> fail("bcrypt only reads 72 bytes; use a shorter password.")
    }

    println(BCrypt.withDefaults().hashToString(BCRYPT_COST, password))
}

private fun fail(message: String): Nothing {
    System.err.println(message)
    exitProcess(1)
}
