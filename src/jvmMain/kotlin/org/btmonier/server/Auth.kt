package org.btmonier.server

import at.favre.lib.crypto.bcrypt.BCrypt
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import io.ktor.util.hex
import kotlinx.serialization.Serializable
import org.btmonier.AppSettings
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

const val SESSION_AUTH = "session"
const val SESSION_COOKIE = "omnibus_session"

/** What the encrypted session cookie holds once signed in. */
@Serializable
data class UserSession(val username: String, val issuedAt: Long)

/**
 * The single account allowed in. Built from the environment (or
 * `database.properties`) by [fromSettings].
 */
class AuthConfig(
    val username: String,
    private val passwordHash: String,
    private val totp: Totp,
    val signKey: ByteArray,
    val encryptKey: ByteArray,
    val secureCookie: Boolean = true,
    val sessionLength: Duration = 30.days,
    private val clock: () -> Long = System::currentTimeMillis
) {
    init {
        require(passwordHash.startsWith("\$2")) {
            "AUTH_PASSWORD_HASH is not a bcrypt hash. Make one with ./gradlew -q setupLogin"
        }
        require(signKey.size >= 16) {
            "SESSION_SIGN_KEY must be at least 16 bytes (32 hex characters). Make one with openssl rand -hex 32"
        }
        // Ktor sizes the AES-CBC IV to match the key, and CBC only takes a 16-byte IV
        require(encryptKey.size == 16) {
            "SESSION_ENCRYPT_KEY must be 16 bytes (32 hex characters). Make one with openssl rand -hex 16"
        }
    }

    /**
     * True when all three match. The password is hashed even for a wrong
     * username, so timing gives nothing away, and [code] is only used up once
     * the other two are right.
     */
    fun checkCredentials(username: String, password: String, code: String): Boolean {
        val passwordMatches = runCatching {
            BCrypt.verifyer().verify(password.toCharArray(), passwordHash).verified
        }.getOrDefault(false)
        val usernameMatches = MessageDigest.isEqual(username.toByteArray(), this.username.toByteArray())
        return usernameMatches && passwordMatches && totp.accept(code)
    }

    fun newSession(): UserSession = UserSession(username, clock())

    /** A session counts while it names this account and is younger than [sessionLength]. */
    fun accepts(session: UserSession): Boolean {
        val age = clock() - session.issuedAt
        return session.username == username && age >= 0 && age < sessionLength.inWholeMilliseconds
    }

    companion object {
        /**
         * Null when the login is switched off with `AUTH_DISABLED=true`.
         * Otherwise every setting is required, and a missing or malformed one
         * stops the server rather than leaving it open.
         */
        fun fromSettings(): AuthConfig? {
            if (AppSettings.authDisabled) return null

            val settings = mapOf(
                "AUTH_USERNAME" to AppSettings.authUsername,
                "AUTH_PASSWORD_HASH" to AppSettings.authPasswordHash,
                "AUTH_TOTP_SECRET" to AppSettings.authTotpSecret,
                "SESSION_SIGN_KEY" to AppSettings.sessionSignKey,
                "SESSION_ENCRYPT_KEY" to AppSettings.sessionEncryptKey
            )
            val missing = settings.filterValues { it == null }.keys
            check(missing.isEmpty()) {
                "Login settings missing: ${missing.joinToString()}. See docs/DEPLOYMENT.md, " +
                    "or set AUTH_DISABLED=true when running only on your own machine."
            }

            return AuthConfig(
                username = settings.getValue("AUTH_USERNAME")!!,
                passwordHash = settings.getValue("AUTH_PASSWORD_HASH")!!,
                totp = Totp(decodeTotpSecret(settings.getValue("AUTH_TOTP_SECRET")!!)),
                signKey = decodeHexKey("SESSION_SIGN_KEY", settings.getValue("SESSION_SIGN_KEY")!!),
                encryptKey = decodeHexKey("SESSION_ENCRYPT_KEY", settings.getValue("SESSION_ENCRYPT_KEY")!!),
                secureCookie = AppSettings.sessionCookieSecure
            )
        }

        private fun decodeTotpSecret(value: String): ByteArray =
            runCatching { decodeBase32(value) }
                .getOrElse { throw IllegalArgumentException("AUTH_TOTP_SECRET is not a base32 string") }

        private fun decodeHexKey(name: String, value: String): ByteArray =
            runCatching { hex(value) }.getOrElse { throw IllegalArgumentException("$name is not a hex string") }
    }
}

/**
 * Counts failed sign-ins per client address. Once an address reaches
 * [maxFailures] within [window], it is turned away without its password being
 * checked until the oldest of those failures ages out.
 */
class LoginThrottle(
    private val maxFailures: Int = 5,
    private val window: Duration = 15.minutes,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val failures = ConcurrentHashMap<String, MutableList<Long>>()

    fun isLocked(client: String): Boolean {
        val recent = failures.computeIfPresent(client) { _, times -> prune(times).takeIf { it.isNotEmpty() } }
        return (recent?.size ?: 0) >= maxFailures
    }

    fun recordFailure(client: String) {
        failures.compute(client) { _, times -> prune(times ?: mutableListOf()).apply { add(clock()) } }
    }

    fun reset(client: String) {
        failures.remove(client)
    }

    private fun prune(times: MutableList<Long>): MutableList<Long> {
        val cutoff = clock() - window.inWholeMilliseconds
        times.removeAll { it <= cutoff }
        return times
    }
}

/** Session cookie and session check. Does nothing when [config] is null (login switched off). */
fun Application.configureAuth(config: AuthConfig?) {
    if (config == null) {
        log.warn("Login is switched off (AUTH_DISABLED=true). Never run like this where anyone else can reach the server.")
        return
    }

    install(Sessions) {
        cookie<UserSession>(SESSION_COOKIE) {
            cookie.path = "/"
            cookie.httpOnly = true
            cookie.secure = config.secureCookie
            cookie.maxAgeInSeconds = config.sessionLength.inWholeSeconds
            cookie.extensions["SameSite"] = "Lax"
            transform(SessionTransportTransformerEncrypt(config.encryptKey, config.signKey))
        }
    }

    install(Authentication) {
        session<UserSession>(SESSION_AUTH) {
            validate { session -> session.takeIf { config.accepts(it) } }
            challenge {
                val path = call.request.path()
                if (path == "/api" || path.startsWith("/api/")) {
                    call.respondText(
                        """{"error": "Not signed in"}""",
                        ContentType.Application.Json,
                        HttpStatusCode.Unauthorized
                    )
                } else {
                    call.respondRedirect("/login")
                }
            }
        }
    }
}

/** Routes behind the login, or left open when [config] is null. */
fun Route.requireLogin(config: AuthConfig?, build: Route.() -> Unit) {
    if (config == null) build() else authenticate(SESSION_AUTH, build = build)
}

/** The sign-in page and the sign-in and sign-out endpoints. */
fun Route.loginRoutes(config: AuthConfig?, throttle: LoginThrottle = LoginThrottle()) {
    if (config == null) {
        get("/login") { call.respondRedirect("/") }
        post("/logout") { call.respondRedirect("/") }
        return
    }

    val page = loadLoginPage()

    get("/login") {
        if (call.sessions.get<UserSession>()?.let(config::accepts) == true) {
            call.respondRedirect("/")
            return@get
        }
        val message = when (call.request.queryParameters["error"]) {
            "invalid" -> "Those sign-in details don't match."
            "locked" -> "Too many failed attempts. Try again in a few minutes."
            else -> null
        }
        val html = page.replace(
            "<!-- LOGIN_MESSAGE -->",
            message?.let { """<p class="message" role="alert">$it</p>""" } ?: ""
        )
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondText(html, ContentType.Text.Html)
    }

    post("/login") {
        val client = call.request.origin.remoteHost
        if (throttle.isLocked(client)) {
            call.application.log.warn("Sign-in refused for $client: too many failed attempts")
            call.respondRedirect("/login?error=locked")
            return@post
        }

        val form = call.receiveParameters()
        if (config.checkCredentials(form["username"].orEmpty(), form["password"].orEmpty(), form["code"].orEmpty())) {
            throttle.reset(client)
            call.sessions.set(config.newSession())
            call.respondRedirect("/")
        } else {
            throttle.recordFailure(client)
            call.application.log.warn("Failed sign-in from $client")
            call.respondRedirect(if (throttle.isLocked(client)) "/login?error=locked" else "/login?error=invalid")
        }
    }

    post("/logout") {
        call.sessions.clear<UserSession>()
        call.respondRedirect("/login")
    }
}

private fun loadLoginPage(): String =
    AuthConfig::class.java.classLoader.getResourceAsStream("login.html")
        ?.bufferedReader()
        ?.use { it.readText() }
        ?: error("login.html is missing from the server's resources")
