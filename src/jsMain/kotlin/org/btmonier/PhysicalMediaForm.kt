package org.btmonier

import kotlinx.browser.document
import kotlinx.coroutines.launch
import kotlinx.html.*
import kotlinx.html.dom.append
import kotlinx.html.js.onChangeFunction
import kotlinx.html.js.onClickFunction
import org.w3c.dom.Element
import org.w3c.dom.HTMLButtonElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.HTMLSelectElement

private const val PURCHASE_FIELDS_PREFIX = "physical-media-form-purchase"

/**
 * What the physical media form wants done to the release's purchase record.
 * The purchase belongs to the release, so it can only be saved once the entry
 * has been saved and its release id is known.
 */
sealed interface PurchaseEdit {
    data object Unchanged : PurchaseEdit
    data class Save(val purchase: Purchase) : PurchaseEdit
    data object Remove : PurchaseEdit
}

/**
 * Modal form for creating and editing physical media entries.
 */
class PhysicalMediaForm(
    private val container: Element,
    private val onSave: suspend (PhysicalMedia, PurchaseEdit) -> Unit,
    private val onCancel: () -> Unit,
    /** Called instead of creating a duplicate when a new release's blu-ray.com URL is already recorded. */
    private val onOpenExisting: ((ReleaseSummary) -> Unit)? = null
) {
    private var editingMedia: PhysicalMedia? = null
    private val imageUrls = mutableListOf<Pair<String, String?>>() // url, description
    private val alertDialog = AlertDialog(container)
    private val confirmDialog = ConfirmDialog(container)
    private var distributorSelector: DistributorSelector? = null
    private var releaseSelector: ReleaseSelector? = null
    private var selectedDistributor: String? = null
    private var suggestedEntryLetter: String? = null

    /**
     * The release this entry points at once it is linked to a shared one. While
     * set, every field except the entry letter and the alternate title belongs to
     * that release and is shown read-only.
     */
    private var linkedRelease: ReleaseSummary? = null

    /** Films already on the release being edited, other than this one. */
    private var sharedWithCount: Int = 0

    /** What was paid for the release being edited, if anything was recorded. */
    private var existingPurchase: Purchase? = null
    private var defaultTaxRate: Double = DEFAULT_TAX_RATE
    private var purchaseFields: PurchaseFormFields? = null

    /**
     * True when editing a release on its own rather than one film's copy of it:
     * the per-film fields (entry letter, alternate title) have no film to belong
     * to, and the purchase is edited from the release's own panel instead.
     */
    private var releaseOnly: Boolean = false

    /**
     * True when creating a release with no film yet, from the physical media
     * page. Release-only, but with the purchase fields, since nothing else
     * will record what was paid for it.
     */
    private var creatingRelease: Boolean = false

    /**
     * Show the form for creating a new physical media entry. [existingEntries] are
     * the movie's current entries, used to pre-fill the next free entry letter.
     */
    fun showCreate(existingEntries: List<PhysicalMedia> = emptyList()) {
        editingMedia = null
        imageUrls.clear()
        imageUrls.add("" to null) // Start with one empty image field
        selectedDistributor = null
        linkedRelease = null
        releaseOnly = false
        creatingRelease = false
        sharedWithCount = 0
        suggestedEntryLetter = nextEntryLetter(existingEntries)
        existingPurchase = null
        mainScope.launch {
            loadPurchaseDefaults()
            render()
        }
    }

    /**
     * The tax rate and store list the purchase fields render with. Both render
     * synchronously inside the HTML builder, so they have to be loaded first.
     */
    private suspend fun loadPurchaseDefaults() {
        defaultTaxRate = runCatching { fetchSettings().defaultTaxRate }.getOrDefault(DEFAULT_TAX_RATE)
        StoreOptions.ensureLoaded()
    }

    /**
     * Show the form for editing an existing physical media entry. [existingEntries]
     * are the movie's current entries, used to pre-fill the next free entry letter
     * when this entry has none yet.
     */
    fun showEdit(media: PhysicalMedia, existingEntries: List<PhysicalMedia> = emptyList()) {
        editingMedia = media
        imageUrls.clear()
        imageUrls.addAll(media.displayImages().map { it.imageUrl to it.description })
        if (imageUrls.isEmpty()) {
            imageUrls.add("" to null) // Ensure at least one image field
        }
        selectedDistributor = media.distributor
        // An existing entry is always a view of a release, but only a release
        // shared with other films is locked down; a release this film has to
        // itself stays fully editable.
        linkedRelease = null
        releaseOnly = false
        creatingRelease = false
        sharedWithCount = media.sharedWithCount
        suggestedEntryLetter = nextEntryLetter(existingEntries, excludingId = media.id)
        existingPurchase = null
        mainScope.launch {
            loadPurchaseDefaults()
            existingPurchase = media.releaseId?.let { releaseId ->
                try {
                    fetchReleasePurchase(releaseId)
                } catch (e: Exception) {
                    alertDialog.show(title = "Error", message = "Could not load the purchase for this release: ${e.message}")
                    return@launch
                }
            }
            render()
        }
    }

    /**
     * Show the form for editing a release itself, from the release browser.
     * [onSave] receives the release-level fields as a [PhysicalMedia] whose
     * [PhysicalMedia.releaseId] is the release's id; the purchase edit is always
     * [PurchaseEdit.Unchanged].
     */
    fun showEditRelease(release: Release) {
        editingMedia = PhysicalMedia(
            mediaTypes = release.mediaTypes,
            title = release.title,
            isCollection = release.isCollection,
            distributor = release.distributor,
            releaseDate = release.releaseDate,
            blurayComUrl = release.blurayComUrl,
            location = release.location,
            images = release.images,
            releaseId = release.id,
            sharedWithCount = release.filmCount
        )
        imageUrls.clear()
        imageUrls.addAll(release.displayImages().map { it.imageUrl to it.description })
        if (imageUrls.isEmpty()) {
            imageUrls.add("" to null)
        }
        selectedDistributor = release.distributor
        linkedRelease = null
        releaseOnly = true
        creatingRelease = false
        sharedWithCount = release.filmCount
        suggestedEntryLetter = null
        existingPurchase = null
        purchaseFields = null
        render()
    }

    /**
     * Show the form for creating a release on its own, with no film on it yet.
     * [onSave] receives the release-level fields as a [PhysicalMedia] with no
     * id, and the purchase to record against the new release.
     */
    fun showCreateRelease() {
        editingMedia = null
        imageUrls.clear()
        imageUrls.add("" to null)
        selectedDistributor = null
        linkedRelease = null
        releaseOnly = true
        creatingRelease = true
        sharedWithCount = 0
        suggestedEntryLetter = null
        existingPurchase = null
        purchaseFields = null
        mainScope.launch {
            loadPurchaseDefaults()
            render()
        }
    }

    /**
     * True while the form is filling in a release that other films also use, so
     * the shared fields are read-only.
     */
    private fun isLinked(): Boolean = linkedRelease != null

    /**
     * Close and hide the form.
     */
    fun close() {
        val modal = document.getElementById("physical-media-form-modal")
        modal?.remove()
    }

    private fun render() {
        // Remove existing modal if any
        close()

        container.append {
            div {
                id = "physical-media-form-modal"
                classes = setOf("app-overlay")
                style = """
                    position: fixed;
                    top: 0;
                    left: 0;
                    width: 100%;
                    height: 100%;
                    background-color: rgba(0, 0, 0, 0.5);
                    display: flex;
                    justify-content: center;
                    align-items: center;
                    z-index: 1000;
                """.trimIndent()
                onClickFunction = { event ->
                    if (event.target == event.currentTarget) {
                        close()
                        onCancel()
                    }
                }

                div {
                    classes = setOf("app-sheet")
                    style = """
                        background-color: white;
                        padding: 30px;
                        border-radius: 8px;
                        max-width: 600px;
                        width: 90%;
                        max-height: 90vh;
                        overflow-y: auto;
                        box-shadow: 0 4px 6px rgba(0, 0, 0, 0.1);
                    """.trimIndent()

                    h2 {
                        style = "margin-top: 0; color: #202124;"
                        +when {
                            creatingRelease -> "Add Physical Media"
                            releaseOnly -> "Edit Release"
                            editingMedia != null -> "Edit Physical Media"
                            else -> "Add Physical Media"
                        }
                    }

                    renderFormFields()

                    div {
                        classes = setOf("app-sheet-actions")
                        style = "margin-top: 24px; display: flex; gap: 12px; justify-content: flex-end;"

                        button {
                            style = """
                                padding: 10px 24px;
                                font-size: 14px;
                                cursor: pointer;
                                background-color: #f1f3f4;
                                color: #202124;
                                border: none;
                                border-radius: 4px;
                                font-weight: 500;
                                transition: background-color 0.2s;
                            """.trimIndent()
                            attributes["onmouseover"] = "this.style.backgroundColor='#e8eaed'"
                            attributes["onmouseout"] = "this.style.backgroundColor='#f1f3f4'"
                            +"Cancel"
                            onClickFunction = {
                                close()
                                onCancel()
                            }
                        }

                        button {
                            id = "save-media-button"
                            style = """
                                padding: 10px 24px;
                                font-size: 14px;
                                cursor: pointer;
                                background-color: #1a73e8;
                                color: white;
                                border: none;
                                border-radius: 4px;
                                font-weight: 500;
                                transition: background-color 0.2s;
                            """.trimIndent()
                            attributes["onmouseover"] = "this.style.backgroundColor='#1765cc'"
                            attributes["onmouseout"] = "this.style.backgroundColor='#1a73e8'"
                            +"Save"
                            onClickFunction = {
                                handleSave()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun DIV.renderFormFields() {
        val media = editingMedia
        val linked = isLinked()

        // Warn up front when an edit here will land on other films too
        if (releaseOnly && sharedWithCount > 1) {
            div {
                style = """
                    margin-bottom: 20px;
                    padding: 12px 14px;
                    background-color: #fef7e0;
                    border: 1px solid #fdd663;
                    border-radius: 6px;
                    font-size: 13px;
                    color: #7c5800;
                    line-height: 1.5;
                """.trimIndent()
                +"Changes here apply to all $sharedWithCount films on this release."
            }
        } else if (!releaseOnly && media != null && sharedWithCount > 0) {
            div {
                style = """
                    margin-bottom: 20px;
                    padding: 12px 14px;
                    background-color: #fef7e0;
                    border: 1px solid #fdd663;
                    border-radius: 6px;
                    font-size: 13px;
                    color: #7c5800;
                    line-height: 1.5;
                """.trimIndent()
                +("This release is shared with $sharedWithCount other " +
                    (if (sharedWithCount == 1) "film" else "films") +
                    ". Everything except the entry letter and the alternate title below is part of the release, " +
                    "so changing it updates those films too.")
            }
        }

        // Link to an existing release. Only offered when adding, since an entry
        // that already exists is a view of a release rather than a new one, and
        // only for a film, since a release on its own has nothing to link.
        if (media == null && !releaseOnly) {
            div { id = "release-selector-container" }

            mainScope.launch {
                releaseSelector = ReleaseSelector(
                    containerId = "release-selector-container",
                    selected = linkedRelease,
                    onSelectionChanged = { release ->
                        linkedRelease = release
                        applyLinkedRelease(release)
                    }
                )
                releaseSelector?.render()
            }
        }

        // Which disc this is and where it sits on the shelf. Like the fields
        // below the divider, these belong to the release and are therefore
        // shared with every film on it, so they are hidden entirely while linked
        // to an existing release - those values come from the release picked.
        div {
        id = "shared-release-identity-fields"
        if (linked) {
            style = "display: none;"
        }

        // Bluray.com URL with inline "Fetch details" button
        div {
            style = "margin-bottom: 16px;"
            label {
                htmlFor = "physical-media-form-bluray-url"
                style = "display: block; margin-bottom: 6px; font-weight: 500; font-size: 14px; color: #5f6368;"
                +"Blu-ray.com URL"
            }
            div {
                style = "display: flex; gap: 8px; align-items: stretch;"
                input(type = InputType.text) {
                    id = "physical-media-form-bluray-url"
                    value = media?.blurayComUrl ?: ""
                    placeholder = "https://www.blu-ray.com/..."
                    style = """
                        flex: 1;
                        padding: 10px 12px;
                        font-size: 14px;
                        border: 1px solid #dadce0;
                        border-radius: 4px;
                        box-sizing: border-box;
                        font-family: 'Roboto', arial, sans-serif;
                    """.trimIndent()
                    attributes["onfocus"] = "this.style.borderColor='#1a73e8'"
                    attributes["onblur"] = "this.style.borderColor='#dadce0'"
                }
                button {
                    id = "bluray-fetch-button"
                    type = ButtonType.button
                    style = """
                        padding: 10px 16px;
                        font-size: 14px;
                        cursor: pointer;
                        background-color: #1a73e8;
                        color: white;
                        border: none;
                        border-radius: 4px;
                        font-weight: 500;
                        white-space: nowrap;
                        transition: background-color 0.2s;
                    """.trimIndent()
                    attributes["onmouseover"] = "this.style.backgroundColor='#1765cc'"
                    attributes["onmouseout"] = "this.style.backgroundColor='#1a73e8'"
                    +"Fetch details"
                    onClickFunction = {
                        handleFetchFromBluRay()
                    }
                }
            }
            div {
                id = "bluray-fetch-status"
                style = "display: none; margin-top: 6px; font-size: 12px;"
            }
            p {
                style = "color: #80868b; font-size: 12px; margin-top: 6px; margin-bottom: 0;"
                +"Paste a blu-ray.com release URL and click Fetch details to auto-fill the fields below."
            }
        }

        // Library Location
        div {
            style = "margin-bottom: 16px;"
            label {
                htmlFor = "physical-media-form-location"
                style = "display: block; margin-bottom: 6px; font-weight: 500; font-size: 14px; color: #5f6368;"
                +"Library Location"
            }
            select {
                id = "physical-media-form-location"
                style = """
                    width: 100%;
                    padding: 10px 12px;
                    font-size: 14px;
                    border: 1px solid #dadce0;
                    border-radius: 4px;
                    box-sizing: border-box;
                    font-family: 'Roboto', arial, sans-serif;
                    background-color: white;
                """.trimIndent()
                attributes["onfocus"] = "this.style.borderColor='#1a73e8'"
                attributes["onblur"] = "this.style.borderColor='#dadce0'"

                option {
                    value = ""
                    selected = (media?.location == null)
                    +"Not specified"
                }
                option {
                    value = "Archive"
                    selected = (media?.location == "Archive")
                    +"Archive"
                }
                option {
                    value = "Shelf"
                    selected = (media?.location == "Shelf")
                    +"Shelf"
                }
            }
        }

        // Collection flag
        div {
            style = "margin-bottom: 16px;"
            label {
                style = """
                    display: flex;
                    align-items: center;
                    cursor: pointer;
                    font-size: 14px;
                    color: #202124;
                """.trimIndent()

                input(type = InputType.checkBox) {
                    id = "physical-media-form-is-collection"
                    checked = media?.isCollection == true
                    style = "margin-right: 8px; cursor: pointer;"
                }
                +"Collection"
            }
            div {
                style = "margin-top: 4px; margin-left: 24px; font-size: 12px; color: #5f6368;"
                +"This unit contains 2 or more films (e.g., a box set)"
            }
        }

        } // end shared-release-identity-fields

        if (!releaseOnly) {
        // Alternate title, for releases that list this film under a different name.
        inputField(
            "Alternate Title on This Release",
            "physical-media-form-alternate-title",
            media?.alternateTitle ?: "",
            "e.g., Spirits of Bruce Lee",
            required = false
        )

        hr {
            style = "border: none; border-top: 1px solid #e8eaed; margin: 24px 0;"
        }

        // Entry Letter
        div {
            style = "margin-bottom: 16px;"
            label {
                htmlFor = "form-entry-letter"
                style = "display: block; margin-bottom: 6px; font-weight: 500; font-size: 14px; color: #5f6368;"
                +"Entry Letter"
            }
            input(type = InputType.text) {
                id = "form-entry-letter"
                value = media?.entryLetter?.takeIf { it.isNotBlank() } ?: suggestedEntryLetter ?: ""
                placeholder = "A-Z"
                maxLength = "1"
                style = """
                    width: 100%;
                    padding: 10px 12px;
                    font-size: 14px;
                    border: 1px solid #dadce0;
                    border-radius: 4px;
                    box-sizing: border-box;
                    font-family: 'Roboto', arial, sans-serif;
                    text-transform: uppercase;
                """.trimIndent()
                attributes["onfocus"] = "this.style.borderColor='#1a73e8'"
                attributes["onblur"] = "this.style.borderColor='#dadce0'"
                attributes["oninput"] = "this.value = this.value.toUpperCase().replace(/[^A-Z]/g, '')"
            }
        }
        } // end per-film fields

        // The rest of the release: what it is called, what is on it, and who put
        // it out. Shared with every film on the release, so hidden while linked.
        div {
        id = "shared-release-fields"
        if (linked) {
            style = "display: none;"
        }

        // Title
        inputField("Title", "physical-media-form-title", media?.title ?: "", "e.g., Lord of the Rings Trilogy Box Set", required = false)

        // Media Types (checkboxes)
        div {
            style = "margin-bottom: 16px;"
            label {
                style = "display: block; margin-bottom: 8px; font-weight: 500; font-size: 14px; color: #5f6368;"
                +"Media Types"
                span {
                    style = "color: #d93025;"
                    +" *"
                }
            }
            div {
                id = "media-types-container"
                style = "display: grid; grid-template-columns: repeat(2, 1fr); gap: 8px; padding: 12px; border: 1px solid #dadce0; border-radius: 4px; background-color: #f8f9fa;"

                val selectedTypes = media?.mediaTypes ?: emptyList()
                MediaType.values().forEach { type ->
                    val typeLabel = when (type) {
                        MediaType.VHS -> "VHS"
                        MediaType.DVD -> "DVD"
                        MediaType.BLURAY -> "Blu-ray"
                        MediaType.FOURK -> "4K"
                        MediaType.DIGITAL -> "Digital"
                    }

                    label {
                        style = """
                            display: flex;
                            align-items: center;
                            padding: 8px;
                            cursor: pointer;
                            border-radius: 4px;
                            transition: background-color 0.2s;
                            font-size: 14px;
                            color: #202124;
                        """.trimIndent()
                        attributes["onmouseover"] = "this.style.backgroundColor='#e8eaed'"
                        attributes["onmouseout"] = "this.style.backgroundColor='transparent'"

                        input(type = InputType.checkBox) {
                            name = "media-type"
                            value = type.name
                            checked = (type in selectedTypes)
                            style = "margin-right: 8px; cursor: pointer;"
                        }
                        +typeLabel
                    }
                }
            }
        }

        // Distributor Selector Container
        div {
            id = "distributor-selector-container"
            style = "position: relative;"
        }

        // Initialize the distributor selector after rendering
        mainScope.launch {
            distributorSelector = DistributorSelector(
                containerId = "distributor-selector-container",
                selectedDistributor = selectedDistributor,
                onDistributorChanged = { newDistributor ->
                    selectedDistributor = newDistributor
                }
            )
            distributorSelector?.render()
        }

        // Release Date
        div {
            style = "margin-bottom: 16px;"
            label {
                htmlFor = "physical-media-form-release-date"
                style = "display: block; margin-bottom: 6px; font-weight: 500; font-size: 14px; color: #5f6368;"
                +"Release Date"
            }
            input(type = InputType.date) {
                id = "physical-media-form-release-date"
                value = media?.releaseDate ?: ""
                style = """
                    width: 100%;
                    padding: 10px 12px;
                    font-size: 14px;
                    border: 1px solid #dadce0;
                    border-radius: 4px;
                    box-sizing: border-box;
                    font-family: 'Roboto', arial, sans-serif;
                """.trimIndent()
                attributes["onfocus"] = "this.style.borderColor='#1a73e8'"
                attributes["onblur"] = "this.style.borderColor='#dadce0'"
            }
        }

        // Images Section
        h3 {
            style = "margin-top: 24px; margin-bottom: 12px; color: #5f6368; font-size: 16px;"
            +"Images"
            // Show count of existing images when editing
            val existingImageCount = imageUrls.count { it.first.isNotBlank() }
            if (existingImageCount > 0) {
                span {
                    style = """
                        margin-left: 8px;
                        padding: 2px 8px;
                        background-color: #e8f0fe;
                        color: #1a73e8;
                        border-radius: 12px;
                        font-size: 12px;
                        font-weight: 500;
                    """.trimIndent()
                    +"$existingImageCount loaded"
                }
            }
        }

        div {
            id = "images-container"
            style = "margin-bottom: 16px;"
        }

        button {
            id = "add-image-button"
            style = """
                padding: 8px 16px;
                font-size: 14px;
                cursor: pointer;
                background-color: #34a853;
                color: white;
                border: none;
                border-radius: 4px;
                font-weight: 500;
                transition: background-color 0.2s;
            """.trimIndent()
            attributes["onmouseover"] = "this.style.backgroundColor='#2d8e47'"
            attributes["onmouseout"] = "this.style.backgroundColor='#34a853'"
            +"+ Add Image"
            onClickFunction = {
                imageUrls.add("" to null)
                renderImages()
            }
        }

        // What was paid. Recorded against the release, so a box set has one
        // price however many films are on it.
        if (!releaseOnly || creatingRelease) div {
            style = "margin-top: 24px; padding-top: 20px; border-top: 1px solid #e8eaed;"
            val fields = PurchaseFormFields(PURCHASE_FIELDS_PREFIX, existingPurchase, defaultTaxRate)
            purchaseFields = fields
            with(fields) { render() }
            p {
                style = "color: #80868b; font-size: 12px; margin: 8px 0 0 0;"
                +if (existingPurchase != null) {
                    "Clear the subtotal to remove the purchase from this release."
                } else {
                    "Optional. Leave the subtotal blank to record no purchase."
                }
            }
        }

        } // end shared-release-fields

        // Initial render of images
        renderImages()
    }

    /**
     * Show or hide the release-level fields as the link to an existing release
     * comes and goes. Linked entries take those values from the release, so the
     * inputs would only invite edits that are silently ignored.
     */
    private fun applyLinkedRelease(release: ReleaseSummary?) {
        val display = if (release == null) "block" else "none"
        listOf("shared-release-identity-fields", "shared-release-fields").forEach { id ->
            (document.getElementById(id) as? HTMLElement)?.style?.display = display
        }
    }

    /**
     * Returns true when the image URL is hosted by blu-ray.com (cover art is
     * served from images.static-bluray.com).
     */
    private fun isBluRayImageUrl(url: String): Boolean {
        val u = url.trim().lowercase()
        if (u.isEmpty()) return false
        return u.contains("blu-ray.com") || u.contains("static-bluray.com")
    }

    /**
     * Reads the current image URL/description inputs from the DOM back into
     * [imageUrls] so a re-render does not lose unsaved edits.
     */
    private fun syncImagesFromDom() {
        for (index in imageUrls.indices) {
            val url = (document.getElementById("image-url-$index") as? HTMLInputElement)?.value
                ?: imageUrls[index].first
            val desc = (document.getElementById("image-desc-$index") as? HTMLInputElement)?.value
            imageUrls[index] = url to desc?.takeIf { it.isNotBlank() }
        }
    }

    private fun renderImages() {
        val container = document.getElementById("images-container") ?: return
        container.innerHTML = ""

        container.append {
            imageUrls.forEachIndexed { index, (url, description) ->
                div {
                    style = """
                        margin-bottom: 12px;
                        padding: 12px;
                        border: 1px solid #dadce0;
                        border-radius: 4px;
                        background-color: #f8f9fa;
                    """.trimIndent()

                    div {
                        style = "display: flex; align-items: center; justify-content: space-between; margin-bottom: 8px;"
                        strong {
                            style = "color: #5f6368; font-size: 13px;"
                            +"Image ${index + 1}"
                        }
                        if (imageUrls.size > 1) {
                            button {
                                style = """
                                    padding: 4px 12px;
                                    font-size: 12px;
                                    cursor: pointer;
                                    background-color: #ea4335;
                                    color: white;
                                    border: none;
                                    border-radius: 3px;
                                    font-weight: 500;
                                """.trimIndent()
                                +"Remove"
                                onClickFunction = {
                                    syncImagesFromDom()
                                    imageUrls.removeAt(index)
                                    renderImages()
                                }
                            }
                        }
                    }

                    // Preview thumbnail for blu-ray.com images
                    if (url.isNotBlank() && isBluRayImageUrl(url)) {
                        div {
                            style = "margin-bottom: 8px;"
                            img {
                                src = url
                                alt = description ?: "Image preview"
                                style = """
                                    max-width: 120px;
                                    max-height: 160px;
                                    border-radius: 4px;
                                    border: 1px solid #dadce0;
                                    background-color: #fff;
                                """.trimIndent()
                                attributes["onerror"] = "this.style.display='none'"
                            }
                        }
                    }

                    input(type = InputType.url) {
                        id = "image-url-$index"
                        value = url
                        placeholder = "https://example.com/image.jpg"
                        style = """
                            width: 100%;
                            padding: 8px 10px;
                            font-size: 13px;
                            border: 1px solid #dadce0;
                            border-radius: 3px;
                            box-sizing: border-box;
                            margin-bottom: 6px;
                        """.trimIndent()
                        // Refresh the preview when the URL changes (fires on blur).
                        onChangeFunction = {
                            syncImagesFromDom()
                            renderImages()
                        }
                    }

                    input(type = InputType.text) {
                        id = "image-desc-$index"
                        value = description ?: ""
                        placeholder = "Description (e.g., Front Cover, Back Cover)"
                        style = """
                            width: 100%;
                            padding: 8px 10px;
                            font-size: 13px;
                            border: 1px solid #dadce0;
                            border-radius: 3px;
                            box-sizing: border-box;
                        """.trimIndent()
                    }
                }
            }
        }
    }

    private fun DIV.inputField(
        labelText: String,
        id: String,
        value: String = "",
        placeholder: String = "",
        required: Boolean = true
    ) {
        div {
            style = "margin-bottom: 16px;"
            label {
                htmlFor = id
                style = "display: block; margin-bottom: 6px; font-weight: 500; font-size: 14px; color: #5f6368;"
                +labelText
                if (required) {
                    span {
                        style = "color: #d93025;"
                        +" *"
                    }
                }
            }
            input(type = InputType.text) {
                this.id = id
                this.value = value
                this.placeholder = placeholder
                style = """
                    width: 100%;
                    padding: 10px 12px;
                    font-size: 14px;
                    border: 1px solid #dadce0;
                    border-radius: 4px;
                    box-sizing: border-box;
                    font-family: 'Roboto', arial, sans-serif;
                """.trimIndent()
                attributes["onfocus"] = "this.style.borderColor='#1a73e8'"
                attributes["onblur"] = "this.style.borderColor='#dadce0'"
            }
        }
    }

    /**
     * Scrape a blu-ray.com URL and prefill the form. Existing user-entered values
     * are preserved; only empty fields are filled.
     */
    private fun handleFetchFromBluRay() {
        val urlInput = document.getElementById("physical-media-form-bluray-url") as? HTMLInputElement
        val url = urlInput?.value?.trim() ?: ""

        if (url.isBlank()) {
            alertDialog.show(
                title = "Validation Error",
                message = "Please enter a Blu-ray.com URL first."
            )
            return
        }

        val validUrlPattern = Regex("""^https?://(www\.)?blu-ray\.com/(movies|dvd)/[^/]+/\d+/?""", RegexOption.IGNORE_CASE)
        if (!validUrlPattern.containsMatchIn(url)) {
            alertDialog.show(
                title = "Invalid URL",
                message = "Please enter a valid blu-ray.com release URL.\n\nExamples:\nhttps://www.blu-ray.com/movies/Invaders-from-Mars-4K-Blu-ray/336476/\nhttps://www.blu-ray.com/dvd/1-Ichi-DVD/91279/"
            )
            return
        }

        val fetchButton = document.getElementById("bluray-fetch-button") as? HTMLButtonElement
        fetchButton?.disabled = true
        setFetchStatus("Fetching details from Blu-ray.com...", "#5f6368")

        mainScope.launch {
            try {
                val response = scrapeBluRayUrl(url)
                val existing = response.existingRelease
                if (existing != null && editingMedia == null) {
                    // This disc is already recorded. Offer to point at it rather
                    // than let a second hand-typed copy of it be created.
                    setFetchStatus(null, null)
                    if (creatingRelease) {
                        offerToOpen(existing, response.physicalMedia)
                    } else {
                        offerToLink(existing, response.physicalMedia)
                    }
                } else if (response.success && response.physicalMedia != null) {
                    applyScrapedData(response.physicalMedia)
                    setFetchStatus("Details loaded. Review and edit before saving.", "#188038")
                } else {
                    setFetchStatus(null, null)
                    alertDialog.show(
                        title = "Fetch Failed",
                        message = response.error ?: "Could not fetch details. Please try again or enter details manually."
                    )
                }
            } catch (e: Exception) {
                setFetchStatus(null, null)
                alertDialog.show(
                    title = "Error",
                    message = "An error occurred while fetching: ${e.message}"
                )
            } finally {
                fetchButton?.disabled = false
            }
        }
    }

    /**
     * Ask whether to join a release already recorded under this URL. Declining
     * still fills the form from the scrape, so a genuinely separate copy of the
     * same disc can still be entered.
     */
    private fun offerToLink(existing: ReleaseSummary, scraped: PhysicalMedia?) {
        val name = existing.title?.takeIf { it.isNotBlank() } ?: "A release"
        val films = if (existing.filmCount == 1) "1 film" else "${existing.filmCount} films"

        confirmDialog.show(
            title = "You already own this release",
            message = "\"$name\" is already in your collection, on $films. " +
                "Add this film to that release so they share one record, or enter a separate copy instead?",
            confirmText = "Use existing release",
            cancelText = "Enter separately",
            onConfirm = {
                // The selector renders the chosen release as a card of its own,
                // which is the visible confirmation here - the fetch status line
                // sits inside the block that linking hides.
                releaseSelector?.selectRelease(existing)
            },
            onCancel = {
                if (scraped != null) {
                    applyScrapedData(scraped)
                    setFetchStatus("Details loaded. Review and edit before saving.", "#188038")
                }
            }
        )
    }

    /**
     * The release-only counterpart of [offerToLink]: there is no film to join
     * the release, so the choice is to open the one already recorded instead.
     */
    private fun offerToOpen(existing: ReleaseSummary, scraped: PhysicalMedia?) {
        val name = existing.title?.takeIf { it.isNotBlank() } ?: "A release"
        val films = if (existing.filmCount == 1) "1 film" else "${existing.filmCount} films"

        confirmDialog.show(
            title = "You already own this release",
            message = "\"$name\" is already in your collection, on $films. " +
                "Open that release instead, or enter a separate copy?",
            confirmText = "Open existing release",
            cancelText = "Enter separately",
            onConfirm = {
                close()
                onOpenExisting?.invoke(existing)
            },
            onCancel = {
                if (scraped != null) {
                    applyScrapedData(scraped)
                    setFetchStatus("Details loaded. Review and edit before saving.", "#188038")
                }
            }
        )
    }

    /**
     * Fills empty form fields with scraped values, leaving any user-entered
     * values untouched.
     */
    private fun applyScrapedData(scraped: PhysicalMedia) {
        // Media types: only fill when the user has not selected any yet.
        val checkboxes = document.querySelectorAll("input[name='media-type']")
        var anyChecked = false
        for (i in 0 until checkboxes.length) {
            val checkbox = checkboxes.item(i) as? HTMLInputElement
            if (checkbox?.checked == true) anyChecked = true
        }
        if (!anyChecked && scraped.mediaTypes.isNotEmpty()) {
            val scrapedNames = scraped.mediaTypes.map { it.name }.toSet()
            for (i in 0 until checkboxes.length) {
                val checkbox = checkboxes.item(i) as? HTMLInputElement ?: continue
                checkbox.checked = checkbox.value in scrapedNames
            }
        }

        // Title
        val titleInput = document.getElementById("physical-media-form-title") as? HTMLInputElement
        if (titleInput != null && titleInput.value.isBlank() && !scraped.title.isNullOrBlank()) {
            titleInput.value = scraped.title
        }

        // Release date
        val releaseDateInput = document.getElementById("physical-media-form-release-date") as? HTMLInputElement
        if (releaseDateInput != null && releaseDateInput.value.isBlank() && !scraped.releaseDate.isNullOrBlank()) {
            releaseDateInput.value = scraped.releaseDate
        }

        // Distributor (DistributorSelector has no public setter, so set the field + form var)
        if (selectedDistributor.isNullOrBlank() && !scraped.distributor.isNullOrBlank()) {
            selectedDistributor = scraped.distributor
            val distributorInput = document.getElementById("distributor-selector-container-input") as? HTMLInputElement
            distributorInput?.value = scraped.distributor
        }

        // Images: only fill when no image URL has been entered yet.
        val hasExistingImage = imageUrls.any { it.first.isNotBlank() }
        if (!hasExistingImage && scraped.images.isNotEmpty()) {
            imageUrls.clear()
            imageUrls.addAll(scraped.images.map { it.imageUrl to it.description })
            if (imageUrls.isEmpty()) imageUrls.add("" to null)
            renderImages()
        }
    }

    private fun setFetchStatus(message: String?, color: String?) {
        val status = document.getElementById("bluray-fetch-status") as? HTMLElement ?: return
        if (message == null) {
            status.style.display = "none"
            status.textContent = ""
        } else {
            status.style.display = "block"
            status.style.color = color ?: "#5f6368"
            status.textContent = message
        }
    }

    private fun handleSave() {
        try {
            val linked = linkedRelease

            // Collect selected media types from checkboxes
            val mediaTypeCheckboxes = document.querySelectorAll("input[name='media-type']:checked")
            val selectedMediaTypes = mutableListOf<MediaType>()
            for (i in 0 until mediaTypeCheckboxes.length) {
                val checkbox = mediaTypeCheckboxes.item(i) as? org.w3c.dom.HTMLInputElement
                if (checkbox != null) {
                    selectedMediaTypes.add(MediaType.valueOf(checkbox.value))
                }
            }

            // A linked entry takes its formats from the release it joins, so there
            // is nothing for the user to pick here.
            if (linked == null && selectedMediaTypes.isEmpty()) {
                alertDialog.show(
                    title = "Validation Error",
                    message = "Please select at least one media type!"
                )
                return
            }

            val entryLetter = (document.getElementById("form-entry-letter") as? HTMLInputElement)?.value?.trim()
                ?.takeIf { it.isNotBlank() }

            val title = (document.getElementById("physical-media-form-title") as HTMLInputElement).value.trim()
                .takeIf { it.isNotBlank() }

            val alternateTitle = (document.getElementById("physical-media-form-alternate-title") as? HTMLInputElement)?.value?.trim()
                ?.takeIf { it.isNotBlank() }

            val isCollection = (document.getElementById("physical-media-form-is-collection") as? HTMLInputElement)
                ?.checked == true

            val distributor = selectedDistributor?.trim()?.takeIf { it.isNotBlank() }
            val releaseDate = (document.getElementById("physical-media-form-release-date") as HTMLInputElement).value.trim()
                .takeIf { it.isNotBlank() }
            val blurayUrl = (document.getElementById("physical-media-form-bluray-url") as HTMLInputElement).value.trim()
                .takeIf { it.isNotBlank() }
            val location = (document.getElementById("physical-media-form-location") as HTMLSelectElement).value.trim()
                .takeIf { it.isNotBlank() }

            // Collect images from the in-memory list (synced from the DOM). Using
            // syncImagesFromDom keeps any user edits while falling back to the
            // originally loaded value when a DOM node can't be read, so an
            // existing (e.g. GCS signed) image URL is never silently dropped.
            syncImagesFromDom()
            val images = imageUrls.mapNotNull { (url, desc) ->
                val trimmed = url.trim()
                if (trimmed.isNotBlank()) {
                    PhysicalMediaImage(trimmed, desc?.takeIf { it.isNotBlank() })
                } else {
                    null
                }
            }

            // When linked, the release supplies every shared field, so send its
            // own values rather than the stale ones still sitting in the hidden
            // inputs. The server keys off releaseId and ignores the rest.
            val physicalMedia = if (linked != null) {
                PhysicalMedia(
                    mediaTypes = linked.mediaTypes,
                    entryLetter = entryLetter,
                    title = linked.title,
                    alternateTitle = alternateTitle,
                    isCollection = linked.isCollection,
                    distributor = linked.distributor,
                    releaseDate = linked.releaseDate,
                    blurayComUrl = linked.blurayComUrl,
                    location = linked.location,
                    id = editingMedia?.id,
                    releaseId = linked.id
                )
            } else {
                PhysicalMedia(
                    mediaTypes = selectedMediaTypes,
                    entryLetter = entryLetter,
                    title = title,
                    alternateTitle = alternateTitle,
                    isCollection = isCollection,
                    distributor = distributor,
                    releaseDate = releaseDate,
                    blurayComUrl = blurayUrl,
                    location = location,
                    images = images,
                    id = editingMedia?.id,
                    releaseId = editingMedia?.releaseId
                )
            }

            // A linked release keeps whatever purchase it already has; the
            // fields that would change it are hidden along with the rest.
            val fields = purchaseFields
            val purchaseEdit = when {
                linked != null || fields == null -> PurchaseEdit.Unchanged
                fields.hasSubtotal() -> PurchaseEdit.Save(fields.read()!!)
                existingPurchase != null -> PurchaseEdit.Remove
                else -> PurchaseEdit.Unchanged
            }
            if (purchaseEdit is PurchaseEdit.Save) {
                val p = purchaseEdit.purchase
                if (p.subtotal < 0 || p.shipping < 0 || (p.taxAmount ?: 0.0) < 0) {
                    alertDialog.show(
                        title = "Validation Error",
                        message = "Purchase amounts must not be negative."
                    )
                    return
                }
            }

            mainScope.launch {
                try {
                    onSave(physicalMedia, purchaseEdit)
                    close()
                } catch (e: Exception) {
                    alertDialog.show(
                        title = "Error",
                        message = "Error saving physical media: ${e.message}"
                    )
                }
            }
        } catch (e: Exception) {
            alertDialog.show(
                title = "Error",
                message = "Error processing form: ${e.message}"
            )
        }
    }
}
