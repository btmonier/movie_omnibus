package org.btmonier

/**
 * The pages that have an address of their own, kept in the part of the URL
 * after the `#`. That part never reaches the server, so no page needs a route
 * there.
 */
sealed class AppRoute(val path: String) {
    data object Films : AppRoute("films")
    data object Releases : AppRoute("releases")
    data class OneRelease(val id: Int) : AppRoute("releases/$id")
    data object Wishlist : AppRoute("wishlist")
    data object Random : AppRoute("random")

    /** What goes in the address bar, e.g. `#/releases/12`. */
    val hash: String get() = "#/$path"

    companion object {
        // Not a stored list: this companion can be set up before the pages themselves are
        private val pages get() = listOf(Films, Releases, Wishlist, Random)

        /** The page a URL's hash names. Anything unrecognised is the film page, which is where the app opens. */
        fun parse(hash: String): AppRoute {
            val path = hash.removePrefix("#").trim('/')
            pages.firstOrNull { it.path == path }?.let { return it }
            val releaseId = path.removePrefix("releases/").takeIf { it != path }?.toIntOrNull()
            return if (releaseId != null && releaseId > 0) OneRelease(releaseId) else Films
        }
    }
}
