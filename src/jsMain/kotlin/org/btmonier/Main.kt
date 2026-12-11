package org.btmonier

import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.await
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.builtins.ListSerializer
import org.w3c.fetch.RequestInit
import org.w3c.fetch.Response
import kotlin.js.Promise

val mainScope = MainScope()

// Relative, because the server that hosts this page also serves the API
const val API_BASE_URL = "/api"

/**
 * `window.fetch` for the app's own API. A 401 means the login session has
 * ended, so the browser is sent to the login page.
 */
fun apiFetch(input: String, init: RequestInit = RequestInit()): Promise<Response> =
    window.fetch(input, init).then { response ->
        if (response.status.toInt() == 401) window.location.href = "/login"
        response
    }

/** End the login session and go back to the login page. */
suspend fun signOut() {
    runCatching { window.fetch("/logout", RequestInit(method = "POST")).await() }
    window.location.href = "/login"
}

fun main() {
    mainScope.launch {
        try {
            // Opens on the collection, which loads its data itself
            val root = document.getElementById("root") ?: error("Couldn't find root container!")
            AppNav.start(root)
        } catch (e: Exception) {
            console.error("Error loading movie data:", e)
            val root = document.getElementById("root")
            root?.innerHTML = """
                <div style="padding: 20px; background-color: #f8d7da; color: #721c24; border-radius: 4px; margin: 20px;">
                    Failed to load movie data: ${e.message}
                    <br><br>
                    Make sure the API server is running on port 8080.
                    <br>
                    Run: <code style="background-color: #f5c6cb; padding: 2px 6px; border-radius: 3px;">./gradlew runServer</code>
                </div>
            """.trimIndent()
        }
    }
}

/**
 * Fetch all movies from the API (legacy - use fetchMoviesPaginated for large datasets).
 */
suspend fun fetchMoviesFromApi(): List<MovieMetadata> {
    val response = apiFetch("$API_BASE_URL/movies").await()
    if (!response.ok) {
        throw Exception("Failed to fetch movies: ${response.status} ${response.statusText}")
    }
    val jsonText = response.text().await()
    // Handle new paginated response format
    val paginatedResponse: PaginatedMoviesResponse = Json.decodeFromString(jsonText)
    return paginatedResponse.movies
}

// ==================== Pagination API ====================

/**
 * Paginated response for movie list.
 */
@kotlinx.serialization.Serializable
data class PaginatedMoviesResponse(
    val movies: List<MovieMetadata>,
    val totalCount: Int,
    val page: Int,
    val pageSize: Int,
    val totalPages: Int
)

/**
 * Fetch paginated movies with optional filters.
 */
suspend fun fetchMoviesPaginated(
    page: Int = 1,
    pageSize: Int = 25,
    search: String? = null,
    genre: String? = null,
    subgenre: String? = null,
    collection: String? = null,
    country: String? = null,
    mediaType: String? = null,
    sortField: String? = null,
    sortDirection: String? = null
): PaginatedMoviesResponse {
    val params = mutableListOf<String>()
    params.add("page=$page")
    params.add("pageSize=$pageSize")
    search?.let { if (it.isNotBlank()) params.add("search=$it") }
    genre?.let { if (it.isNotBlank()) params.add("genre=$it") }
    subgenre?.let { if (it.isNotBlank()) params.add("subgenre=$it") }
    collection?.let { if (it.isNotBlank()) params.add("collection=$it") }
    country?.let { if (it.isNotBlank()) params.add("country=$it") }
    mediaType?.let { if (it.isNotBlank()) params.add("mediaType=$it") }
    sortField?.let { if (it.isNotBlank()) params.add("sortField=$it") }
    sortDirection?.let { if (it.isNotBlank()) params.add("sortDirection=$it") }

    val queryString = "?" + params.joinToString("&")
    val response = apiFetch("$API_BASE_URL/movies$queryString").await()

    if (!response.ok) {
        throw Exception("Failed to fetch movies: ${response.status} ${response.statusText}")
    }

    val json = response.text().await()
    return Json.decodeFromString(json)
}

/**
 * Fetch filter options for genres (as strings).
 */
suspend fun fetchGenreOptions(): List<String> {
    val response = apiFetch("$API_BASE_URL/movies/genres").await()
    val json = response.text().await()
    return Json.decodeFromString(json)
}

/**
 * Fetch filter options for subgenres (as strings) - only returns subgenres assigned to movies.
 */
suspend fun fetchSubgenreOptions(): List<String> {
    val response = apiFetch("$API_BASE_URL/movies/subgenres").await()
    val json = response.text().await()
    return Json.decodeFromString(json)
}

/**
 * Fetch filter options for collections (as strings) - only returns collections assigned to movies.
 */
suspend fun fetchCollectionOptions(): List<String> {
    val response = apiFetch("$API_BASE_URL/movies/collections").await()
    val json = response.text().await()
    return Json.decodeFromString(json)
}

/**
 * Create a new movie via the API.
 */
suspend fun createMovie(movie: MovieMetadata): MovieMetadata {
    val response = apiFetch("$API_BASE_URL/movies", RequestInit(
        method = "POST",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(MovieMetadata.serializer(), movie)
    )).await()

    if (!response.ok) {
        val errorText = response.text().await()
        val serverMessage = extractErrorMessage(errorText) ?: errorText
        // 409 Conflict means the movie (by normalized Letterboxd URL) already exists.
        if (response.status.toInt() == 409) {
            throw MovieAlreadyExistsException(serverMessage)
        }
        throw Exception("Failed to create movie: $serverMessage")
    }

    val jsonText = response.text().await()
    return Json.decodeFromString(MovieMetadata.serializer(), jsonText)
}

/**
 * Thrown when the backend rejects a create because the movie already exists (HTTP 409).
 */
class MovieAlreadyExistsException(message: String) : Exception(message)

/**
 * Best-effort extraction of the `error` field from a JSON error body like {"error": "..."}.
 * Returns null if the body can't be parsed as such.
 */
private fun extractErrorMessage(body: String): String? {
    return try {
        Json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.contentOrNull
    } catch (e: Throwable) {
        null
    }
}

/**
 * Update an existing movie via the API.
 * Note: ID parameter will need to be determined from the existing movie URL
 */
suspend fun updateMovie(id: Int, movie: MovieMetadata): MovieMetadata {
    val response = apiFetch("$API_BASE_URL/movies/$id", RequestInit(
        method = "PUT",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(MovieMetadata.serializer(), movie)
    )).await()

    if (!response.ok) {
        val errorText = response.text().await()
        throw Exception("Failed to update movie: $errorText")
    }

    val jsonText = response.text().await()
    return Json.decodeFromString(MovieMetadata.serializer(), jsonText)
}

/**
 * Delete a movie via the API.
 */
suspend fun deleteMovie(id: Int): Boolean {
    val response = apiFetch("$API_BASE_URL/movies/$id", RequestInit(
        method = "DELETE"
    )).await()

    return response.ok
}

/**
 * Fetch a single movie by ID.
 */
suspend fun getMovieById(id: Int): MovieMetadata? {
    val response = apiFetch("$API_BASE_URL/movies/$id").await()
    if (!response.ok) return null
    val jsonText = response.text().await()
    return Json.decodeFromString(MovieMetadata.serializer(), jsonText)
}

/**
 * Fetch physical media entries for a movie.
 */
suspend fun fetchPhysicalMediaForMovie(movieId: Int): List<PhysicalMedia> {
    val response = apiFetch("$API_BASE_URL/movies/$movieId/physical-media").await()
    if (!response.ok) {
        throw Exception("Failed to fetch physical media: ${response.status} ${response.statusText}")
    }
    val jsonText = response.text().await()
    return Json.decodeFromString(ListSerializer(PhysicalMedia.serializer()), jsonText)
}

/**
 * Create a new physical media entry for a movie.
 */
suspend fun createPhysicalMedia(movieId: Int, physicalMedia: PhysicalMedia): PhysicalMedia {
    val response = apiFetch("$API_BASE_URL/movies/$movieId/physical-media", RequestInit(
        method = "POST",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(PhysicalMedia.serializer(), physicalMedia)
    )).await()

    if (!response.ok) {
        val errorText = response.text().await()
        throw Exception("Failed to create physical media: $errorText")
    }

    val jsonText = response.text().await()
    return Json.decodeFromString(PhysicalMedia.serializer(), jsonText)
}

/**
 * Update an existing physical media entry.
 */
suspend fun updatePhysicalMedia(id: Int, physicalMedia: PhysicalMedia): PhysicalMedia {
    val response = apiFetch("$API_BASE_URL/physical-media/$id", RequestInit(
        method = "PUT",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(PhysicalMedia.serializer(), physicalMedia)
    )).await()

    if (!response.ok) {
        val errorText = response.text().await()
        throw Exception("Failed to update physical media: $errorText")
    }

    val jsonText = response.text().await()
    return Json.decodeFromString(PhysicalMedia.serializer(), jsonText)
}

/**
 * Delete a physical media entry.
 */
suspend fun deletePhysicalMedia(id: Int): Boolean {
    val response = apiFetch("$API_BASE_URL/physical-media/$id", RequestInit(
        method = "DELETE"
    )).await()

    return response.ok
}

// ==================== Releases API ====================

/**
 * Paginated response for the release browser.
 */
@kotlinx.serialization.Serializable
data class PaginatedReleasesResponse(
    val releases: List<ReleaseSummary>,
    val totalCount: Int,
    val page: Int,
    val pageSize: Int,
    val totalPages: Int
)

/**
 * Paginated response for the films on one release.
 */
@kotlinx.serialization.Serializable
data class PaginatedReleaseFilmsResponse(
    val films: List<ReleaseFilm>,
    val totalCount: Int,
    val page: Int,
    val pageSize: Int,
    val totalPages: Int
)

@kotlinx.serialization.Serializable
data class LinkMovieRequest(
    val movieId: Int,
    val entryLetter: String? = null,
    val alternateTitle: String? = null
)

/**
 * Browse releases with optional filters.
 */
suspend fun fetchReleasesPaginated(
    page: Int = 1,
    pageSize: Int = 24,
    search: String? = null,
    mediaType: String? = null,
    distributor: String? = null,
    location: String? = null,
    collectionsOnly: Boolean = false,
    sortField: String? = null,
    sortDirection: String? = null
): PaginatedReleasesResponse {
    val params = mutableListOf("page=$page", "pageSize=$pageSize")
    search?.let { if (it.isNotBlank()) params.add("search=${encodeURIComponent(it)}") }
    mediaType?.let { if (it.isNotBlank()) params.add("mediaType=${encodeURIComponent(it)}") }
    distributor?.let { if (it.isNotBlank()) params.add("distributor=${encodeURIComponent(it)}") }
    location?.let { if (it.isNotBlank()) params.add("location=${encodeURIComponent(it)}") }
    if (collectionsOnly) params.add("collectionsOnly=true")
    sortField?.let { if (it.isNotBlank()) params.add("sortField=$it") }
    sortDirection?.let { if (it.isNotBlank()) params.add("sortDirection=$it") }

    val response = apiFetch("$API_BASE_URL/releases?" + params.joinToString("&")).await()
    if (!response.ok) {
        throw Exception("Failed to fetch releases: ${response.status} ${response.statusText}")
    }
    return Json.decodeFromString(response.text().await())
}

/**
 * Get a single release with its films.
 */
suspend fun fetchRelease(id: Int): Release {
    val response = apiFetch("$API_BASE_URL/releases/$id").await()
    if (!response.ok) {
        throw Exception("Failed to fetch release: ${response.status} ${response.statusText}")
    }
    return Json.decodeFromString(Release.serializer(), response.text().await())
}

/**
 * Get a page of the films on a release. Large box sets are read a page at a time.
 */
suspend fun fetchReleaseFilms(
    releaseId: Int,
    page: Int = 1,
    pageSize: Int = 24,
    search: String? = null
): PaginatedReleaseFilmsResponse {
    val params = mutableListOf("page=$page", "pageSize=$pageSize")
    search?.let { if (it.isNotBlank()) params.add("search=${encodeURIComponent(it)}") }

    val response = apiFetch("$API_BASE_URL/releases/$releaseId/movies?" + params.joinToString("&")).await()
    if (!response.ok) {
        throw Exception("Failed to fetch films: ${response.status} ${response.statusText}")
    }
    return Json.decodeFromString(response.text().await())
}

/**
 * Find releases to link a movie to.
 */
suspend fun searchReleases(query: String, limit: Int = 20): List<ReleaseSummary> {
    if (query.isBlank()) return emptyList()
    val response = apiFetch("$API_BASE_URL/releases/search?q=${encodeURIComponent(query)}&limit=$limit").await()
    if (!response.ok) return emptyList()
    return Json.decodeFromString(ListSerializer(ReleaseSummary.serializer()), response.text().await())
}

/**
 * The release already recorded under a blu-ray.com URL, or null when it is new.
 */
suspend fun findReleaseByBluRayUrl(url: String): ReleaseSummary? {
    if (url.isBlank()) return null
    val response = apiFetch("$API_BASE_URL/releases/by-bluray-url?url=${encodeURIComponent(url)}").await()
    if (!response.ok) return null
    return Json.decodeFromString(ReleaseSummary.serializer(), response.text().await())
}

suspend fun createRelease(release: Release): Release {
    val response = apiFetch("$API_BASE_URL/releases", RequestInit(
        method = "POST",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(Release.serializer(), release)
    )).await()

    if (!response.ok) {
        throw Exception("Failed to create release: ${response.text().await()}")
    }
    return Json.decodeFromString(Release.serializer(), response.text().await())
}

suspend fun updateRelease(id: Int, release: Release): Release {
    val response = apiFetch("$API_BASE_URL/releases/$id", RequestInit(
        method = "PUT",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(Release.serializer(), release)
    )).await()

    if (!response.ok) {
        throw Exception("Failed to update release: ${response.text().await()}")
    }
    return Json.decodeFromString(Release.serializer(), response.text().await())
}

suspend fun deleteRelease(id: Int): Boolean {
    val response = apiFetch("$API_BASE_URL/releases/$id", RequestInit(method = "DELETE")).await()
    return response.ok
}

/**
 * Put a film on a release.
 */
suspend fun linkMovieToRelease(
    releaseId: Int,
    movieId: Int,
    entryLetter: String? = null,
    alternateTitle: String? = null
): Boolean {
    val response = apiFetch("$API_BASE_URL/releases/$releaseId/movies", RequestInit(
        method = "POST",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(
            LinkMovieRequest.serializer(),
            LinkMovieRequest(movieId, entryLetter, alternateTitle)
        )
    )).await()

    if (!response.ok) {
        throw Exception("Failed to add the film to this release: ${response.text().await()}")
    }
    return true
}

/**
 * Take a film off a release.
 */
suspend fun unlinkMovieFromRelease(releaseId: Int, movieId: Int): Boolean {
    val response = apiFetch(
        "$API_BASE_URL/releases/$releaseId/movies/$movieId",
        RequestInit(method = "DELETE")
    ).await()
    return response.ok
}

// ==================== Watched Entries API ====================

suspend fun fetchWatchedEntriesForMovie(movieId: Int): List<WatchedEntry> {
    val response = apiFetch("$API_BASE_URL/movies/$movieId/watched").await()
    val json = response.text().await()
    return Json.decodeFromString(json)
}

suspend fun createWatchedEntry(movieId: Int, watchedEntry: WatchedEntry): WatchedEntry {
    val response = apiFetch("$API_BASE_URL/movies/$movieId/watched", RequestInit(
        method = "POST",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(WatchedEntry.serializer(), watchedEntry)
    )).await()

    val json = response.text().await()
    return Json.decodeFromString(json)
}

suspend fun updateWatchedEntry(id: Int, watchedEntry: WatchedEntry): WatchedEntry {
    val response = apiFetch("$API_BASE_URL/watched/$id", RequestInit(
        method = "PUT",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(WatchedEntry.serializer(), watchedEntry)
    )).await()

    val json = response.text().await()
    return Json.decodeFromString(json)
}

suspend fun deleteWatchedEntry(id: Int): Boolean {
    val response = apiFetch("$API_BASE_URL/watched/$id", RequestInit(
        method = "DELETE"
    )).await()

    return response.ok
}

// ==================== Genre/Subgenre API ====================

@kotlinx.serialization.Serializable
data class GenreResponse(
    val id: Int,
    val name: String
)

@kotlinx.serialization.Serializable
data class SubgenreResponse(
    val id: Int,
    val name: String
)

suspend fun fetchAllGenres(): List<GenreResponse> {
    val response = apiFetch("$API_BASE_URL/genres").await()
    val json = response.text().await()
    return Json.decodeFromString(json)
}

suspend fun fetchAllSubgenres(): List<SubgenreResponse> {
    val response = apiFetch("$API_BASE_URL/subgenres").await()
    val json = response.text().await()
    return Json.decodeFromString(json)
}

suspend fun createGenre(name: String): GenreResponse {
    val response = apiFetch("$API_BASE_URL/genres", RequestInit(
        method = "POST",
        headers = js("({'Content-Type': 'application/json'})"),
        body = """{"name": "$name"}"""
    )).await()

    val json = response.text().await()
    return Json.decodeFromString(json)
}

suspend fun createSubgenre(name: String): SubgenreResponse {
    val response = apiFetch("$API_BASE_URL/subgenres", RequestInit(
        method = "POST",
        headers = js("({'Content-Type': 'application/json'})"),
        body = """{"name": "$name"}"""
    )).await()

    val json = response.text().await()
    return Json.decodeFromString(json)
}

// ==================== Collection API ====================

@kotlinx.serialization.Serializable
data class CollectionResponse(
    val id: Int,
    val name: String,
    val description: String? = null
)

@kotlinx.serialization.Serializable
private data class CollectionRequestBody(
    val name: String,
    val description: String? = null
)

suspend fun fetchAllCollections(): List<CollectionResponse> {
    val response = apiFetch("$API_BASE_URL/collections").await()
    val json = response.text().await()
    return Json.decodeFromString(json)
}

suspend fun createCollection(name: String, description: String? = null): CollectionResponse {
    val response = apiFetch("$API_BASE_URL/collections", RequestInit(
        method = "POST",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(CollectionRequestBody.serializer(), CollectionRequestBody(name, description))
    )).await()

    if (!response.ok) {
        val errorText = response.text().await()
        throw Exception("Failed to create collection: $errorText")
    }

    val json = response.text().await()
    return Json.decodeFromString(json)
}

// ==================== Distributor API ====================

@kotlinx.serialization.Serializable
data class DistributorResponse(
    val id: Int,
    val name: String
)

suspend fun fetchAllDistributors(): List<DistributorResponse> {
    val response = apiFetch("$API_BASE_URL/distributors").await()
    val json = response.text().await()
    return Json.decodeFromString(json)
}

/**
 * Every shop a price was seen at or a purchase was made from, for the store
 * pickers. Same lookup table the Manage Categories "Stores" tab edits.
 */
suspend fun fetchAllStores(): List<String> {
    val response = apiFetch("$API_BASE_URL/stores").await()
    if (!response.ok) throw Exception("Failed to load stores: ${response.errorMessage()}")
    return Json.decodeFromString<List<DistributorResponse>>(response.text().await()).map { it.name }
}

/**
 * The store list, held here because the forms that name a store (logging a
 * price, adding a link, recording a purchase) render synchronously inside HTML
 * builders and so cannot fetch it themselves. Pages that show one of those
 * forms load it first with [ensureLoaded].
 */
object StoreOptions {
    var names: List<String> = emptyList()
        private set

    /** Load the list if it has not been loaded yet. A failure leaves it empty. */
    suspend fun ensureLoaded() {
        if (names.isNotEmpty()) return
        reload()
    }

    /** Re-read the list, after a store has been added or renamed. */
    suspend fun reload() {
        names = runCatching { fetchAllStores() }.getOrDefault(names)
    }
}

suspend fun createDistributor(name: String): DistributorResponse {
    val response = apiFetch("$API_BASE_URL/distributors", RequestInit(
        method = "POST",
        headers = js("({'Content-Type': 'application/json'})"),
        body = """{"name": "$name"}"""
    )).await()

    val json = response.text().await()
    return Json.decodeFromString(json)
}

// ==================== Category Management API ====================

@kotlinx.serialization.Serializable
data class CategoryEntryResponse(
    val id: Int,
    val name: String,
    val description: String? = null,
    val usageCount: Int = 0
)

/**
 * Result of creating, renaming, or merging a category entry. When [merged] is
 * true the edit folded two entries into [entry].
 */
@kotlinx.serialization.Serializable
data class CategorySaveResponse(
    val entry: CategoryEntryResponse,
    val merged: Boolean = false,
    val mergedName: String? = null,
    val moviesUpdated: Int = 0
)

@kotlinx.serialization.Serializable
data class CategoryTypeSummary(
    val type: String,
    val label: String,
    val entryCount: Int
)

@kotlinx.serialization.Serializable
private data class CategoryRequestBody(
    val name: String,
    val description: String? = null
)

@kotlinx.serialization.Serializable
private data class CategoryMergeRequestBody(
    val sourceIds: List<Int>,
    val targetId: Int
)

/**
 * Get the available category types and how many entries each one holds.
 */
suspend fun fetchCategoryTypes(): List<CategoryTypeSummary> {
    val response = apiFetch("$API_BASE_URL/categories").await()
    if (!response.ok) {
        throw Exception("Failed to load category types: ${response.text().await()}")
    }
    return Json.decodeFromString(response.text().await())
}

/**
 * Get every entry of a category (genres, subgenres, collections, distributors,
 * themes, countries) along with how many movies use it.
 */
suspend fun fetchCategoryEntries(type: String): List<CategoryEntryResponse> {
    val response = apiFetch("$API_BASE_URL/categories/$type").await()
    if (!response.ok) {
        throw Exception("Failed to load $type: ${response.text().await()}")
    }
    return Json.decodeFromString(response.text().await())
}

suspend fun createCategoryEntry(type: String, name: String, description: String? = null): CategorySaveResponse {
    val response = apiFetch("$API_BASE_URL/categories/$type", RequestInit(
        method = "POST",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(CategoryRequestBody.serializer(), CategoryRequestBody(name, description))
    )).await()

    if (!response.ok) {
        throw Exception(response.categoryErrorMessage())
    }

    return Json.decodeFromString(CategorySaveResponse.serializer(), response.text().await())
}

/**
 * Rename an entry, which updates every movie that references it. Set
 * [allowMerge] to fold it into an existing entry that already has that name.
 */
suspend fun renameCategoryEntry(
    type: String,
    id: Int,
    name: String,
    description: String? = null,
    allowMerge: Boolean = false
): CategorySaveResponse {
    val response = apiFetch("$API_BASE_URL/categories/$type/$id?allowMerge=$allowMerge", RequestInit(
        method = "PUT",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(CategoryRequestBody.serializer(), CategoryRequestBody(name, description))
    )).await()

    if (!response.ok) {
        throw Exception(response.categoryErrorMessage())
    }

    return Json.decodeFromString(CategorySaveResponse.serializer(), response.text().await())
}

/**
 * Fold entries into a single surviving entry.
 */
suspend fun mergeCategoryEntries(type: String, sourceIds: List<Int>, targetId: Int): CategorySaveResponse {
    val response = apiFetch("$API_BASE_URL/categories/$type/merge", RequestInit(
        method = "POST",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(
            CategoryMergeRequestBody.serializer(),
            CategoryMergeRequestBody(sourceIds, targetId)
        )
    )).await()

    if (!response.ok) {
        throw Exception(response.categoryErrorMessage())
    }

    return Json.decodeFromString(CategorySaveResponse.serializer(), response.text().await())
}

suspend fun deleteCategoryEntry(type: String, id: Int): Boolean {
    val response = apiFetch("$API_BASE_URL/categories/$type/$id", RequestInit(
        method = "DELETE"
    )).await()

    return response.ok
}

/**
 * Pull the "error" field out of a failed category response, falling back to the
 * raw body when it is not shaped as expected.
 */
private suspend fun Response.categoryErrorMessage(): String {
    val body = text().await()
    return try {
        Json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.content ?: body
    } catch (e: Exception) {
        body
    }
}

// ==================== Scraping API ====================

@kotlinx.serialization.Serializable
data class ScrapeRequest(val url: String)

@kotlinx.serialization.Serializable
data class ScrapeResponse(
    val success: Boolean,
    val movie: MovieMetadata? = null,
    val exists: Boolean = false,
    val existingMovieId: Int? = null,
    val error: String? = null
)

/**
 * Scrape movie data from a Letterboxd URL.
 * Returns scraped movie data or error information if the movie already exists.
 */
suspend fun scrapeLetterboxdUrl(url: String): ScrapeResponse {
    val response = apiFetch("$API_BASE_URL/movies/scrape", RequestInit(
        method = "POST",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(ScrapeRequest.serializer(), ScrapeRequest(url))
    )).await()

    val json = response.text().await()
    return Json.decodeFromString(ScrapeResponse.serializer(), json)
}

@kotlinx.serialization.Serializable
data class BluRayScrapeRequest(val url: String)

@kotlinx.serialization.Serializable
data class PhysicalMediaScrapeResponse(
    val success: Boolean,
    val physicalMedia: PhysicalMedia? = null,
    // Set when this URL is already recorded, so the form can offer to link that
    // release instead of entering it a second time.
    val existingRelease: ReleaseSummary? = null,
    val prices: BluRayPrices? = null,
    val error: String? = null
)

/**
 * Scrape physical media details from a blu-ray.com release URL.
 * Returns a preview PhysicalMedia (no id) used to prefill the form.
 */
suspend fun scrapeBluRayUrl(url: String): PhysicalMediaScrapeResponse {
    val response = apiFetch("$API_BASE_URL/physical-media/scrape", RequestInit(
        method = "POST",
        headers = js("({'Content-Type': 'application/json'})"),
        body = Json.encodeToString(BluRayScrapeRequest.serializer(), BluRayScrapeRequest(url))
    )).await()

    val json = response.text().await()
    return Json.decodeFromString(PhysicalMediaScrapeResponse.serializer(), json)
}

// ==================== Random Movie Picker API ====================

/**
 * Get all unique countries for filtering.
 */
suspend fun fetchAllCountries(): List<String> {
    val response = apiFetch("$API_BASE_URL/movies/countries").await()
    val json = response.text().await()
    return Json.decodeFromString(json)
}

/**
 * Get all unique media types for filtering.
 */
suspend fun fetchAllMediaTypes(): List<String> {
    val response = apiFetch("$API_BASE_URL/movies/media-types").await()
    val json = response.text().await()
    return Json.decodeFromString(json)
}

/**
 * Get a random unwatched movie with optional filters.
 * Supports multiple values per filter (OR logic within each filter type).
 */
suspend fun fetchRandomUnwatchedMovie(
    genres: Set<String> = emptySet(),
    subgenres: Set<String> = emptySet(),
    collections: Set<String> = emptySet(),
    countries: Set<String> = emptySet(),
    mediaTypes: Set<String> = emptySet()
): MovieMetadata? {
    val params = mutableListOf<String>()
    // Pass all selected values as repeated query parameters
    genres.forEach { params.add("genre=${encodeURIComponent(it)}") }
    subgenres.forEach { params.add("subgenre=${encodeURIComponent(it)}") }
    collections.forEach { params.add("collection=${encodeURIComponent(it)}") }
    countries.forEach { params.add("country=${encodeURIComponent(it)}") }
    mediaTypes.forEach { params.add("mediaType=${encodeURIComponent(it)}") }
    
    val queryString = if (params.isNotEmpty()) "?" + params.joinToString("&") else ""
    val response = apiFetch("$API_BASE_URL/movies/random$queryString").await()
    
    if (!response.ok) return null
    
    val json = response.text().await()
    return Json.decodeFromString(MovieMetadata.serializer(), json)
}

@kotlinx.serialization.Serializable
data class CountResponse(val count: Int)

/**
 * Get count of unwatched movies matching filters.
 * Supports multiple values per filter (OR logic within each filter type).
 */
suspend fun fetchUnwatchedMovieCount(
    genres: Set<String> = emptySet(),
    subgenres: Set<String> = emptySet(),
    collections: Set<String> = emptySet(),
    countries: Set<String> = emptySet(),
    mediaTypes: Set<String> = emptySet()
): Int {
    val params = mutableListOf<String>()
    // Pass all selected values as repeated query parameters
    genres.forEach { params.add("genre=${encodeURIComponent(it)}") }
    subgenres.forEach { params.add("subgenre=${encodeURIComponent(it)}") }
    collections.forEach { params.add("collection=${encodeURIComponent(it)}") }
    countries.forEach { params.add("country=${encodeURIComponent(it)}") }
    mediaTypes.forEach { params.add("mediaType=${encodeURIComponent(it)}") }
    
    val queryString = if (params.isNotEmpty()) "?" + params.joinToString("&") else ""
    val response = apiFetch("$API_BASE_URL/movies/random/count$queryString").await()
    
    val json = response.text().await()
    val result: CountResponse = Json.decodeFromString(json)
    return result.count
}

@kotlinx.serialization.Serializable
data class PhysicalMediaCoverageResponse(
    val totalMovies: Int,
    val moviesWithPhysicalMedia: Int
)

/**
 * Get how many movies in the whole collection have at least one physical media entry.
 */
suspend fun fetchPhysicalMediaCoverage(): PhysicalMediaCoverageResponse {
    val response = apiFetch("$API_BASE_URL/movies/stats/physical-media").await()
    if (!response.ok) {
        throw Exception("Failed to fetch physical media coverage: ${response.status} ${response.statusText}")
    }
    val json = response.text().await()
    return Json.decodeFromString(json)
}

// ==================== Wishlist API ====================

@kotlinx.serialization.Serializable
data class WishlistListResponse(
    val items: List<WishlistItem>,
    val totalCount: Int,
    val mediaTypes: List<String> = emptyList(),
    val distributors: List<String> = emptyList(),
    val tags: List<String> = emptyList()
)

@kotlinx.serialization.Serializable
data class WishlistImportResponse(
    val success: Boolean,
    val item: WishlistItem? = null,
    val existingItem: WishlistItem? = null,
    val existingRelease: ReleaseSummary? = null,
    val prices: BluRayPrices? = null,
    val error: String? = null
)

@kotlinx.serialization.Serializable
data class WishlistMoviesRequest(val movieIds: List<Int>)

/** What one price source said during a refresh. */
@kotlinx.serialization.Serializable
data class SourceRefreshResult(
    val source: String,
    val success: Boolean,
    val price: Double? = null,
    val observationsAdded: Int = 0,
    val error: String? = null
)

@kotlinx.serialization.Serializable
data class PriceRefreshResponse(
    val success: Boolean,
    val item: WishlistItem? = null,
    val prices: BluRayPrices? = null,
    val observationsAdded: Int = 0,
    val sources: List<SourceRefreshResult> = emptyList(),
    val error: String? = null
)

@kotlinx.serialization.Serializable
data class VendorLinkRequest(
    val url: String,
    val vendor: String? = null,
    val price: Double? = null
)

@kotlinx.serialization.Serializable
data class VendorSearchResponse(
    val query: String,
    val candidates: List<VendorCandidate> = emptyList(),
    val storesSearched: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
    val error: String? = null
)

/**
 * How far a background "refresh all prices" pass has got. [total] and
 * [completed] count pages, which is what the time is spent on; [checkedItems]
 * counts the things the user asked about.
 */
@kotlinx.serialization.Serializable
data class RefreshProgressResponse(
    val jobId: Long,
    val total: Int,
    val completed: Int,
    val checkedItems: Int,
    val failed: Int,
    val priceChanges: Int,
    val skipped: Int,
    val lastSource: String? = null,
    val done: Boolean,
    val alreadyRunning: Boolean = false,
    val errors: List<String> = emptyList()
)

@kotlinx.serialization.Serializable
data class BulkPriceRefreshResponse(
    val checked: Int,
    val failed: Int,
    val priceChanges: Int,
    val skipped: Int = 0,
    val errors: List<String> = emptyList()
)

@kotlinx.serialization.Serializable
data class SettingsResponse(
    val defaultTaxRate: Double,
    val wishlistPriceRefreshHours: Double = 0.0
)

private val jsonHeaders: dynamic get() = js("({'Content-Type': 'application/json'})")

private suspend fun Response.errorMessage(): String {
    val body = runCatching { text().await() }.getOrNull()
    val fromBody = body?.let { runCatching { Json.parseToJsonElement(it).jsonObject["error"]?.jsonPrimitive?.contentOrNull }.getOrNull() }
    return fromBody ?: "$status $statusText"
}

/**
 * Client settings, such as the default sales tax rate for the purchase form.
 */
suspend fun fetchSettings(): SettingsResponse {
    val response = apiFetch("$API_BASE_URL/settings").await()
    if (!response.ok) throw Exception("Failed to fetch settings: ${response.errorMessage()}")
    return Json.decodeFromString(SettingsResponse.serializer(), response.text().await())
}

/**
 * Every wishlist item matching the filters, plus the values in use for the
 * filter dropdowns.
 */
suspend fun fetchWishlist(
    search: String? = null,
    status: WishlistStatus? = null,
    mediaType: String? = null,
    distributor: String? = null,
    tag: String? = null,
    priority: WishlistPriority? = null,
    atTarget: Boolean = false,
    inStock: Boolean = false,
    sortField: String = "date_added",
    sortDirection: String = "desc"
): WishlistListResponse {
    val params = mutableListOf("sortField=$sortField", "sortDirection=$sortDirection")
    search?.takeIf { it.isNotBlank() }?.let { params.add("search=${encodeURIComponent(it)}") }
    status?.let { params.add("status=${it.name}") }
    mediaType?.takeIf { it.isNotBlank() }?.let { params.add("mediaType=${encodeURIComponent(it)}") }
    distributor?.takeIf { it.isNotBlank() }?.let { params.add("distributor=${encodeURIComponent(it)}") }
    tag?.takeIf { it.isNotBlank() }?.let { params.add("tag=${encodeURIComponent(it)}") }
    priority?.let { params.add("priority=${it.name}") }
    if (atTarget) params.add("atTarget=true")
    if (inStock) params.add("inStock=true")

    val response = apiFetch("$API_BASE_URL/wishlist?" + params.joinToString("&")).await()
    if (!response.ok) throw Exception("Failed to fetch wishlist: ${response.errorMessage()}")
    return Json.decodeFromString(WishlistListResponse.serializer(), response.text().await())
}

suspend fun fetchWishlistSummary(): WishlistSummary {
    val response = apiFetch("$API_BASE_URL/wishlist/summary").await()
    if (!response.ok) throw Exception("Failed to fetch wishlist summary: ${response.errorMessage()}")
    return Json.decodeFromString(WishlistSummary.serializer(), response.text().await())
}

suspend fun fetchWishlistItem(id: Int): WishlistItem {
    val response = apiFetch("$API_BASE_URL/wishlist/$id").await()
    if (!response.ok) throw Exception("Failed to fetch wishlist item: ${response.errorMessage()}")
    return Json.decodeFromString(WishlistItem.serializer(), response.text().await())
}

/**
 * Wishlist a blu-ray.com release. The response reports an existing wishlist
 * item or owned release instead of creating a duplicate.
 */
suspend fun importWishlistItem(request: WishlistImportRequest): WishlistImportResponse {
    val response = apiFetch("$API_BASE_URL/wishlist/import", RequestInit(
        method = "POST",
        headers = jsonHeaders,
        body = Json.encodeToString(WishlistImportRequest.serializer(), request)
    )).await()
    return Json.decodeFromString(WishlistImportResponse.serializer(), response.text().await())
}

suspend fun createWishlistItem(item: WishlistItem): WishlistItem {
    val response = apiFetch("$API_BASE_URL/wishlist", RequestInit(
        method = "POST",
        headers = jsonHeaders,
        body = Json.encodeToString(WishlistItem.serializer(), item)
    )).await()
    if (!response.ok) throw Exception("Failed to create wishlist item: ${response.errorMessage()}")
    return Json.decodeFromString(WishlistItem.serializer(), response.text().await())
}

suspend fun updateWishlistItem(id: Int, item: WishlistItem): WishlistItem {
    val response = apiFetch("$API_BASE_URL/wishlist/$id", RequestInit(
        method = "PUT",
        headers = jsonHeaders,
        body = Json.encodeToString(WishlistItem.serializer(), item)
    )).await()
    if (!response.ok) throw Exception("Failed to update wishlist item: ${response.errorMessage()}")
    return Json.decodeFromString(WishlistItem.serializer(), response.text().await())
}

suspend fun deleteWishlistItem(id: Int): Boolean {
    val response = apiFetch("$API_BASE_URL/wishlist/$id", RequestInit(method = "DELETE")).await()
    return response.ok
}

suspend fun setWishlistItemMovies(id: Int, movieIds: List<Int>): WishlistItem {
    val response = apiFetch("$API_BASE_URL/wishlist/$id/movies", RequestInit(
        method = "PUT",
        headers = jsonHeaders,
        body = Json.encodeToString(WishlistMoviesRequest.serializer(), WishlistMoviesRequest(movieIds))
    )).await()
    if (!response.ok) throw Exception("Failed to update films: ${response.errorMessage()}")
    return Json.decodeFromString(WishlistItem.serializer(), response.text().await())
}

/**
 * Move an item to a new status. Reaching OWNED creates or joins a release.
 */
suspend fun transitionWishlistItem(id: Int, request: WishlistTransitionRequest): WishlistItem {
    val response = apiFetch("$API_BASE_URL/wishlist/$id/status", RequestInit(
        method = "POST",
        headers = jsonHeaders,
        body = Json.encodeToString(WishlistTransitionRequest.serializer(), request)
    )).await()
    if (!response.ok) throw Exception("Failed to update status: ${response.errorMessage()}")
    return Json.decodeFromString(WishlistItem.serializer(), response.text().await())
}

/** Put several items on one order, with tax and shipping entered once. */
suspend fun createWishlistOrder(request: WishlistOrderRequest): WishlistOrderResponse {
    val response = apiFetch("$API_BASE_URL/wishlist/orders", RequestInit(
        method = "POST",
        headers = jsonHeaders,
        body = Json.encodeToString(WishlistOrderRequest.serializer(), request)
    )).await()
    if (!response.ok) throw Exception("Failed to record the order: ${response.errorMessage()}")
    return Json.decodeFromString(WishlistOrderResponse.serializer(), response.text().await())
}

suspend fun fetchOrder(id: Int): Order {
    val response = apiFetch("$API_BASE_URL/orders/$id").await()
    if (!response.ok) throw Exception("Failed to fetch the order: ${response.errorMessage()}")
    return Json.decodeFromString(Order.serializer(), response.text().await())
}

/** Replace an order's shared fields, and its lines' subtotals and tracking URLs. */
suspend fun updateOrder(id: Int, order: Order): Order {
    val response = apiFetch("$API_BASE_URL/orders/$id", RequestInit(
        method = "PUT",
        headers = jsonHeaders,
        body = Json.encodeToString(Order.serializer(), order)
    )).await()
    if (!response.ok) throw Exception("Failed to update the order: ${response.errorMessage()}")
    return Json.decodeFromString(Order.serializer(), response.text().await())
}

/** Move several items to one status at once; nothing changes if any of them fails. */
suspend fun bulkTransitionWishlistItems(request: WishlistBulkTransitionRequest): List<WishlistItem> {
    val response = apiFetch("$API_BASE_URL/wishlist/bulk-status", RequestInit(
        method = "POST",
        headers = jsonHeaders,
        body = Json.encodeToString(WishlistBulkTransitionRequest.serializer(), request)
    )).await()
    if (!response.ok) throw Exception("Failed to update the items: ${response.errorMessage()}")
    return Json.decodeFromString(WishlistBulkTransitionResponse.serializer(), response.text().await()).items
}

suspend fun addWishlistPriceObservation(id: Int, observation: PriceObservation): WishlistItem {
    val response = apiFetch("$API_BASE_URL/wishlist/$id/prices", RequestInit(
        method = "POST",
        headers = jsonHeaders,
        body = Json.encodeToString(PriceObservation.serializer(), observation)
    )).await()
    if (!response.ok) throw Exception("Failed to log price: ${response.errorMessage()}")
    return Json.decodeFromString(WishlistItem.serializer(), response.text().await())
}

/** Correct a price that was logged by hand. Scraped prices cannot be edited. */
suspend fun updateWishlistPriceObservation(
    id: Int,
    observationId: Int,
    observation: PriceObservation
): WishlistItem {
    val response = apiFetch("$API_BASE_URL/wishlist/$id/prices/$observationId", RequestInit(
        method = "PUT",
        headers = jsonHeaders,
        body = Json.encodeToString(PriceObservation.serializer(), observation)
    )).await()
    if (!response.ok) throw Exception("Failed to update the price: ${response.errorMessage()}")
    return Json.decodeFromString(WishlistItem.serializer(), response.text().await())
}

suspend fun deleteWishlistPriceObservation(id: Int, observationId: Int): Boolean {
    val response = apiFetch("$API_BASE_URL/wishlist/$id/prices/$observationId", RequestInit(method = "DELETE")).await()
    return response.ok
}

suspend fun refreshWishlistItemPrice(id: Int): PriceRefreshResponse {
    val response = apiFetch("$API_BASE_URL/wishlist/$id/refresh-price", RequestInit(method = "POST")).await()
    return Json.decodeFromString(PriceRefreshResponse.serializer(), response.text().await())
}

/**
 * Look for this item at the stores that can be searched. Defaults to the
 * item's own title when [query] is blank.
 */
suspend fun searchVendorCandidates(id: Int, query: String? = null): VendorSearchResponse {
    val suffix = query?.trim()?.takeIf { it.isNotEmpty() }?.let { "?q=${encodeURIComponent(it)}" } ?: ""
    val response = apiFetch("$API_BASE_URL/wishlist/$id/vendor-search$suffix").await()
    if (!response.ok) throw Exception("Failed to search stores: ${response.errorMessage()}")
    return Json.decodeFromString(VendorSearchResponse.serializer(), response.text().await())
}

/**
 * Start tracking this item at a store product page, and read its price now.
 *
 * A store with a reader of its own is identified from the URL server-side and
 * names itself. Anywhere else, [vendor] is the name to file it under and
 * [price] is what it is asking, used when the page publishes nothing readable.
 */
suspend fun addWishlistVendorLink(
    id: Int,
    url: String,
    vendor: String? = null,
    price: Double? = null
): WishlistItem {
    val response = apiFetch("$API_BASE_URL/wishlist/$id/vendor-links", RequestInit(
        method = "POST",
        headers = jsonHeaders,
        body = Json.encodeToString(VendorLinkRequest.serializer(), VendorLinkRequest(url, vendor, price))
    )).await()
    if (!response.ok) throw Exception("Failed to link the store: ${response.errorMessage()}")
    return Json.decodeFromString(WishlistItem.serializer(), response.text().await())
}

suspend fun deleteWishlistVendorLink(id: Int, linkId: Int): WishlistItem {
    val response = apiFetch("$API_BASE_URL/wishlist/$id/vendor-links/$linkId", RequestInit(method = "DELETE")).await()
    if (!response.ok) throw Exception("Failed to remove the store: ${response.errorMessage()}")
    return Json.decodeFromString(WishlistItem.serializer(), response.text().await())
}

/**
 * Re-scrape every wanted or ordered item. Items checked in the last hour are
 * skipped unless [force] is set.
 */
suspend fun refreshAllWishlistPrices(force: Boolean = false): BulkPriceRefreshResponse {
    val url = "$API_BASE_URL/wishlist/refresh-prices" + if (force) "?force=true" else ""
    val response = apiFetch(url, RequestInit(method = "POST")).await()
    if (!response.ok) throw Exception("Failed to refresh prices: ${response.errorMessage()}")
    return Json.decodeFromString(BulkPriceRefreshResponse.serializer(), response.text().await())
}

/**
 * Begin a refresh pass in the background and return its starting progress.
 * A pass already running is returned rather than a second one started.
 */
suspend fun startWishlistPriceRefresh(force: Boolean = false): RefreshProgressResponse {
    val url = "$API_BASE_URL/wishlist/refresh-prices/start" + if (force) "?force=true" else ""
    val response = apiFetch(url, RequestInit(method = "POST")).await()
    if (!response.ok) throw Exception("Failed to start the refresh: ${response.errorMessage()}")
    return Json.decodeFromString(RefreshProgressResponse.serializer(), response.text().await())
}

/** How far the running (or last) refresh pass got, or null if there was none. */
suspend fun fetchWishlistPriceRefreshProgress(): RefreshProgressResponse? {
    val response = apiFetch("$API_BASE_URL/wishlist/refresh-prices/progress").await()
    if (response.status == 404.toShort()) return null
    if (!response.ok) throw Exception("Failed to read refresh progress: ${response.errorMessage()}")
    return Json.decodeFromString(RefreshProgressResponse.serializer(), response.text().await())
}

// ==================== Purchase API ====================

suspend fun fetchReleasePurchase(releaseId: Int): Purchase? {
    val response = apiFetch("$API_BASE_URL/releases/$releaseId/purchase").await()
    if (response.status.toInt() == 404) return null
    if (!response.ok) throw Exception("Failed to fetch purchase: ${response.errorMessage()}")
    return Json.decodeFromString(Purchase.serializer(), response.text().await())
}

suspend fun saveReleasePurchase(releaseId: Int, purchase: Purchase): Purchase {
    val response = apiFetch("$API_BASE_URL/releases/$releaseId/purchase", RequestInit(
        method = "PUT",
        headers = jsonHeaders,
        body = Json.encodeToString(Purchase.serializer(), purchase)
    )).await()
    if (!response.ok) throw Exception("Failed to save purchase: ${response.errorMessage()}")
    return Json.decodeFromString(Purchase.serializer(), response.text().await())
}

suspend fun deleteReleasePurchase(releaseId: Int): Boolean {
    val response = apiFetch("$API_BASE_URL/releases/$releaseId/purchase", RequestInit(method = "DELETE")).await()
    return response.ok
}

private fun encodeURIComponent(s: String): String = js("encodeURIComponent(s)") as String
