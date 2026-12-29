package org.btmonier.server

import at.favre.lib.crypto.bcrypt.BCrypt
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.delete
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The real server wiring, checked without a database: a request the login
 * turns away never reaches a handler, so nothing here touches the DAOs.
 */
class ServerAuthTest {

    private val password = "correct horse battery staple"
    private val totpSecret = ByteArray(20) { (it * 7).toByte() }
    private val config = AuthConfig(
        username = "brand",
        passwordHash = BCrypt.withDefaults().hashToString(4, password.toCharArray()),
        totp = Totp(totpSecret),
        signKey = ByteArray(32) { it.toByte() },
        encryptKey = ByteArray(16) { (it + 100).toByte() }
    )

    @Test
    fun `every kind of api route needs a login`() = testApplication {
        application { configureServer(config) }
        val client = createClient { followRedirects = false }

        val responses = listOf(
            client.get("/api"),
            client.get("/api/movies"),
            client.get("/api/settings"),
            client.get("/api/wishlist"),
            client.post("/api/movies/scrape"),
            client.post("/api/wishlist/refresh-prices/start"),
            client.put("/api/movies/1"),
            client.delete("/api/releases/1"),
            client.get("/api/categories/genres")
        )
        responses.forEach { assertEquals(HttpStatusCode.Unauthorized, it.status, it.call.request.url.toString()) }
    }

    @Test
    fun `pages and static files redirect to the login page`() = testApplication {
        application { configureServer(config) }
        val client = createClient { followRedirects = false }

        for (path in listOf("/", "/movie_omnibus.js", "/icons/movie-open.svg", "/no-such-page")) {
            val response = client.get(path)
            assertEquals(HttpStatusCode.Found, response.status, path)
            assertEquals("/login", response.headers[HttpHeaders.Location], path)
        }
    }

    @Test
    fun `health and login page stay open`() = testApplication {
        application { configureServer(config) }
        val client = createClient { followRedirects = false }

        assertEquals(HttpStatusCode.OK, client.get("/health").status)
        assertEquals(HttpStatusCode.OK, client.get("/login").status)
    }

    @Test
    fun `signed in, the api answers`() = testApplication {
        application { configureServer(config) }
        val client = createClient { followRedirects = false }

        val login = client.submitForm("/login", parameters {
            append("username", "brand")
            append("password", password)
            append("code", Totp(totpSecret).codeFor(System.currentTimeMillis()))
        }) { header("X-Forwarded-Proto", "https") }
        val cookie = login.headers.getAll(HttpHeaders.SetCookie)!!
            .first { it.startsWith("$SESSION_COOKIE=") }
            .substringBefore(";")

        // The API index needs no database
        assertEquals(HttpStatusCode.OK, client.get("/api") { header(HttpHeaders.Cookie, cookie) }.status)
    }

    @Test
    fun `other sites get no cors permission`() = testApplication {
        application { configureServer(config) }
        val client = createClient { followRedirects = false }

        val response = client.get("/api/movies") { header(HttpHeaders.Origin, "https://evil.example") }
        assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin])
        assertNull(response.headers[HttpHeaders.AccessControlAllowCredentials])
    }
}
