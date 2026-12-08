package com.oea.launcher.icons

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import com.oea.launcher.OeaSystemToolsActivity
import com.oea.launcher.R
import com.oea.launcher.data.OeaDataStore
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaTheme

/**
 * Per-app icon picker, opened from an app's long-press menu ("Change icon").
 *
 * Offers, for one launcher component:
 *  - reset to the default look (pack + shape as configured everywhere),
 *  - "system": the app's own real icon even when a pack is selected,
 *  - every icon of the selected icon pack (pinned to that pack),
 *  - a picture from the gallery, privately stored and shape-masked.
 *
 * The choice is cosmetic only — OEA keeps launching the same component.
 */
class OeaIconPickerActivity : Activity() {

    private lateinit var kit: OeaKit
    private lateinit var packageName: String
    private var className: String? = null
    private var label: String = "App"

    /** A freshly stored picture that has not been applied yet (cleaned up on back-out). */
    private var pendingImage: String? = null

    /** The form and colour currently chosen for this app, edited live as chips are tapped. */
    private var look: OeaIconStyles.Look = OeaIconStyles.Look.DEFAULT

    private var shapeRow: LinearLayout? = null
    private var colourRow: LinearLayout? = null
    private var currentImage: ImageView? = null
    private var saveButton: View? = null

    /** The app's untouched icon, so the preview can re-render it under a new look. */
    private var baseIcon: android.graphics.drawable.Drawable? = null

    private var shownNames = 0
    private var allNames: List<String> = emptyList()
    private var gridBox: LinearLayout? = null
    private var gridRow: LinearLayout? = null
    private var columnsUsed = 0
    private var moreButton: View? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        packageName = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
        className = intent.getStringExtra(EXTRA_CLASS)
        label = intent.getStringExtra(EXTRA_LABEL).orEmpty().ifBlank { "App" }
        if (packageName.isBlank()) {
            finish()
            return
        }
        kit = OeaKit(this, OeaTheme.resolve(this))
        val page = kit.page(
            "Change icon",
            "Choose how $label looks on your Home screen. This only changes the picture — the app itself keeps opening exactly as before.",
            onBack = { finish() }
        )
        val box = page.content

        kit.sectionTitle(box, "Current")
        val group = kit.group(box)
        val override = OeaIconOverrides.spec(this, packageName, className)
        val controller = OeaIconController.shared(this)
        val currentRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(16), kit.dp(14), kit.dp(16), kit.dp(14))
        }
        look = OeaIconOverrides.look(this, packageName, className)
        currentRow.addView(
            ImageView(this).apply {
                currentImage = this
                // Async: a cold resolve here blocked the picker's first paint.
                val cached = controller.peek(packageName, className)
                setImageDrawable(cached ?: controller.placeholder())
                if (cached == null) {
                    controller.request(packageName, className) { drawable -> setImageDrawable(drawable) }
                }
            },
            LinearLayout.LayoutParams(kit.dp(52), kit.dp(52))
        )
        currentRow.addView(
            kit.text(
                when {
                    override == null -> "Default look (your icon pack and shape apply)"
                    override == OeaIconOverrides.SYSTEM -> "The app's own real icon"
                    override.startsWith("pack:") -> "A hand-picked icon from your icon pack"
                    override.startsWith("image:") -> "A picture you chose"
                    else -> "Default look"
                } + if (look.isDefault) "" else " · ${look.summary()}",
                14.5f,
                kit.palette.textSecondary
            ),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = kit.dp(16)
            }
        )
        group.addView(currentRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (override != null) {
            kit.row(group, R.drawable.oic_restart_alt, "Reset to default", "Follow your icon pack and shape again") {
                applyOverride(null)
            }
        }
        if (override != OeaIconOverrides.SYSTEM) {
            kit.row(group, R.drawable.oic_phone_android, "Use the app's own icon", "Ignores the icon pack for $label only") {
                applyOverride(OeaIconOverrides.SYSTEM)
            }
        }

        kit.sectionTitle(box, "Form and colour")
        kit.note(box, "Give $label its own shape and colours. This is per app — changing it here leaves every other app alone.")
        val lookGroup = kit.group(box)
        // Local values as well as the fields: the fields are nullable (they exist so
        // renderLook() can refresh the rows later), and a nullable cannot be handed
        // to hscroll() or a scroll view is built around nothing.
        val shapes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val colours = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        shapeRow = shapes
        colourRow = colours
        lookGroup.addView(kit.text("Shape", 13f, kit.palette.textSecondary))
        lookGroup.addView(
            kit.hscroll(shapes),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = kit.dp(6) }
        )
        lookGroup.addView(
            kit.text("Colour", 13f, kit.palette.textSecondary),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = kit.dp(14) }
        )
        lookGroup.addView(
            kit.hscroll(colours),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = kit.dp(6) }
        )
        // The preview is the current row's own image: what the user is choosing is
        // exactly what that small tile shows, so there is one place to look.
        renderLook()
        saveButton = kit.primaryButton("Apply to $label") { applyLook() }
        lookGroup.addView(
            saveButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = kit.dp(14) }
        )
        if (look.isDefault) saveButton?.visibility = View.GONE

        val pack = OeaDataStore.get(this).iconPackPackage()
        kit.sectionTitle(box, "From your icon pack")
        if (pack.isNullOrBlank()) {
            kit.note(box, "No icon pack is selected. Pick one to choose from its icons here.")
            kit.row(kit.group(box), R.drawable.oic_palette, "Open Appearance settings", "Select an icon pack first") {
                runCatching {
                    startActivity(
                        Intent(this, OeaSystemToolsActivity::class.java)
                            .putExtra(OeaSystemToolsActivity.EXTRA_SCREEN, "appearance")
                    )
                }
            }
        } else {
            allNames = controller.packIconNames(pack)
            if (allNames.isEmpty()) {
                kit.note(box, "The selected pack does not list any icons to choose from.")
            } else {
                kit.note(box, "Tap an icon to use it for $label. The choice stays with this app even if you switch packs later.")
                gridBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                box.addView(gridBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                moreButton = kit.tonalButton("Show more icons") { showMore() }
                box.addView(
                    moreButton,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = kit.dp(10)
                    }
                )
                showMore()
            }
        }

        kit.sectionTitle(box, "Your own picture")
        kit.row(kit.group(box), R.drawable.oic_photo_library, "Choose from gallery", "Cropped to a square and masked by your icon shape") {
            runCatching {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*"), REQUEST_GALLERY)
            }.onFailure {
                Toast.makeText(this, "No gallery app is available to pick a picture", Toast.LENGTH_SHORT).show()
            }
        }
        kit.note(box, "Pictures are stored inside OEA's private storage. OEA never reads anything else from your gallery.")

        setContentView(page.root)
    }

    /**
     * Draws the two chip rows and the live preview from [look].
     *
     * Everything the section shows comes from this one function, so a tap and a
     * re-open can never disagree about what is selected.
     */
    private fun renderLook() {
        val pad = kit.dp(7)
        // Save appears the moment there is something to save, and disappears when
        // the user chips their way back to the default look.
        saveButton?.visibility = if (look.isDefault) View.GONE else View.VISIBLE
        shapeRow?.let { row ->
            row.removeAllViews()
            OeaIconStyles.FORMS.forEach { form ->
                row.addView(
                    kit.chip(form.label, look.formOrNull() == form.id) {
                        look = look.copy(form = form.id)
                        renderLook()
                        previewLook()
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, kit.dp(36)).apply { rightMargin = pad }
                )
            }
        }
        colourRow?.let { row ->
            row.removeAllViews()
            OeaIconStyles.COLOURS.forEach { colour ->
                row.addView(
                    colourChip(colour),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, kit.dp(36)).apply { rightMargin = pad }
                )
            }
        }
    }

    /**
     * A palette chip: a dot of the palette next to its name.
     *
     * The dot is drawn with the same two colours the renderer uses, so the choice
     * is made by looking at the colours rather than by reading their names.
     */
    private fun colourChip(colour: OeaIconStyles.Colour): View {
        val selected = look.colourOrNull()?.id == colour.id
        val chip = kit.chip(colour.label, selected) { setColour(colour) }
        if (colour.isDefault) return chip
        val dot = View(this).apply {
            background = kit.rounded(colour.bg, 6, colour.fg, 2)
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(chip)
            addView(dot, LinearLayout.LayoutParams(kit.dp(16), kit.dp(16)).apply { marginStart = kit.dp(6) })
            isClickable = false
        }
        // The dot is decoration; the chip keeps the touch target and the label.
        wrap.setOnClickListener { setColour(colour) }
        return wrap
    }

    private fun setColour(colour: OeaIconStyles.Colour) {
        look = look.copy(colour = colour.id)
        renderLook()
        previewLook()
    }

    /**
     * Renders the current look into the small preview tile.
     *
     * Uses the controller's own renderer rather than a preview of its own, so what
     * the tile shows is what Home will show — including the cases an independent
     * preview would get wrong (no monochrome layer, a pack-pinned icon, a photo).
     */
    private fun previewLook() {
        val target = currentImage ?: return
        val base = baseIcon
        if (base == null) {
            // First preview: the drawable Home already rendered, without the look.
            target.drawable?.let {
                baseIcon = it.constantState?.newDrawable(resources) ?: it
                previewLook()
            }
            return
        }
        val bitmap = runCatching {
            OeaIconController.shared(this).previewLook(base, look, kit.dp(52))
        }.getOrNull()
        if (bitmap != null) target.setImageBitmap(bitmap)
    }

    /** Saves the chosen look and asks Home to redraw this one icon. */
    private fun applyLook() {
        OeaIconOverrides.setLook(this, packageName, className, look)
        OeaIconController.shared(this).invalidateComponent(packageName, className)
        Toast.makeText(this, "${label}'s look updated", Toast.LENGTH_SHORT).show()
        setResult(RESULT_OK)
    }

    /** Adds the next batch of pack icons; keeps the first paint quick on low-RAM phones. */
    private fun showMore() {
        val grid = gridBox ?: return
        val pack = OeaDataStore.get(this).iconPackPackage() ?: return
        val batch = allNames.drop(shownNames).take(BATCH)
        shownNames += batch.size
        val controller = OeaIconController.shared(this)
        batch.forEach { name ->
            if (columnsUsed == 0) {
                gridRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                grid.addView(gridRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            gridRow?.addView(
                ImageView(this).apply {
                    setImageDrawable(packDrawable(pack, name))
                    background = kit.ripple(null, 18)
                    setPadding(kit.dp(8), kit.dp(8), kit.dp(8), kit.dp(8))
                    contentDescription = name
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { applyOverride("pack:$pack:$name") }
                },
                LinearLayout.LayoutParams(0, kit.dp(54), 1f)
            )
            columnsUsed = (columnsUsed + 1) % COLUMNS
        }
        moreButton?.visibility = if (shownNames >= allNames.size) View.GONE else View.VISIBLE
    }

    private fun packDrawable(pack: String, name: String) = runCatching {
        val res = packageManager.getResourcesForApplication(pack)
        val id = res.getIdentifier(name, "drawable", pack).takeIf { it != 0 }
            ?: res.getIdentifier(name, "mipmap", pack)
        if (id == 0) null else res.getDrawable(id, null)
    }.getOrNull()

    private fun applyOverride(value: String?) {
        OeaIconOverrides.setSpec(this, packageName, className, value)
        OeaIconController.shared(this).invalidateComponent(packageName, className)
        pendingImage = null
        Toast.makeText(
            this,
            if (value == null) "${label}'s icon follows your pack and shape again"
            else "${label}'s icon updated",
            Toast.LENGTH_SHORT
        ).show()
        setResult(RESULT_OK)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQUEST_GALLERY) {
            val uri: Uri? = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                val spec = OeaIconOverrides.saveImage(this, packageName, className, uri)
                if (spec == null) {
                    Toast.makeText(this, "That picture could not be read", Toast.LENGTH_SHORT).show()
                } else {
                    pendingImage = spec
                    applyOverride(spec)
                }
            }
            return
        }
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onDestroy() {
        // A picture that was stored but never applied (user backed out) must
        // not stay on disk, and must never replace the icon that is applied:
        // every pick writes a NEW file, and the old file is only deleted once
        // the new spec is actually saved.
        pendingImage?.let { OeaIconOverrides.deleteUnapplied(this, it) }
        pendingImage = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PACKAGE = "oea_pkg"
        const val EXTRA_CLASS = "oea_cls"
        const val EXTRA_LABEL = "oea_label"
        private const val REQUEST_GALLERY = 0x4950
        private const val COLUMNS = 5
        private const val BATCH = 150

        fun intent(host: Context, packageName: String, className: String?, label: String): Intent =
            Intent(host, OeaIconPickerActivity::class.java)
                .putExtra(EXTRA_PACKAGE, packageName)
                .putExtra(EXTRA_CLASS, className)
                .putExtra(EXTRA_LABEL, label)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
