package org.btmonier

import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.MutationObserver
import org.w3c.dom.MutationObserverInit
import org.w3c.dom.PopStateEvent
import org.w3c.dom.asList
import org.w3c.dom.events.MouseEvent
import org.w3c.dom.events.MouseEventInit
import kotlin.js.Date

/** Every dialog's outermost element carries this class. */
private const val OVERLAY_SELECTOR = ".app-overlay"

/** On the root element while a dialog is open; app.css uses it to hold the page behind still. */
private const val OVERLAY_OPEN_CLASS = "overlay-open"

/** How long to keep trying to put a page back where it was scrolled to while its data loads. */
private const val SCROLL_RESTORE_MS = 5000
private const val SCROLL_RESTORE_STEP_MS = 50

/** How many steps in a row the position has to hold before it counts as restored. */
private const val SCROLL_SETTLED_STEPS = 10

/**
 * The browser's Back and Forward buttons, for an app that never loads a second
 * page. Two things are recorded as history entries:
 *
 * - **Pages.** [open] adds one per page, and Back shows the page before it,
 *   scrolled to where it was left.
 * - **Dialogs.** Each open dialog gets an entry above its page's, so Back closes
 *   the topmost dialog instead of leaving the page. Dialogs know nothing about
 *   this: a [MutationObserver] notices them by class, and Back closes one by
 *   clicking its backdrop, which every dialog already handles.
 *
 * Closing a dialog by its own buttons leaves its entry behind, because removing
 * it means an asynchronous `history.back()` that would race with whatever the
 * dialog does next. A leftover entry is used by the next dialog to open,
 * replaced by the next page to open, or stepped over by Back.
 */
internal object PageHistory {
    /**
     * What is stored on a history entry. [page] is shared by a page's own entry
     * and those of its dialogs, [depth] is how many dialogs deep the entry is,
     * and [cameFrom] is the path of the page Back leads to, if it is one of ours.
     */
    private data class Entry(val page: String, val depth: Int, val cameFrom: String?) {
        override fun toString() = "$page|$depth|${cameFrom.orEmpty()}"

        companion object {
            fun parse(state: Any?): Entry? {
                val parts = (state as? String)?.split("|")?.takeIf { it.size == 3 } ?: return null
                return Entry(parts[0], parts[1].toIntOrNull() ?: return null, parts[2].ifEmpty { null })
            }
        }
    }

    private lateinit var entry: Entry
    private lateinit var showPage: (AppRoute) -> Unit
    private val scrollPositions = mutableMapOf<String, Double>()
    private var afterBack: (() -> Unit)? = null
    private var lastPageKey = 0.0

    lateinit var route: AppRoute
        private set

    /** Identifies this visit to the page, so something slow can tell whether it is still wanted. */
    val pageKey: String get() = entry.page

    /** The page Back leads to, or null when it would leave the app. */
    val cameFrom: AppRoute? get() = entry.cameFrom?.let { AppRoute.parse(it) }

    /** Begin on the page the address names. [showPage] draws a page whenever Back or Forward lands on it. */
    fun start(container: Element, showPage: (AppRoute) -> Unit) {
        this.showPage = showPage
        window.history.asDynamic().scrollRestoration = "manual"
        route = AppRoute.parse(window.location.hash)
        // A reload keeps the entry's state
        entry = Entry.parse(window.history.state) ?: Entry(newPageKey(), 0, null)
        window.history.replaceState(entry.toString(), "", route.hash)

        window.addEventListener("popstate", { event -> onPop((event as PopStateEvent).state) })
        val observer = MutationObserver { _, _ -> syncOverlays() }
        observer.observe(container, MutationObserverInit(childList = true))
        document.body?.let { observer.observe(it, MutationObserverInit(childList = true)) }
    }

    /** Record a move to [next]. The caller draws it. */
    fun open(next: AppRoute) {
        if (next != route) {
            scrollPositions[entry.page] = window.scrollY
            val leftover = entry.depth > 0
            entry = Entry(newPageKey(), 0, route.path)
            route = next
            if (leftover) {
                window.history.replaceState(entry.toString(), "", next.hash)
            } else {
                window.history.pushState(entry.toString(), "", next.hash)
            }
        }
        window.scrollTo(0.0, 0.0)
    }

    /**
     * Go back a page, then run [then]. [fallback] is shown instead when this page
     * was opened directly from its address, and Back would leave the app.
     */
    fun back(fallback: AppRoute, then: (() -> Unit)? = null) {
        if (entry.cameFrom != null) {
            afterBack = then
            window.history.back()
        } else {
            entry = Entry(newPageKey(), 0, null)
            route = fallback
            window.history.replaceState(entry.toString(), "", fallback.hash)
            window.scrollTo(0.0, 0.0)
            showPage(fallback)
            then?.invoke()
        }
    }

    private fun onPop(state: Any?) {
        val landed = Entry.parse(state)
        if (landed != null && landed.page == entry.page) {
            val goingBack = landed.depth < entry.depth
            entry = landed
            if (goingBack) closeOverlaysAbove(landed.depth)
            return
        }

        closeOverlaysAbove(0, stepOver = false)
        scrollPositions[entry.page] = window.scrollY
        // No state means the address was edited by hand, which adds an entry of its own
        entry = landed ?: Entry(newPageKey(), 0, route.path)
        route = AppRoute.parse(window.location.hash)
        if (landed == null) window.history.replaceState(entry.toString(), "", route.hash)

        window.scrollTo(0.0, 0.0)
        showPage(route)
        scrollPositions[entry.page]?.let { restoreScroll(it) }
        afterBack?.invoke()
        afterBack = null
    }

    /** Close dialogs until [depth] are left. With none to close, the entry was a leftover: [stepOver] it. */
    private fun closeOverlaysAbove(depth: Int, stepOver: Boolean = true) {
        var open = overlays()
        if (open.size <= depth) {
            if (stepOver) window.history.back()
            return
        }
        while (open.size > depth) {
            val before = open.size
            topmost(open).dispatchEvent(MouseEvent("click", MouseEventInit()))
            open = overlays()
            // One that stayed open, or opened another to ask something
            if (open.size >= before) break
        }
        // The observer only fires if something changed, and a dialog that stayed open needs its entry back
        window.setTimeout({ syncOverlays() }, 0)
    }

    /** Give every open dialog an entry, and hold the page behind it still. */
    private fun syncOverlays() {
        val open = overlays().size
        document.documentElement?.classList?.toggle(OVERLAY_OPEN_CLASS, open > 0)
        while (entry.depth < open) {
            entry = entry.copy(depth = entry.depth + 1)
            window.history.pushState(entry.toString(), "", route.hash)
        }
    }

    private fun overlays(): List<HTMLElement> =
        document.querySelectorAll(OVERLAY_SELECTOR).asList().filterIsInstance<HTMLElement>()

    /** The one drawn on top: the highest z-index, and the latest of those that share it. */
    private fun topmost(open: List<HTMLElement>): HTMLElement =
        open.withIndex().maxWith(
            compareBy({ window.getComputedStyle(it.value).zIndex.toIntOrNull() ?: 0 }, { it.index })
        ).value

    /**
     * Put the page back at [target]. Pages load their data after they are drawn,
     * so this keeps at it until the position holds, or the reader takes over.
     */
    private fun restoreScroll(target: Double) {
        if (target <= 0) return
        val page = entry.page
        var settled = 0
        var left = SCROLL_RESTORE_MS / SCROLL_RESTORE_STEP_MS
        var stopped = false
        val stop: (org.w3c.dom.events.Event) -> Unit = { stopped = true }
        val takeovers = listOf("wheel", "touchstart", "mousedown", "keydown")
        takeovers.forEach { window.addEventListener(it, stop, true) }

        fun step() {
            if (stopped || left-- <= 0 || settled >= SCROLL_SETTLED_STEPS || entry.page != page) {
                takeovers.forEach { window.removeEventListener(it, stop, true) }
                return
            }
            if (kotlin.math.abs(window.scrollY - target) < 2) {
                settled++
            } else {
                settled = 0
                val reachable = (document.documentElement?.scrollHeight ?: 0) - window.innerHeight
                if (reachable >= target - 1) window.scrollTo(0.0, target)
            }
            window.setTimeout({ step() }, SCROLL_RESTORE_STEP_MS)
        }
        step()
    }

    /** Unique across reloads too, since the entries below this one may be from before one. */
    private fun newPageKey(): String {
        lastPageKey = maxOf(Date.now(), lastPageKey + 1)
        return lastPageKey.toString()
    }
}
