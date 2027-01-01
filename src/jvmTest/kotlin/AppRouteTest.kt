package org.btmonier

import kotlin.test.Test
import kotlin.test.assertEquals

class AppRouteTest {

    @Test
    fun `every page survives a round trip through its address`() {
        val routes = listOf(
            AppRoute.Films, AppRoute.Releases, AppRoute.OneRelease(42), AppRoute.Wishlist, AppRoute.Random
        )
        routes.forEach { assertEquals(it, AppRoute.parse(it.hash)) }
        assertEquals(routes.size, routes.map { it.hash }.toSet().size)
    }

    @Test
    fun `addresses read the way they are documented`() {
        assertEquals("#/films", AppRoute.Films.hash)
        assertEquals("#/releases/42", AppRoute.OneRelease(42).hash)
    }

    @Test
    fun `no address is the film page`() {
        listOf("", "#", "#/").forEach { assertEquals(AppRoute.Films, AppRoute.parse(it)) }
    }

    @Test
    fun `an unknown address is the film page`() {
        listOf("#/nowhere", "#/wishlist/3", "#/films/3", "#/releasesx").forEach {
            assertEquals(AppRoute.Films, AppRoute.parse(it), it)
        }
    }

    @Test
    fun `a malformed release id is the film page`() {
        listOf("#/releases/abc", "#/releases/0", "#/releases/-4", "#/releases/4/5", "#/releases/99999999999").forEach {
            assertEquals(AppRoute.Films, AppRoute.parse(it), it)
        }
    }

    @Test
    fun `a trailing slash is ignored`() {
        assertEquals(AppRoute.Releases, AppRoute.parse("#/releases/"))
        assertEquals(AppRoute.OneRelease(7), AppRoute.parse("#/releases/7/"))
    }
}
