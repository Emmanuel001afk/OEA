package com.oea.launcher.miniapps

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.oea.launcher.R
import com.oea.launcher.ui.OeaAppKit
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaType
import java.util.concurrent.Executors

/**
 * A PDF, opened inside OEA.
 *
 * This is the screen that replaces "no app on this phone can open that file".
 * It draws each page as a picture, through [OeaPdfDraw], and switches to the
 * document's own text with one chip so the words can be selected and copied.
 *
 * Both views exist because they answer different questions. The drawing answers
 * "what does this page look like" -- layout, a table, a signature line. The text
 * answers "what does it say" in something you can quote. Rendering without
 * selectable text is a viewer; text without layout is a dump; this is the pair.
 *
 * Parsing and rendering both run on a worker because a real page is a megabyte
 * of compressed streams and a few million pixels, and a launcher that freezes on
 * a tap feels broken.
 */
internal class OeaPdfScreen(
    private val host: Activity,
    kit: OeaKit
) {

    private val kit: OeaAppKit = OeaAppKit(host, kit.palette)
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "oea-pdf").apply { isDaemon = true } }

    val root: View
    private val bar: LinearLayout
    private val column: LinearLayout
    private val scroller: ScrollView
    private val status: TextView

    private var generation = 0
    private var document: OeaPdf.Document = OeaPdf.Document()
    private var page = 0
    private var renderToken = 0

    init {
        root = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(kit.palette.background)
        }
        bar = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        status = kit.text("", 12f, kit.palette.textTertiary)
        column = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(18), kit.dp(4), kit.dp(18), kit.dp(28))
        }
        scroller = ScrollView(host).apply { isFillViewport = true; addView(column) }
        root.addView(bar, LinearLayout.LayoutParams(-1, -2).apply {
            leftMargin = kit.dp(16); rightMargin = kit.dp(16); topMargin = kit.dp(10); bottomMargin = kit.dp(4)
        })
        root.addView(status, LinearLayout.LayoutParams(-1, -2).apply {
            leftMargin = kit.dp(18); rightMargin = kit.dp(18); bottomMargin = kit.dp(6)
        })
        root.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    // ------------------------------------------------------------------ open

    fun open(uri: android.net.Uri, name: String) {
        val generation = ++generation
        page = 0
        status.text = "Reading $name…"
        column.removeAllViews()
        bar.removeAllViews()
        bar.addView(
            kit.chip("Close", false) { onClose?.invoke() },
            LinearLayout.LayoutParams(-2, kit.dp(38))
        )
        worker.execute {
            val parsed = OeaPdf.read(host, uri)
            host.runOnUiThread {
                if (generation != this.generation) return@runOnUiThread
                document = parsed
                if (parsed.error != null) {
                    showError(name, parsed.error!!)
                } else {
                    status.text = "${parsed.title.ifBlank { name }} · ${parsed.pageCount} " +
                        (if (parsed.pageCount == 1) "page" else "pages")
                    showPage(0)
                }
            }
        }
    }

    /** Set by ConsoleFiles so Close returns to the folder listing. */
    var onClose: (() -> Unit)? = null

    // ------------------------------------------------------------------ draw

    private fun showError(name: String, message: String) {
        status.text = ""
        column.removeAllViews()
        column.addView(kit.text(name, 17f, kit.palette.text, OeaType.medium).apply {
            setPadding(0, kit.dp(12), 0, kit.dp(8))
        })
        column.addView(kit.text(message, 14f, kit.palette.textSecondary).apply {
            setLineSpacing(kit.dpf(4f), 1f)
        })
        column.addView(kit.text(
            "OEA does not send a PDF to another app to read it. If this file will not open here, " +
                "the honest thing is to say so rather than hand you a chooser you did not ask for.",
            12.5f, kit.palette.textTertiary
        ).apply { setPadding(0, kit.dp(18), 0, 0); setLineSpacing(kit.dpf(2f), 1f) })
    }

    /** True while the page is drawn rather than read. Rendered by default. */
    private var showAsImage = true

    private fun showPage(index: Int) {
        if (document.pages.isEmpty()) return
        page = index.coerceIn(0, document.pages.lastIndex)
        column.removeAllViews()
        val current = document.pages[page]

        bar.removeAllViews()
        bar.addView(kit.chip("‹ Pages", false) { showContents() },
            LinearLayout.LayoutParams(-2, kit.dp(38)).apply { rightMargin = kit.dp(6) })
        if (page > 0) {
            bar.addView(kit.chip("Previous", false) { showPage(page - 1) },
                LinearLayout.LayoutParams(-2, kit.dp(38)).apply { rightMargin = kit.dp(6) })
        }
        if (page < document.pages.lastIndex) {
            bar.addView(kit.chip("Next", false) { showPage(page + 1) },
                LinearLayout.LayoutParams(-2, kit.dp(38)).apply { rightMargin = kit.dp(6) })
        }
        bar.addView(
            kit.chip(if (showAsImage) "Text" else "Page", false) {
                showAsImage = !showAsImage
                showPage(page)
            },
            LinearLayout.LayoutParams(-2, kit.dp(38))
        )
        status.text = "Page ${current.number} of ${document.pageCount} · " +
            "${current.widthPt.toInt()} × ${current.heightPt.toInt()} pt"

        if (showAsImage) {
            drawPage(current)
        } else {
            showText(current)
        }
        scroller.post { scroller.scrollTo(0, 0) }
    }

    /**
     * Renders the page to a bitmap.
     *
     * The bitmap is built at a fixed width -- the screen's, minus its margins --
     * because rendering at the exact pixel width of a landscape page on a small
     * phone is wasted work and produces a different bitmap for every rotation. The
     * renderer scales by aspect, so one width is enough.
     */
    private fun drawPage(current: OeaPdf.Page) {
        val widthPx = (host.resources.displayMetrics.widthPixels - kit.dp(36)).coerceAtLeast(kit.dp(200))
        val aspect = current.heightPt / current.widthPt.coerceAtLeast(1f)
        val heightPx = (widthPx * aspect).toInt().coerceIn(1, 8000)

        val image = android.widget.ImageView(host).apply {
            setAdjustViewBounds(true)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setPadding(0, kit.dp(4), 0, kit.dp(18))
        }
        column.addView(image, LinearLayout.LayoutParams(-1, -2))

        val job = ++renderToken
        status.text = status.text.toString() + " · drawing…"
        worker.execute {
            val bitmap = runCatching {
                OeaPdfDraw.render(
                    content = current.content,
                    pageWidthPt = current.widthPt,
                    pageHeightPt = current.heightPt,
                    width = widthPx,
                    height = heightPx,
                    // Ink from the palette, paper from the card, so a page sits in
                    // the interface rather than glaring out of it in a dark theme.
                    ink = kit.palette.text,
                    paper = kit.palette.card
                )
            }.getOrNull()
            host.runOnUiThread {
                if (job != renderToken) return@runOnUiThread
                status.text = "Page ${current.number} of ${document.pageCount} · " +
                    "${current.widthPt.toInt()} × ${current.heightPt.toInt()} pt"
                if (bitmap == null) {
                    column.removeView(image)
                    showText(current)
                } else {
                    image.setImageBitmap(bitmap)
                }
            }
        }
    }

    /** The page as text, which is what "Page" switches away from. */
    private fun showText(current: OeaPdf.Page) {
        val body = current.text
        if (body.isBlank()) {
            column.addView(kit.text(
                "Page ${current.number} has no selectable text.\n\n" +
                    "The drawing above shows whatever could be painted. Text is empty when the " +
                    "page is a scan, an image, or text OEA's font handling cannot map.",
                14f, kit.palette.textSecondary
            ).apply { setLineSpacing(kit.dpf(4f), 1f) })
            return
        }
        body.split(Regex("\n{2,}")).forEach { paragraph ->
            column.addView(kit.text(paragraph.trim(), 15f, kit.palette.text).apply {
                setLineSpacing(kit.dpf(6f), 1f)
                setPadding(0, kit.dp(4), 0, kit.dp(12))
                setTextIsSelectable(true)
            }, LinearLayout.LayoutParams(-1, -2))
        }
    }

    /** The page list, which is what "Pages" shows. */
    private fun showContents() {
        column.removeAllViews()
        bar.removeAllViews()
        bar.addView(kit.chip("Close", false) { onClose?.invoke() },
            LinearLayout.LayoutParams(-2, kit.dp(38)))
        status.text = "${document.title.ifBlank { "This PDF" }} · ${document.pageCount} " +
            (if (document.pageCount == 1) "page" else "pages")

        val group = kit.group(column)
        document.pages.forEach { entry ->
            val preview = entry.text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            kit.row(
                group,
                R.drawable.oic_text_fields,
                "Page ${entry.number}",
                if (preview.isBlank()) "no text OEA can read" else preview.take(70),
                chevron = true
            ) { showPage(entry.number - 1) }
        }
        scroller.post { scroller.scrollTo(0, 0) }
    }

    /** Releases the worker. Called when the screen goes away. */
    fun detach() {
        generation++
        worker.shutdown()
    }
}
