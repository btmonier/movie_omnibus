package org.btmonier

import kotlinx.browser.window
import kotlinx.html.*
import kotlinx.html.js.onClickFunction
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement

/**
 * Pieces shared by the phone layouts. The layouts themselves live in app.css,
 * which restyles the same elements the desktop uses; 640px here has to match
 * the width its media queries use.
 */
fun isPhone(): Boolean = window.matchMedia("(max-width: 640px)").matches

private fun countLabel(count: Int): String = if (count > 0) count.toString() else ""

/**
 * The "Filters" button that phones show beside a search field. It opens and
 * closes the rest of the `filter-panel` it sits in, and carries how many
 * filters are on so a closed panel still says the list is narrowed.
 *
 * [onToggle] lets a panel that gets redrawn remember whether it was open.
 */
fun FlowContent.filterToggle(activeCount: Int, isOpen: Boolean, onToggle: (Boolean) -> Unit = {}) {
    button {
        classes = setOf("filter-toggle")
        attributes["type"] = "button"
        attributes["aria-expanded"] = isOpen.toString()
        span { classes = setOf("mdi", "mdi-tune-variant") }
        span { +"Filters" }
        span { classes = setOf("filter-toggle-count"); +countLabel(activeCount) }
        onClickFunction = { event ->
            val button = event.currentTarget as? HTMLElement
            val open = button?.closest(".filter-panel")?.classList?.toggle("filters-open") == true
            button?.setAttribute("aria-expanded", open.toString())
            onToggle(open)
        }
    }
}

/** The classes of a panel holding a [filterToggle]. */
fun filterPanelClasses(isOpen: Boolean): Set<String> =
    setOfNotNull("filter-panel", if (isOpen) "filters-open" else null)

/** Update the count on a panel that is not redrawn when a filter changes. */
fun syncFilterCount(panel: Element?, activeCount: Int) {
    panel?.querySelector(".filter-toggle-count")?.textContent = countLabel(activeCount)
}
