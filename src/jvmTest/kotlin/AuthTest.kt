package org.btmonier.server

import at.favre.lib.crypto.bcrypt.BCrypt
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.http.parseServerSetCookieHeader
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

class AuthTest {

    private val password = "correct horse battery staple"
    private var now = 1_700_000_000_000L
    private val clock = { now }

    private val totpSecret = ByteArray(20) { (it * 7).toByte() }

    /** What the authenticator app shows at the test's current time. */
    private fun currentCode() = Totp(totpSecret).codeFor(now)

    // Cost 4 keeps the tests quick; the real hash uses 12
    private val config = AuthConfig(
        username = "brand",
        passwordHash = BCrypt.withDefaults().hashToString(4, password.toCharArray()),
        totp = Totp(totpSecret, clock),
        signKey = ByteArray(32) { it.toByte() },
        encryptKey = ByteArray(16) { (it + 100).toByte() },
        clock = clock
    )

    private fun Application.testModule(throttle: LoginThrottle) {
        install(XForwardedHeaders)
        configureAuth(config)
        routing {
            get("/health") { call.respondText("OK") }
            loginRoutes(config, throttle)
            requireLogin(config) {
                get("/api/movies") { call.respondText("[]", ContentType.Application.Json) }
                get("/") { call.respondText("the app") }
            }
        }
    }

    private fun authTest(
        throttle: LoginThrottle = LoginThrottle(clock = clock),
        block: suspend ApplicationTestBuilder.(HttpClient) -> Unit
    ) = testApplication {
        application { testModule(throttle) }
        block(createClient { followRedirects = false })
    }

    /** Signs in as if through Caddy, which tells the server the original request was HTTPS. */
    private suspend fun HttpClient.signIn(
        username: String = "brand",
        password: String = this@AuthTest.password,
        code: String? = currentCode(),
        clientIp: String = "203.0.113.5"
    ): HttpResponse = submitForm("/login", parameters {
        append("username", username)
        append("password", password)
        if (code != null) append("code", code)
    }) {
        header("X-Forwarded-Proto", "https")
        header("X-Forwarded-For", clientIp)
    }

    /** The `name=value` part of the session cookie a response set, or null. */
    private fun HttpResponse.sessionCookie(): String? =
        headers.getAll(HttpHeaders.SetCookie)
            ?.firstOrNull { it.startsWith("$SESSION_COOKIE=") }
            ?.substringBefore(";")

    @Test
    fun `health check is open`() = authTest { client ->
        assertEquals(HttpStatusCode.OK, client.get("/health").status)
    }

    @Test
    fun `api without a session gets 401 json`() = authTest { client ->
        val response = client.get("/api/movies")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertTrue(response.bodyAsText().contains("Not signed in"))
    }

    @Test
    fun `pages without a session redirect to the login page`() = authTest { client ->
        val response = client.get("/")
        assertEquals(HttpStatusCode.Found, response.status)
        assertEquals("/login", response.headers[HttpHeaders.Location])
    }

    @Test
    fun `login page shows the form and is not cached`() = authTest { client ->
        val response = client.get("/login")
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("""<form method="post" action="/login">"""))
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    }

    @Test
    fun `correct login sets a locked-down cookie that opens the app`() = authTest { client ->
        val login = client.signIn()
        assertEquals(HttpStatusCode.Found, login.status)
        assertEquals("/", login.headers[HttpHeaders.Location])

        val setCookie = login.headers.getAll(HttpHeaders.SetCookie)!!.first { it.startsWith("$SESSION_COOKIE=") }
        val parsed = parseServerSetCookieHeader(setCookie)
        assertTrue(parsed.httpOnly)
        assertTrue(parsed.secure)
        assertEquals("Lax", parsed.extensions["SameSite"])
        assertEquals(30.days.inWholeSeconds.toInt(), parsed.maxAge)

        val cookie = login.sessionCookie()!!
        val api = client.get("/api/movies") { header(HttpHeaders.Cookie, cookie) }
        assertEquals(HttpStatusCode.OK, api.status)
        val page = client.get("/") { header(HttpHeaders.Cookie, cookie) }
        assertEquals("the app", page.bodyAsText())
    }

    @Test
    fun `signed-in visit to the login page goes straight to the app`() = authTest { client ->
        val cookie = client.signIn().sessionCookie()!!
        val response = client.get("/login") { header(HttpHeaders.Cookie, cookie) }
        assertEquals("/", response.headers[HttpHeaders.Location])
    }

    @Test
    fun `wrong password or username is refused without a cookie`() = authTest { client ->
        for (response in listOf(client.signIn(password = "nope"), client.signIn(username = "someone"))) {
            assertEquals("/login?error=invalid", response.headers[HttpHeaders.Location])
            assertNull(response.sessionCookie())
        }
        assertTrue(client.get("/login?error=invalid").bodyAsText().contains("don't match"))
    }

    @Test
    fun `right password without a valid code is refused, with the same message`() = authTest { client ->
        val wrong = if (currentCode() == "000000") "000001" else "000000"
        for (code in listOf(null, "", wrong, "not a code", Totp(totpSecret).codeFor(now - 5.minutes.inWholeMilliseconds))) {
            val response = client.signIn(code = code, clientIp = "203.0.113.${code.hashCode() and 0xFF}")
            assertEquals("/login?error=invalid", response.headers[HttpHeaders.Location], "code: $code")
            assertNull(response.sessionCookie())
        }
    }

    @Test
    fun `a code works once`() = authTest { client ->
        val code = currentCode()
        assertNotNull(client.signIn(code = code).sessionCookie())
        assertNull(client.signIn(code = code).sessionCookie())

        now += 30_000
        assertNotNull(client.signIn().sessionCookie())
    }

    @Test
    fun `a wrong password does not use up the code`() = authTest { client ->
        assertNull(client.signIn(password = "nope").sessionCookie())
        assertNotNull(client.signIn().sessionCookie())
    }

    @Test
    fun `wrong codes count toward the lockout`() =
        authTest(LoginThrottle(maxFailures = 5, window = 15.minutes, clock = clock)) { client ->
            repeat(5) { client.signIn(code = "") }
            assertEquals("/login?error=locked", client.signIn().headers[HttpHeaders.Location])
        }

    @Test
    fun `tampered cookie is rejected`() = authTest { client ->
        val cookie = client.signIn().sessionCookie()!!
        val tampered = cookie.dropLast(4) + "0000"
        val response = client.get("/api/movies") { header(HttpHeaders.Cookie, tampered) }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `session stops working after 30 days`() = authTest { client ->
        val cookie = client.signIn().sessionCookie()!!
        now += 30.days.inWholeMilliseconds
        val response = client.get("/api/movies") { header(HttpHeaders.Cookie, cookie) }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `logout clears the cookie`() = authTest { client ->
        val cookie = client.signIn().sessionCookie()!!
        val response = client.post("/logout") {
            header(HttpHeaders.Cookie, cookie)
            header("X-Forwarded-Proto", "https")
        }
        assertEquals("/login", response.headers[HttpHeaders.Location])
        val cleared = response.headers.getAll(HttpHeaders.SetCookie)!!.first { it.startsWith("$SESSION_COOKIE=") }
        assertTrue(parseServerSetCookieHeader(cleared).value.isEmpty())
    }

    @Test
    fun `five failures lock that address out, even with the right password, until the window passes`() =
        authTest(LoginThrottle(maxFailures = 5, window = 15.minutes, clock = clock)) { client ->
            repeat(4) {
                assertEquals("/login?error=invalid", client.signIn(password = "guess $it").headers[HttpHeaders.Location])
            }
            assertEquals("/login?error=locked", client.signIn(password = "guess 5").headers[HttpHeaders.Location])

            val locked = client.signIn()
            assertEquals("/login?error=locked", locked.headers[HttpHeaders.Location])
            assertNull(locked.sessionCookie())

            // Another address is unaffected
            assertNotNull(client.signIn(clientIp = "203.0.113.99").sessionCookie())

            now += 15.minutes.inWholeMilliseconds + 1
            assertNotNull(client.signIn().sessionCookie())
        }

    @Test
    fun `malformed settings are refused`() {
        assertFailsWith<IllegalArgumentException> {
            AuthConfig("brand", "plaintext", Totp(totpSecret), ByteArray(32), ByteArray(16))
        }
        assertFailsWith<IllegalArgumentException> {
            AuthConfig("brand", "\$2a\$04\$abcdefghijklmnopqrstuv", Totp(totpSecret), ByteArray(8), ByteArray(16))
        }
        assertFailsWith<IllegalArgumentException> {
            AuthConfig("brand", "\$2a\$04\$abcdefghijklmnopqrstuv", Totp(totpSecret), ByteArray(32), ByteArray(32))
        }
        assertFailsWith<IllegalArgumentException> { Totp(ByteArray(8)) }
    }
}
