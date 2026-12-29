package org.btmonier.server

import at.favre.lib.crypto.bcrypt.BCrypt
import io.ktor.util.hex
import java.io.File
import java.security.SecureRandom
import kotlin.system.exitProcess

private const val MIN_PASSWORD_LENGTH = 12
private const val BCRYPT_COST = 12
private const val TEMPLATE = "deploy/.env.example"
private const val OUTPUT = "deploy/.env"

/**
 * Asks for a username and password, makes every other secret, and writes them
 * all to deploy/.env, which is copied to the Droplet and never committed.
 *
 * Usage: ./gradlew -q --console=plain setupLogin
 *
 * With --args="--replace-login" it changes only the login lines of the
 * deploy/.env already there: for a lost phone or a forgotten password. The
 * database password has to stay, because Postgres keeps the one it was made with.
 */
fun main(args: Array<String>) {
    val replaceLogin = "--replace-login" in args
    val output = File(OUTPUT)
    if (output.exists() && !replaceLogin) {
        fail("$OUTPUT already exists. Add --args=\"--replace-login\" to change only the login in it.")
    }
    if (!output.exists() && replaceLogin) fail("There is no $OUTPUT to change.")

    val username = prompt("Username: ")
    if (!Regex("[A-Za-z0-9._@-]+").matches(username)) fail("Use only letters, digits and . _ @ - in the username.")
    val password = promptPassword()

    val totpSecret = randomBytes(20)
    val key = encodeBase32(totpSecret)
    System.err.println(
        """

        Add this account to your authenticator app ("Enter a setup key", time-based):
          Account: Movie Omnibus ($username)
          Key:     ${key.chunked(4).joinToString(" ")}
        Keep a copy of the key in your password manager in case you lose the phone.

        """.trimIndent()
    )
    // Proves the app has the right key before the server depends on it
    val totp = Totp(totpSecret)
    while (!totp.accept(prompt("Code the app shows now: "))) {
        System.err.println("That code doesn't match. Check the key, and that this computer's clock is right.")
    }

    val login = mapOf(
        "AUTH_USERNAME" to username,
        // Quoted because Compose would otherwise substitute the hash's $ signs
        "AUTH_PASSWORD_HASH" to "'${BCrypt.withDefaults().hashToString(BCRYPT_COST, password)}'",
        "AUTH_TOTP_SECRET" to key,
        "SESSION_SIGN_KEY" to hex(randomBytes(32)),
        "SESSION_ENCRYPT_KEY" to hex(randomBytes(16))
    )
    val filled = if (replaceLogin) {
        fillEnv(output.readText(), login)
    } else {
        fillEnv(File(TEMPLATE).readText(), login + ("DB_PASSWORD" to hex(randomBytes(24))))
    }
    output.writeText(filled)
    System.err.println("Wrote $OUTPUT. It holds secrets: don't commit or share it.")
}

/**
 * [text] with each `NAME=...` line named in [values] given its new value, and
 * LF line endings, since a CR would become part of a value on the server.
 */
internal fun fillEnv(text: String, values: Map<String, String>): String {
    val remaining = values.toMutableMap()
    val lines = text.replace("\r\n", "\n").lines().map { line ->
        val name = line.substringBefore("=", missingDelimiterValue = "")
        remaining.remove(name)?.let { "$name=$it" } ?: line
    }
    check(remaining.isEmpty()) { "No line for ${remaining.keys.joinToString()}" }
    return lines.joinToString("\n")
}

private fun promptPassword(): CharArray {
    val console = System.console()
    val read: (String) -> CharArray = if (console != null) {
        { label -> console.readPassword(label) ?: exitProcess(1) }
    } else {
        // Gradle runs this without a terminal, so the input cannot be hidden
        System.err.println("(The password will be visible as you type it.)")
        val visible: (String) -> CharArray = { label -> prompt(label, trim = false).toCharArray() }
        visible
    }
    val password = read("Password: ")
    val again = read("Same password again: ")
    when {
        !password.contentEquals(again) -> fail("The two passwords don't match.")
        password.size < MIN_PASSWORD_LENGTH -> fail("Use at least $MIN_PASSWORD_LENGTH characters.")
        String(password).toByteArray(Charsets.UTF_8).size > 72 -> fail("bcrypt only reads 72 bytes; use a shorter password.")
    }
    return password
}

private fun prompt(label: String, trim: Boolean = true): String {
    System.err.print(label)
    System.err.flush()
    val line = readlnOrNull() ?: exitProcess(1)
    return if (trim) line.trim() else line
}

private fun randomBytes(size: Int): ByteArray = ByteArray(size).also { SecureRandom().nextBytes(it) }

private fun fail(message: String): Nothing {
    System.err.println(message)
    exitProcess(1)
}
