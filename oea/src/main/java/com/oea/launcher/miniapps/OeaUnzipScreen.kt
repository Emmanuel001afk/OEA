package com.oea.launcher.miniapps

import android.app.Activity
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.oea.launcher.R
import com.oea.launcher.ui.OeaAppKit
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.ui.OeaType
import java.util.concurrent.Executors

/**
 * What you see when you open a zip in Console.
 *
 * A zip is not a file you hand to another app: it is a container, and the useful
 * thing to do with it is show what is inside and open one of those. So this
 * screen is a browser too, over [OeaZip]'s directory rather than over a folder,
 * with the same back/sort/search habits as the Files tab so it does not feel
 * like a different program.
 *
 * Opening a member is where it gets honest. OEA can unpack the bytes, and the
 * bytes by themselves are not something to show: a `.jpg` out of a zip has no
 * file on disk for EMAGE to read, and a SAF URI cannot point inside another
 * file. So a member that is a picture or a video is written to a real file in
 * OEA's own cache first, given a `FileProvider` URI, and routed through the same
 * [OeaFileKinds] table the Files tab uses. Everything else is unpacked into
 * Console's own archive folder under `Download/OEA/Unpacked`, which is a real
 * place the user can find again.
 *
 * Nothing is kept that the user did not ask for: the cache file is a single slot
 * that is overwritten by the next preview, and it is cleared when the screen
 * goes away.
 */
internal class OeaUnzipScreen(
    private val host: Activity,
    kit: OeaKit
) {

    // An AppKit builds rows and sheets the way the rest of Console does, and it
    // extends OeaKit, so it is also what draws a chip.
    private val kit: OeaAppKit = OeaAppKit(host, kit.palette)

    val root: View
    private val bar: LinearLayout
    private val list: LinearLayout
    private val status: TextView
    private val empty: TextView

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "oea-unzip").apply { isDaemon = true }
    }

    private var uri: Uri? = null
    private var archiveName = ""
    private var directory: OeaZip.Directory = OeaZip.Directory()
    private var folder = ""          // "" is the archive's root
    private var query = ""
    private var busy = false
    private var token = 0
    private var preview: java.io.File? = null

    init {
        root = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(kit.palette.background)
        }
        bar = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        list = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        status = TextView(host).apply {
            typeface = OeaType.medium
            textSize = 12f
            setTextColor(kit.palette.textTertiary)
        }
        empty = TextView(host).apply {
            textSize = 13f
            setTextColor(kit.palette.textTertiary)
            gravity = Gravity.CENTER
            setPadding(kit.dp(24), kit.dp(32), kit.dp(24), kit.dp(32))
        }
        root.addView(
            bar, LinearLayout.LayoutParams(-1, -2).apply {
                leftMargin = kit.dp(16); rightMargin = kit.dp(16)
                topMargin = kit.dp(8); bottomMargin = kit.dp(4)
            }
        )
        root.addView(
            status, LinearLayout.LayoutParams(-1, -2).apply {
                leftMargin = kit.dp(16); rightMargin = kit.dp(16); bottomMargin = kit.dp(6)
            }
        )
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(empty, LinearLayout.LayoutParams(-1, -2))
    }

    // ------------------------------------------------------------------ opening

    /** Points the screen at an archive. This is the only entry point. */
    fun open(target: Uri, name: String, size: Long) {
        uri = target
        archiveName = name
        folder = ""
        query = ""
        busy = true
        directory = OeaZip.Directory()
        render()
        status.text = "Reading $name…"

        val generation = ++token
        worker.execute {
            val parsed = OeaZip.read(host, target, size)
            host.runOnUiThread {
                if (generation != token) return@runOnUiThread
                busy = false
                directory = parsed
                render()
            }
        }
    }

    // ------------------------------------------------------------------ drawing

    private fun render() {
        bar.removeAllViews()
        list.removeAllViews()

        bar.addView(
            kit.chip(if (folder.isEmpty()) "‹ Back" else "/" + folder.substringAfterLast('/'), false) {
                goUp()
            },
            LinearLayout.LayoutParams(-2, kit.dp(38)).apply { rightMargin = kit.dp(6) }
        )

        val error = directory.error
        if (error != null) {
            list.visibility = View.GONE
            empty.visibility = View.VISIBLE
            empty.text = "$archiveName\n\n$error"
            status.text = ""
            return
        }
        list.visibility = View.VISIBLE
        empty.visibility = if (visibleEntries().isEmpty()) View.VISIBLE else View.GONE
        if (empty.visibility == View.VISIBLE) {
            empty.text = if (query.isBlank()) "This folder inside the archive is empty." else "Nothing here matches \"$query\"."
        }

        val files = visibleEntries()
        status.text = "$archiveName · ${files.count { !it.isDirectory }} files " +
            (if (folder.isEmpty()) "" else "in /$folder")
        if (directory.comment.isNotBlank()) {
            status.text = status.text.toString() + " · \"${directory.comment.take(60)}\""
        }

        val group = kit.group(list)
        files.forEach { member ->
            val label = member.name.substringAfterLast('/').ifBlank { member.name }
            if (member.isDirectory) {
                kit.row(group, R.drawable.oic_folder, label, "Folder", chevron = true) {
                    folder = member.name.trimEnd('/')
                    query = ""
                    render()
                }
            } else {
                val size = humanSize(member.size)
                val note = member.reasonUnreadable
                kit.row(
                    group,
                    OeaFileKinds.iconFor(OeaFileKinds.kindOfName(member.name)),
                    label,
                    if (note != null) "$size · $note" else size,
                    chevron = note == null
                ) {
                    if (note != null) {
                        explain("Cannot open $label", "$label is $note. It is listed so you know " +
                            "the archive contains it, and nothing is written.")
                    } else {
                        unpackAndOpen(member)
                    }
                }
            }
        }
    }

    private fun visibleEntries(): List<OeaZip.Member> {
        val prefix = if (folder.isEmpty()) "" else folder.trimEnd('/') + "/"
        val inFolder = directory.members.filter { m ->
            m.name.startsWith(prefix) && m.name != prefix
        }
        // One level at a time: a member deeper than this folder is shown as the
        // folder that contains it, which is what makes descent possible.
        val oneLevel = inFolder.filter { m ->
            val rest = m.name.substring(prefix.length)
            rest.isNotEmpty() && (!rest.contains('/') || rest.indexOf('/') == rest.length - 1)
        }.map { m ->
            if (m.name.endsWith("/")) m else m
        }.distinctBy { it.name }
        val filtered = if (query.isBlank()) oneLevel else oneLevel.filter {
            it.name.contains(query, ignoreCase = true)
        }
        return filtered.sortedWith(
            compareByDescending<OeaZip.Member> { it.isDirectory }
                .thenBy { it.name.lowercase() }
        )
    }

    private fun goUp() {
        if (folder.isEmpty()) {
            // Already at the archive's root: callers close the screen instead.
            onClose?.invoke()
            return
        }
        folder = folder.substringBeforeLast('/', "")
        query = ""
        render()
    }

    /** Set by the Files tab so backing out of the archive root returns to it. */
    var onClose: (() -> Unit)? = null

    // ---------------------------------------------------------------- unpacking

    /**
     * Unpacks one member and hands it to the app that owns its kind.
     *
     * The unwritten rule here is that a media preview goes through a real file:
     * a URI cannot address bytes inside another file, and EMAGE and VIP both read
     * ordinary paths for their own library. Everywhere else the bytes are written
     * where the user can find them, which is `Download/OEA/Unpacked`.
     */
    private fun unpackAndOpen(member: OeaZip.Member) {
        val target = uri ?: return
        val label = member.name.substringAfterLast('/').ifBlank { member.name }
        status.text = "Unpacking $label…"
        val generation = token

        // The path check happens before a single byte is read, not after: a name
        // that would climb out of the folder must never reach the writer at all.
        val safe = OeaZip.safeRelativePath(member.name)
        if (safe == null) {
            status.text = ""
            explain(
                "Refused: $label",
                "This member's name is \"${member.name}\", which points outside the folder " +
                    "it would be written to. Members like that are how archive extractors get " +
                    "exploited, so OEA will not write it."
            )
            return
        }

        // Decided by name, not by header: the destination folder depends on what
        // this says, so the bytes cannot be read before the decision is made. A
        // member whose name lies is still routed correctly by the app that opens
        // it, which sniffs the file it was given.
        val kind = OeaFileKinds.decide(safe.substringAfterLast('/'), null)
        val route = OeaFileKinds.routeFor(kind.kind)
        // A picture or a video has to exist as a real file before its app can read
        // it, and it belongs in the cache because it is a preview rather than a
        // decision to keep anything. Everything else lands where the user can find it.
        val destination = if (route == OeaFileKinds.Route.SYSTEM) unpackFolder() else cacheFolder()
        val file = java.io.File(destination, uniqueName(destination, safe.substringAfterLast('/')))

        worker.execute {
            // Streamed straight to the file, so a 400 MB member is unpacked in 64 KB
            // steps rather than allocated in memory first. This is what removed the
            // old 32 MB ceiling.
            val result = OeaZip.extractTo(host, target, member, file, onProgress = { done, total ->
                if (total > 0) host.runOnUiThread {
                    if (generation == token) {
                        status.text = "Unpacking $label… ${(done * 100 / total)}%"
                    }
                }
            })
            host.runOnUiThread {
                if (generation != token) {
                    file.delete()
                    return@runOnUiThread
                }
                status.text = ""
                result.onFailure { error ->
                    explain("Cannot unpack $label", error.message ?: "The member could not be unpacked.")
                }.onSuccess { size ->
                    deliver(kind, route, file, label, size)
                }
            }
        }
    }

    /** Where a preview lives: inside OEA's cache, which Android may reclaim. */
    private fun cacheFolder(): java.io.File = java.io.File(host.cacheDir, "unzip").apply { mkdirs() }

    /**
     * Opens an already-unpacked member with the app that owns it.
     *
     * The bytes are on disk by now, so this only has to choose: hand the file to
     * the OEA app for its kind, or say where it is. [size] is what the writer
     * reported, not what the directory claimed, so the message cannot overstate.
     */
    private fun deliver(kind: OeaFileKinds.Verdict, route: OeaFileKinds.Route, file: java.io.File, label: String, size: Long) {
        if (route == OeaFileKinds.Route.SYSTEM) {
            explain(
                "Unpacked to ${file.parentFile?.name}",
                "$label is ${humanSize(size)} and is now at ${folderHint(file)}. " +
                    "OEA has no reader for this kind of file, so it is yours to open with another app."
            )
            return
        }

        // The authority is the application id plus ".fileprovider", which is what
        // the manifest's provider element declares. It is derived rather than
        // written out because a hard-coded value here and a ${applicationId} there
        // disagree the moment the app id changes, and the failure is a crash.
        val authority = host.packageName + ".fileprovider"
        val share = runCatching {
            androidx.core.content.FileProvider.getUriForFile(host.applicationContext, authority, file)
        }.getOrNull()
        if (share == null) {
            explain("Unpacked", "$label was unpacked to ${folderHint(file)} but could not be handed to " +
                "${route.label}, because OEA's file provider does not cover that folder.")
            return
        }
        val intent = OeaFileKinds.intentFor(host, share, kind)
        if (intent == null) {
            // Console reads a PDF, a text file or an APK itself, so there is no
            // intent to start: say where it is and let the Files tab open it.
            explain(
                "Unpacked",
                "$label is at ${folderHint(file)}. It opens in ${route.label}, so open it from the " +
                    "Files tab once it is unpacked where you keep things."
            )
            preview = file
            return
        }
        preview = file
        runCatching { host.startActivity(intent) }.onFailure {
            explain("Unpacked", "$label was unpacked to ${folderHint(file)}, but ${route.label} could not be started.")
        }
    }

    private fun unpackFolder(): java.io.File {
        val base = host.getExternalFilesDir(null) ?: host.filesDir
        return java.io.File(base, "Unpacked")
    }

    private fun folderHint(file: java.io.File): String =
        file.parentFile?.let { "OEA / Unpacked / ${it.name}" } ?: "OEA's own folder"

    /** Does not overwrite: "photo.jpg" becomes "photo (2).jpg" if taken. */
    private fun uniqueName(directory: java.io.File, name: String): String {
        val candidate = java.io.File(directory, name)
        if (!candidate.exists()) return name
        val stem = name.substringBeforeLast('.', name)
        val extension = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var n = 2
        while (n < 500) {
            val next = "$stem ($n)$extension"
            if (!java.io.File(directory, next).exists()) return next
            n++
        }
        return "$stem (${System.currentTimeMillis()})$extension"
    }

    /**
     * Says something the user needs to read and cannot miss.
     *
     * A toast is right for "started" and wrong for "this member was refused",
     * which is a sentence worth reading twice, so this is a sheet with the text
     * in it and nothing else to tap.
     */
    private fun explain(title: String, message: String) {
        kit.sheet(title, null) { panel, dialog ->
            kit.note(panel, message)
            panel.addView(
                kit.chip("Close", false) { dialog.dismiss() },
                LinearLayout.LayoutParams(-2, kit.dp(38)).apply { topMargin = kit.dp(10) }
            )
        }
    }

    private fun humanSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        bytes < 1024L * 1024 * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
        else -> String.format("%.1f GB", bytes / 1024.0 / 1024.0 / 1024.0)
    }

    /** Releases the worker and the preview file. Called when the screen goes away. */
    fun detach() {
        token++
        preview?.let { runCatching { it.delete() } }
        preview = null
        worker.shutdown()
    }
}
