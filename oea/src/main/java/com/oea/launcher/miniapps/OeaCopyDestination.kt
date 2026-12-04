package com.oea.launcher.miniapps

import android.net.Uri
import android.view.View
import android.widget.LinearLayout
import com.oea.launcher.R
import com.oea.launcher.ui.OeaKit

/**
 * The destination chooser for a copy or a move.
 *
 * The old chooser offered "here" plus the first twenty folders inside the current
 * folder, which meant a file could only ever be copied one level down. Moving a
 * download out of `Download/` and into `Documents/Taxes/2026/` was not reachable:
 * the user had to navigate the browser into the destination and start again, which
 * a file manager exists to avoid. `take(20)` also silently hid the rest, so a folder
 * past the twentieth looked like it did not exist.
 *
 * This walks. It holds its own cursor, browses up and down, and reads one folder at
 * a time on the browser's worker so a slow provider cannot freeze the sheet. The
 * listing is paginated at [PAGE] with a "show more" row, not truncated.
 *
 * ## The rules it keeps
 *
 * * A folder cannot be copied into itself — the check is by document id, on the
 *   folder being transferred and on every ancestor of the destination.
 * * The current folder is offered but not as a no-op: copying a file to where it
 *   already is would create "name (1)" and look like it worked.
 * * A folder it cannot read says so. It does not show an empty list, because
 *   "empty" and "not permitted" are different answers and only one of them is true.
 */
internal class OeaCopyDestination(
    private val kit: OeaKit,
    @Suppress("unused") private val tree: Uri,
    private val start: Uri,
    private val moving: Boolean,
    private val origin: OeaStorage.Entry,
    private val list: (Uri) -> List<OeaStorage.Entry>?,
    private val parent: (Uri) -> Uri?,
    private val onChoose: (Uri) -> Unit,
) {

    private companion object {
        const val PAGE = 20
        val main = android.os.Handler(android.os.Looper.getMainLooper())
    }

    private var cursor: Uri = start
    private var rows: List<OeaStorage.Entry> = emptyList()
    private var shown = PAGE
    private var breadcrumb = ""

    /** Ancestors of a folder, root last, for the "is this inside the file?" check. */
    private fun ancestorsOf(folder: Uri): List<Uri> {
        val out = ArrayList<Uri>()
        var at: Uri? = folder
        var guard = 0
        while (at != null && guard++ < 64) {
            out.add(at)
            at = parent(at)
        }
        return out
    }

    /**
     * True when [destination] is the entry itself or lives inside it.
     *
     * A move into a subfolder of the moved folder would detach the subtree from the
     * tree, and some providers will happily start it and then fail halfway, leaving
     * the file in two places. It is refused before anything runs.
     */
    private fun wouldSwallow(destination: Uri): Boolean {
        if (!origin.isDirectory) return false
        return ancestorsOf(destination).any {
            OeaStorage.documentIdOf(it) == origin.documentId
        }
    }

    fun open() {
        val title = if (moving) "Move \"${origin.name}\" to" else "Copy \"${origin.name}\" to"
        kit.sheet(title, "Choose a folder. Use ↑ to go up a level.") { panel, dialog ->
            val body = LinearLayout(kit.context).apply { orientation = LinearLayout.VERTICAL }
            panel.addView(body, LinearLayout.LayoutParams(-1, -2))
            render(body, dialog)
        }
    }

    private fun render(body: LinearLayout, dialog: android.app.Dialog) {
        body.removeAllViews()
        breadcrumb = OeaStorage.documentName(kit.context, cursor) ?: "This folder"

        // --- where we are, and the way up -------------------------------------
        val here = kit.group(body)
        kit.row(
            here, R.drawable.oic_folder, breadcrumb,
            if (moving) "Move it into this folder" else "Copy it into this folder",
            chevron = false
        ) {
            choose(cursor, dialog)
        }
        val up = parent(cursor)
        if (up != null) {
            kit.row(here, R.drawable.oic_arrow_back, "Up one level", null, chevron = true) {
                cursor = up
                shown = PAGE
                load(body, dialog)
                render(body, dialog)
            }
        }

        // --- what is inside ---------------------------------------------------
        if (rows.isEmpty()) {
            kit.note(body, "No folders inside \"$breadcrumb\". The row above copies it here.")
            return
        }
        val group = kit.group(body)
        val folders = rows.filter { it.isDirectory }
        folders.take(shown).forEach { sub ->
            kit.row(group, R.drawable.oic_folder, sub.name, "Open", chevron = true) {
                cursor = sub.uri
                shown = PAGE
                load(body, dialog)
                render(body, dialog)
            }
        }
        if (folders.size > shown) {
            kit.row(
                group, R.drawable.oic_folder, "Show more folders",
                "${folders.size - shown} not shown", chevron = true
            ) {
                shown += PAGE
                render(body, dialog)
            }
        }
    }

    /** Lists the cursor folder on the caller's worker and swaps the sheet's contents. */
    private fun load(body: LinearLayout, dialog: android.app.Dialog) {
        val target = cursor
        body.removeAllViews()
        kit.note(body, "Reading…")
        Thread {
            val listing = list(target)
            // The kit holds a Context, not an Activity, so the posting is explicit.
            main.post {
                // The user may have pressed up while this was reading; a listing for a
                // folder we have left would otherwise replace the one on screen.
                if (cursor != target) return@post
                if (listing == null) {
                    body.removeAllViews()
                    kit.note(
                        body,
                        "Android did not let OEA read this folder. It may be read-only, or the " +
                            "grant may have been taken away."
                    )
                    return@post
                }
                rows = listing
                render(body, dialog)
            }
        }.apply { isDaemon = true }.start()
    }

    private fun choose(destination: Uri, dialog: android.app.Dialog) {
        if (wouldSwallow(destination)) {
            kotlin.runCatching {
                android.widget.Toast.makeText(
                    kit.context,
                    "A folder cannot be ${if (moving) "moved" else "copied"} into itself.",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            return
        }
        if (OeaStorage.documentIdOf(destination) == OeaStorage.documentIdOf(start)) {
            // Copying a file into the folder it already lives in makes a duplicate and
            // reports success, which reads as "done" for an action that changed nothing.
            kotlin.runCatching {
                android.widget.Toast.makeText(
                    kit.context, "It is already in this folder.", android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            return
        }
        dialog.dismiss()
        onChoose(destination)
    }

    /** Visible for the test that pins the "into itself" rule. */
    @Suppress("unused")
    internal fun swallows(destination: Uri): Boolean = wouldSwallow(destination)
}
