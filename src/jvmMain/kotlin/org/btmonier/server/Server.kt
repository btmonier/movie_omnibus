package org.btmonier.server

import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.forwardedheaders.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.http.content.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.btmonier.AppSettings
import org.btmonier.database.CategoryDao
import org.btmonier.database.DatabaseFactory
import org.btmonier.database.MovieDao
import org.btmonier.database.PhysicalMediaDao
import org.btmonier.database.PurchaseDao
import org.btmonier.database.ReleaseDao
import org.btmonier.database.WishlistDao
import org.btmonier.WishlistPriceRefresher
import org.btmonier.WishlistPriceService
import org.btmonier.storage.GcsService
import org.slf4j.event.Level
import java.io.File

/**
 * API info response data class for proper serialization.
 */
@Serializable
data class ApiInfo(
    val name: String,
    val version: String,
    val endpoints: List<String>
)

/**
 * Health check response data class.
 */
@Serializable
data class HealthResponse(
    val status: String,
    val service: String
)

/**
 * Load the custom 404 page from resources or return a fallback.
 */
private fun loadNotFoundPage(): String {
    // Try loading from classpath resources
    val resourceStream = Thread.currentThread().contextClassLoader.getResourceAsStream("404.html")
    if (resourceStream != null) {
        return resourceStream.bufferedReader().use { it.readText() }
    }

    // Try loading from processed resources directory
    val processedResourcesFile = File("build/processedResources/jvm/main/404.html")
    if (processedResourcesFile.exists()) {
        return processedResourcesFile.readText()
    }

    // Fallback to inline 404 page
    return """
        <!DOCTYPE html>
        <html lang="en">
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            <title>404 - Page Not Found | The Movie Omnibus</title>
            <style>
                body {
                    font-family: 'Google Sans', 'Roboto', arial, sans-serif;
                    background: linear-gradient(135deg, #f5f7fa 0%, #e4e8ed 100%);
                    min-height: 100vh;
                    display: flex;
                    align-items: center;
                    justify-content: center;
                    margin: 0;
                    padding: 20px;
                    box-sizing: border-box;
                }
                .container {
                    text-align: center;
                    max-width: 500px;
                }
                .icon { font-size: 100px; margin-bottom: 20px; }
                .code {
                    font-size: 72px;
                    font-weight: 600;
                    background: linear-gradient(135deg, #667eea 0%, #764ba2 100%);
                    -webkit-background-clip: text;
                    -webkit-text-fill-color: transparent;
                    margin-bottom: 16px;
                }
                h1 { color: #202124; font-weight: 500; margin-bottom: 16px; }
                p { color: #5f6368; line-height: 1.6; margin-bottom: 24px; }
                a {
                    display: inline-block;
                    padding: 12px 24px;
                    background: linear-gradient(135deg, #667eea 0%, #764ba2 100%);
                    color: white;
                    text-decoration: none;
                    border-radius: 8px;
                    font-weight: 500;
                }
                a:hover { opacity: 0.9; }
            </style>
        </head>
        <body>
            <div class="container">
                <div class="icon">🎬</div>
                <div class="code">404</div>
                <h1>Reel Not Found</h1>
                <p>The page you're looking for doesn't exist or has been moved.</p>
                <a href="/">Back to Collection</a>
            </div>
        </body>
        </html>
    """.trimIndent()
}

/**
 * Main entry point for the Ktor web server.
 */
fun main() {
    // Checked before anything else, so a missing login setting stops the server
    // instead of leaving it open
    val authConfig = AuthConfig.fromSettings()

    // Initialize database
    println("Initializing database connection...")
    DatabaseFactory.init()
    println("Database initialized successfully!")

    // Start the server
    embeddedServer(Netty, port = AppSettings.port, host = "0.0.0.0") {
        configureServer(authConfig)
    }.start(wait = true)
}

/**
 * Configure the Ktor server with plugins and routes. A null [authConfig]
 * leaves every page open (AUTH_DISABLED=true).
 */
fun Application.configureServer(authConfig: AuthConfig?) {
    // Initialize Google Cloud Storage service (optional)
    val gcsService = GcsService.createFromConfig()
    if (gcsService != null) {
        log.info("GCS integration enabled - image URLs will be signed")
    } else {
        log.info("GCS integration disabled - using raw image URLs")
    }

    // Initialize DAOs with GCS service for URL signing
    val movieDao = MovieDao(gcsService)
    val physicalMediaDao = PhysicalMediaDao(gcsService)
    val releaseDao = ReleaseDao(gcsService)
    val categoryDao = CategoryDao()
    val purchaseDao = PurchaseDao()
    val wishlistDao = WishlistDao(gcsService, releaseDao, purchaseDao)
    val priceService = WishlistPriceService(wishlistDao)

    // Periodically re-scrape wishlist prices while the server is up
    WishlistPriceRefresher.start(this, priceService)

    // Configure JSON serialization
    install(ContentNegotiation) {
        json(Json {
            prettyPrint = true
            isLenient = true
            ignoreUnknownKeys = true
        })
    }

    // No CORS: the frontend is served from this same origin, and allowing other
    // origins with credentials would let any site act on the login session.

    // Behind Caddy, take the client's scheme and address from X-Forwarded-*,
    // which secure session cookies and the login throttle depend on
    install(XForwardedHeaders)

    configureAuth(authConfig)

    // Configure logging
    install(CallLogging) {
        level = Level.INFO
        filter { call -> call.request.local.uri.startsWith("/api") }
    }

    // Load 404 page content at startup from resources
    val notFoundHtml = loadNotFoundPage()

    // Configure status pages (error handling)
    install(StatusPages) {
        status(HttpStatusCode.NotFound) { call, status ->
            // Check if this is an API request
            if (call.request.local.uri.startsWith("/api")) {
                call.respond(
                    status,
                    mapOf("error" to "Not found", "path" to call.request.local.uri)
                )
            } else {
                // Serve custom 404 HTML page for non-API requests
                call.respondText(notFoundHtml, ContentType.Text.Html, status)
            }
        }
        exception<Throwable> { call, cause ->
            call.application.log.error("Request failed", cause)
            call.respond(
                HttpStatusCode.InternalServerError,
                mapOf("error" to "Internal server error: ${cause.message}")
            )
        }
    }

    // Configure routing
    routing {
        // Health check endpoint, open so uptime checks work without a login
        get("/health") {
            call.respond(HttpStatusCode.OK, HealthResponse(status = "OK", service = "Movie Omnibus API"))
        }

        loginRoutes(authConfig)

        requireLogin(authConfig) {
            protectedRoutes(
                movieDao, physicalMediaDao, releaseDao, categoryDao,
                purchaseDao, wishlistDao, priceService, notFoundHtml
            )
        }
    }

    println("Server is running on http://localhost:${AppSettings.port}")
    println("API documentation available at http://localhost:${AppSettings.port}/api")
}

/** The API and the frontend: everything that needs a login when one is configured. */
private fun Route.protectedRoutes(
    movieDao: MovieDao,
    physicalMediaDao: PhysicalMediaDao,
    releaseDao: ReleaseDao,
    categoryDao: CategoryDao,
    purchaseDao: PurchaseDao,
    wishlistDao: WishlistDao,
    priceService: WishlistPriceService,
    notFoundHtml: String
) {
    // API routes
    movieRoutes(movieDao)
    physicalMediaRoutes(movieDao, physicalMediaDao, releaseDao)
    releaseRoutes(releaseDao, movieDao)
    watchedRoutes()
    genreRoutes(categoryDao)
    collectionRoutes(categoryDao)
    categoryRoutes(categoryDao)
    wishlistRoutes(wishlistDao, releaseDao, priceService)
    purchaseRoutes(purchaseDao)

    // API info endpoint
    get("/api") {
        call.respond(HttpStatusCode.OK, ApiInfo(
            name = "Movie Omnibus API",
            version = "1.0",
            endpoints = listOf(
                "GET /api/movies - Get all movies (paginated)",
                "GET /api/movies/{id} - Get movie by ID",
                "GET /api/movies/search?q={query} - Search movies by title",
                "GET /api/movies/by-genre/{genre} - Filter by genre",
                "GET /api/movies/by-country/{country} - Filter by country",
                "GET /api/movies/by-media-type/{type} - Filter by physical media type",
                "POST /api/movies - Create new movie",
                "POST /api/movies/scrape - Scrape movie data from Letterboxd URL",
                "PUT /api/movies/{id} - Update movie",
                "DELETE /api/movies/{id} - Delete movie",
                "GET /api/movies/{id}/physical-media - Get physical media for movie",
                "POST /api/movies/{id}/physical-media - Add physical media to movie (pass releaseId to link a shared release)",
                "PUT /api/physical-media/{id} - Update physical media entry (release fields affect every film on it)",
                "DELETE /api/physical-media/{id} - Take this movie off the release",
                "GET /api/releases - Browse releases (paginated)",
                "GET /api/releases/search?q={query} - Find releases to link to",
                "GET /api/releases/by-bluray-url?url={url} - Find a release already recorded under a blu-ray.com URL",
                "GET /api/releases/{id} - Get a release with its films",
                "GET /api/releases/{id}/movies - Get the films on a release (paginated)",
                "POST /api/releases - Create a release",
                "PUT /api/releases/{id} - Update a release",
                "DELETE /api/releases/{id} - Delete a release",
                "POST /api/releases/{id}/movies - Put a film on a release",
                "DELETE /api/releases/{id}/movies/{movieId} - Take a film off a release",
                "GET /api/movies/{id}/watched - Get watched entries for movie",
                "POST /api/movies/{id}/watched - Add watched entry to movie",
                "PUT /api/watched/{id} - Update watched entry",
                "DELETE /api/watched/{id} - Delete watched entry",
                "GET /api/movies/{id}/rating/average - Get average rating for movie",
                "GET /api/movies/{id}/watch-count - Get watch count for movie",
                "GET /api/categories - List category types and entry counts",
                "GET /api/categories/{type} - List entries of a category with usage counts",
                "POST /api/categories/{type} - Create a category entry",
                "PUT /api/categories/{type}/{id} - Rename an entry (?allowMerge=true to merge)",
                "POST /api/categories/{type}/merge - Merge entries into one",
                "DELETE /api/categories/{type}/{id} - Delete a category entry",
                "GET /api/wishlist - List wishlist items (filter and sort via query params)",
                "GET /api/wishlist/summary - Counts by status and spend totals",
                "POST /api/wishlist/import - Wishlist a blu-ray.com release URL",
                "POST /api/wishlist - Create a wishlist item by hand",
                "GET /api/wishlist/{id} - Get a wishlist item",
                "PUT /api/wishlist/{id} - Update a wishlist item",
                "DELETE /api/wishlist/{id} - Delete a wishlist item",
                "PUT /api/wishlist/{id}/movies - Set the films the item will link to",
                "POST /api/wishlist/{id}/status - Move to wishlist/ordered/shipped/owned (owned creates or joins a release)",
                "GET /api/wishlist/{id}/prices - Price history",
                "POST /api/wishlist/{id}/prices - Log a price seen elsewhere",
                "DELETE /api/wishlist/{id}/prices/{obsId} - Delete a price observation",
                "POST /api/wishlist/{id}/refresh-price - Re-scrape blu-ray.com for this item",
                "POST /api/wishlist/refresh-prices - Re-scrape every wanted/ordered item",
                "POST /api/wishlist/refresh-prices/start - Begin that pass in the background",
                "GET /api/wishlist/refresh-prices/progress - How far the background pass has got",
                "GET /api/releases/{id}/purchase - What was paid for a release",
                "PUT /api/releases/{id}/purchase - Record or replace what was paid",
                "DELETE /api/releases/{id}/purchase - Remove the purchase record",
                "GET /api/settings - Client settings (default tax rate)"
            )
        ))
    }

    // Static files directory: STATIC_DIR when set (the Docker image), otherwise
    // the first Gradle build output that has an index.html
    val staticDir = AppSettings.staticDir?.let(::File)
        ?: listOf(
            File("build/kotlin-webpack/js/developmentExecutable"),
            File("build/dist/js/productionExecutable"),
            File("build/processedResources/js/main")
        ).firstOrNull { it.exists() && File(it, "index.html").exists() }
        ?: File("build/kotlin-webpack/js/developmentExecutable")
    val staticRoot = staticDir.canonicalPath + File.separator

    // Serve index.html at root
    get("/") {
        val indexFile = File(staticDir, "index.html")
        if (indexFile.exists()) {
            call.respondFile(indexFile)
        } else {
            call.respondText(notFoundHtml, ContentType.Text.Html, HttpStatusCode.NotFound)
        }
    }

    // Serve static files (JS, CSS, map files)
    get("/{path...}") {
        val path = call.parameters.getAll("path")?.joinToString("/") ?: ""

        // Skip API paths (they should be handled by their routes)
        if (path.startsWith("api/")) {
            call.respondText(
                """{"error": "Not found", "path": "/api/$path"}""",
                ContentType.Application.Json,
                HttpStatusCode.NotFound
            )
            return@get
        }

        val requestedFile = File(staticDir, path)

        // Security check: ensure path doesn't escape the static directory
        if (requestedFile.exists() &&
            requestedFile.isFile &&
            requestedFile.canonicalPath.startsWith(staticRoot)) {
            call.respondFile(requestedFile)
        } else {
            // File not found - serve custom 404 page
            call.respondText(notFoundHtml, ContentType.Text.Html, HttpStatusCode.NotFound)
        }
    }
}
