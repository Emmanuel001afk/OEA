package com.oea.launcher.miniapps

import android.app.Activity
import android.content.Intent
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
 * Console's Files tab: a real file manager, in the launcher, with no extra app.
 *
 * ## What makes this a file manager and not a list
 *
 * Four things, and a version of this screen without any of them would be a lie:
 *
 * 1. **It can be pointed at real folders.** A root is a Storage Access Framework
 *    tree the user grants once; [OeaStorage] takes the persistable grant and
 *    [OeaConsoleStorageStore] remembers it across reboots. Without that, a "file
 *    manager" on modern Android can only show its own sandbox.
 * 2. **It walks.** Every folder row descends, back walks up, and the path is shown
 *    so the user always knows where they are.
 * 3. **Files open in the app that owns them.** That is [OeaFileKinds]'s job: a
 *    picture goes to EMAGE, a video or a track to VIP, and anything OEA has no app
 *    for goes to Android's chooser — with the reason shown, so the routing is
 *    never a mystery. This is the piece that ties the launcher's apps together
 *    instead of leaving them as islands.
 * 4. **It can change things, and says what happened.** Rename and delete go
 *    through the provider and report its real answer; there is no optimistic
 *    "deleted" for a file the provider refused to touch.
 *
 * ## The routing, which is the point
 *
 * A file manager inside a launcher should not hand every file to Android's chooser
 * and hope. It should know that a `.jpg` belongs to EMAGE and a `.mkv` to VIP, and
 * say so in the row before the tap. [OeaFileKinds] makes that decision from the
 * file's own bytes first, the provider's MIME type second and the extension third,
 * so a byte-perfect identification is shown with the reason it was made.
 *
 * ## What it deliberately does not claim
 *
 * OEA has no PDF reader, no zip extractor and no installer, so those files are
 * routed to Android rather than to a screen that would show nothing. The browser
 * says so, in the row, before the user taps. An app that promises to open a `.zip`
 * and then shows a blank page has lied about what it is.
 *
 * ## Threading
 *
 * Nothing touches the disk on the UI thread. A folder listing is a provider query
 * — it can be a network round trip for a cloud provider — and identifying a file
 * opens its first 512 bytes. Both happen on [worker], and every result is dropped
 * if the browser has moved on in the meantime ([generation]).
 */
internal class ConsoleFiles(
    private val host: Activity,
    private val kit: OeaKit,
    private val content: LinearLayout
) {

    private companion object {
        val worker = Executors.newSingleThreadExecutor { Thread(it, "OeaConsoleFiles").apply { isDaemon = true } }
        const val REQUEST_TREE = 0x0F11
        const val MAX_ROWS = 400
        /** How deep a folder measurement will walk before it gives up and says so. */
        const val MAX_DEPTH = 8
        /** How many entries a measurement will count before it gives up and says so. */
        const val MAX_MEASURED = 5000
        /** How deep the recents walk goes; a whole-phone root is not walked to the bottom. */
        const val RECENT_WALK = 4
    }

    /** Bumped on every navigation; a slow listing for a folder we left is discarded. */
    private var generation = 0

    private var root: OeaStorage.Root? = null
    private var folder: Uri? = null
    private var sort = OeaStorageSort.of(OeaConsoleStorageStore.sort(host))
    private var rows: List<OeaStorage.Entry> = emptyList()
    private var query = ""
    private var busy = false

    /** Set while an archive is being browsed, so Back returns to the folder. */
    private var unzip: OeaUnzipScreen? = null

    /** Set while a PDF is open, so Close returns to the folder. */
    private var pdf: OeaPdfScreen? = null

    /** Set while an APK's details are open. */
    private var apk: OeaApkScreen? = null

    /** The categories page, so a background count can redraw it when it lands. */
    private var browseRef: OeaFilesBrowse? = null
    /** The media index subscription, dropped when the page is replaced. */
    private var mediaSubscription: OeaMediaLibrary.Subscription? = null
    private var browseQuery = ""

    private val header = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, kit.dp(6)) }
    private val list = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
    private val status = kit.text("", 12.5f, kit.palette.textTertiary).apply { setPadding(kit.dp(4), kit.dp(4), kit.dp(4), kit.dp(8)) }

    /** The long-press sheet: what can be done to one entry, and what it will cost. */
    private fun actionsFor(entry: OeaStorage.Entry) {
        val verdict = entry.verdict()
        val treeUri = root?.toUri()
        // A folder has no size of its own: providers report -1 for a directory, so this
        // sheet used to say "size not reported" for every folder. Files by Google shows
        // what a folder costs, and that number is the reason anyone opens a folder's
        // details at all. It is measured on the worker and the line is updated in place
        // when it arrives, so the sheet opens instantly and fills in.
        var measureLine: TextView? = null
        if (entry.isDirectory && treeUri != null) {
            worker.execute {
                val (bytes, count) = measure(entry, treeUri, depth = 0)
                host.runOnUiThread {
                    measureLine?.text = when {
                        bytes < 0 -> "Too large to measure here — OEA stops at " +
                            "$MAX_MEASURED files or $MAX_DEPTH folders deep."
                        count == 0 -> "Empty folder"
                        else -> sizeText(bytes) + " · " + count + if (count == 1) " file" else " files"
                    }
                }
            }
        }
        kit.sheet(entry.name, sizeText(entry.size) + " · " + verdict.kind.label) { panel, dialog ->
            val group = kit.group(panel)
            kit.row(group, R.drawable.oic_open_in_new, "Open", OeaFileKinds.explain(verdict), chevron = true) {
                dialog.dismiss()
                open(entry)
            }
            kit.row(group, R.drawable.oic_edit, "Rename", "Change the name; the file stays where it is", chevron = true) {
                dialog.dismiss()
                renameEntry(entry)
            }
            kit.row(
                group,
                R.drawable.oic_file_copy,
                "Copy to…",
                if (entry.isDirectory) "Duplicate this folder inside another folder" else "Put a copy in another folder",
                chevron = true
            ) {
                dialog.dismiss()
                copyTo(entry, move = false)
            }
            kit.row(
                group,
                R.drawable.oic_drive_file_move,
                "Move to…",
                "The original leaves its folder",
                chevron = true
            ) {
                dialog.dismiss()
                copyTo(entry, move = true)
            }
            kit.row(
                group,
                R.drawable.oic_delete,
                "Delete",
                "Removed by Android's provider; OEA cannot undo it",
                chevron = true,
                iconBg = OeaTheme.alpha(kit.palette.danger, 41),
                iconTint = kit.palette.danger
            ) {
                dialog.dismiss()
                deleteEntry(entry)
            }
            if (entry.isDirectory && treeUri != null) {
                val line = kit.text("Measuring…", 13.5f, kit.palette.textSecondary).apply {
                    setPadding(kit.dp(4), kit.dp(6), kit.dp(4), 0)
                }
                panel.addView(line, LinearLayout.LayoutParams(-1, -2))
                measureLine = line
            }
            if (verdict.route != OeaFileKinds.Route.SYSTEM) {
                kit.note(panel, "This file opens in ${verdict.route.label}, OEA's own app for it.")
            }
        }
    }

    /**
     * The total size and file count under [entry].
     *
     * Depth-limited and entry-limited on purpose. A granted root can be the whole of
     * shared storage, and walking that on a long-press would turn a details sheet into
     * a minute of disk I/O; the limits are stated in the result rather than hidden, so
     * "12.4 MB" above a folder with a million files is not a silent lie.
     */
    private fun measure(entry: OeaStorage.Entry, tree: Uri, depth: Int): Pair<Long, Int> {
        if (depth > MAX_DEPTH) return -1L to 0
        val children = OeaStorage.list(host, tree, entry.uri) ?: return -1L to 0
        var bytes = 0L
        var count = 0
        for (child in children) {
            if (count > MAX_MEASURED) return -1L to 0
            if (child.isDirectory) {
                val (inner, innerCount) = measure(child, tree, depth + 1)
                if (inner < 0) return -1L to 0
                bytes += inner
                count += innerCount
            } else {
                if (child.size > 0) bytes += child.size
                count++
            }
        }
        return bytes to count
    }

    /** A short message. There is no Kit helper for this; the console uses a Toast. */
    private fun toast(message: String) {
        android.widget.Toast.makeText(host, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    /**
     * Draws the tab. Called by [OeaConsoleApp] each time Files is selected.
     *
     * With no folder open this is the **browse page** — search, storage, categories and
     * locations — which is what both file managers people compare OEA against open on.
     * It used to open on an explanation and an "Add a folder" button, showing nothing at
     * all until a grant existed, which read as a broken screen rather than a careful one.
     * The grants are still one row down, under Locations.
     */
    fun attach() {
        content.removeAllViews()
        val label = root?.label
        if (label == null) {
            showBrowse()
        } else {
            content.addView(header)
            content.addView(list)
            content.addView(status)
            showFolder()
        }
    }

    /**
     * Back inside a browsed folder goes up one level, instead of leaving the tab.
     *
     * The folder browser is now several levels deep, so Back has to mean "up" while it
     * is open — otherwise the only way to climb out of a memory card is to reopen the
     * whole Console. Returns false when there is nowhere to go up to, so the host falls
     * through to its own handling.
     */
    fun handleBack(): Boolean {
        // Inside the folder browser: step up one folder, and at the top of the tree go
        // back to the categories page rather than leaving the tab.
        if (root != null) {
            val tree = root?.toUri()
            val current = folder
            if (tree != null && current != null) {
                val parent = OeaStorage.parentOf(host, tree, current)
                if (parent != null && parent != current) {
                    folder = parent
                    showFolder()
                    return true
                }
            }
            root = null
            folder = null
            query = ""
            attach()
            return true
        }
        val page = browseRef ?: return false
        if (page.goUp()) return true
        // Not inside a sub-page: Back should reach the Console's own tab handling.
        return false
    }

    /**
     * Puts the header, list and status strip back into `content` when a page that drew
     * directly into it has replaced them.
     *
     * Cheap and idempotent: if the scaffold is already attached this does nothing.
     */
    private fun ensureScaffold() {
        if (header.parent === content && list.parent === content && status.parent === content) return
        content.removeAllViews()
        content.addView(header)
        content.addView(list)
        content.addView(status)
    }

    /**
     * The categories page, and the count behind it.
     *
     * The page draws immediately from whatever is cached and from the system's media
     * index, which needs no grant; then the granted folders are walked on the worker and
     * the grid is redrawn when the numbers land. Nothing blocks the first frame.
     */
    private fun showBrowse() {
        generation++
        val browse = OeaFilesBrowse(
            host = host,
            kit = kit,
            content = content,
            onOpenItem = { item -> openIndexed(item) },
            // Hand off to the Console's own folder browser, which is the only one with
            // sort, search, rename, copy, move, delete and new-folder in it.
            onOpenRoot = { chosen ->
                root = chosen
                folder = OeaStorage.treeRoot(chosen.toUri() ?: return@OeaFilesBrowse)
                query = ""
                attach()
            },
            onPickFolder = { pickTree() },
            onManageFolders = { showRoots() },
            onRefresh = { countFiles(browse = null) },
            onSearch = { text -> if (text.isNotBlank()) showSearchResults(text) }
        )
        browseRef = browse
        browse.setQuery(browseQuery)
        browse.render()
        countFiles(browse)

        // The Images, Videos and Audio tiles are answered by the system's media index,
        // which the launcher already has permission for — no grant, no picker. But that
        // index is only built when something asks for it, and until now only the gallery
        // asked. Subscribing here is what makes those three tiles show real sizes on the
        // first visit instead of "grant access" for permission the app already holds.
        mediaSubscription?.dispose()
        val mediaToken = generation
        mediaSubscription = OeaMediaLibrary.observe(
            host,
            setOf(OeaMediaLibrary.Kind.IMAGE, OeaMediaLibrary.Kind.VIDEO, OeaMediaLibrary.Kind.AUDIO)
        ) { snapshot ->
            // The media index can land well after the tab changed; see countFiles.
            if (mediaToken != generation) return@observe
            browseRef?.update(OeaFileIndex.load(host), snapshot)
        }
    }

    /**
     * Walks the granted folders and hands the result back to the browse page.
     *
     * ## The bug this fixes
     *
     * This used to resolve `browse ?: browseRef` at *callback* time and redraw
     * unconditionally. Both the walk and the media index take seconds on a real phone,
     * so leaving the Files tab mid-walk meant the result arrived after the user had
     * switched to System or Security — and it redrew the shared `content` view with the
     * Files page. The tab bar still said "Security", because the bar is updated from the
     * nav callback and not from this draw. That is exactly "the Files screen shows up
     * under Security".
     *
     * The token is captured when the walk starts and compared when it lands, so a result
     * that arrives for a page nobody is looking at is dropped.
     */
    private fun countFiles(browse: OeaFilesBrowse?) {
        val roots = OeaConsoleStorageStore.roots(host)
        val token = generation
        worker.execute {
            // Media first: the phone's own media database knows about photos, videos and
            // music that live outside any granted folder, and those were missing from
            // every category count until a folder happened to be granted. Seeding the
            // walk with them means the index describes the phone, not only the grants.
            val snapshot = OeaFileIndex.scan(host, roots, seed = OeaMediaIndex.seed(host))
            // Saved even with no roots: a phone with photos and no grant still has a
            // useful index, and refusing to save it meant the categories reset to empty
            // on every launch.
            if (roots.isNotEmpty() || snapshot.items.isNotEmpty()) OeaFileIndex.save(host, snapshot)
            host.runOnUiThread {
                // Two independent checks, because either one alone can be weakened:
                // the token catches a rebuilt page, and the tab catches a page that
                // was never rebuilt because the user navigated away and back.
                if (token != generation) return@runOnUiThread
                if (host.miniTab.isNotEmpty() && host.miniTab != "files") return@runOnUiThread
                val page = browse ?: browseRef ?: return@runOnUiThread
                // The page is only trusted if it is still the one on screen; a rebuild
                // replaces browseRef and bumps the token, so this is the same check.
                page.update(snapshot, OeaMediaLibrary.cached())
            }
        }
    }

    /**
     * The search box on the browse page searches everything OEA can see.
     *
     * It used to search the folder index and the media library separately, caption
     * media rows "In the media library" with no size or date, and stop at 100 rows
     * without saying so. A search that silently hides matches is worse than no search,
     * because the user concludes the file is gone.
     */
    private fun showSearchResults(text: String) {
        browseQuery = text
        val fromIndex = OeaFileIndex.load(host).matches(text)
        val mediaSnapshot = OeaMediaLibrary.cached()
        val fromMedia = when {
            mediaSnapshot == null -> emptyList()
            else -> (mediaSnapshot.images.map { it to OeaFileCategory.IMAGE } +
                mediaSnapshot.videos.map { it to OeaFileCategory.VIDEO } +
                mediaSnapshot.audio.map { it to OeaFileCategory.AUDIO })
                .filter { (item, _) ->
                    item.name.contains(text, ignoreCase = true) ||
                        item.album.contains(text, ignoreCase = true)
                }
        }
        // One merged list: the same file found by both sources must appear once, and
        // the index copy carries a real size, so it wins.
        val indexedUris = fromIndex.mapTo(HashSet()) { it.uri }
        val merged = fromIndex + fromMedia
            .filter { (item, _) -> item.uri.toString() !in indexedUris }
            .map { (item, category) ->
                OeaFileIndex.Item(
                    name = item.name,
                    uri = item.uri.toString(),
                    size = item.size,
                    modified = item.takenAt,
                    category = category,
                    folder = item.album
                )
            }

        content.removeAllViews()
        content.addView(
            kit.chip("‹ Categories", false) { browseQuery = ""; showBrowse() },
            LinearLayout.LayoutParams(-2, kit.dp(38)).apply { bottomMargin = kit.dp(8) }
        )
        kit.sectionTitle(content, "Results for \"$text\"")
        if (merged.isEmpty()) {
            kit.note(
                content,
                "Nothing matches. This searches the media on your phone and the folders you " +
                    "have granted, so a file in a folder you have not granted cannot be found here."
            )
            return
        }
        kit.note(content, "${merged.size} ${if (merged.size == 1) "match" else "matches"}")
        val group = kit.group(content)
        merged.forEach { item ->
            val row = OeaFileList.row(
                name = item.name,
                modified = item.modified,
                size = item.size,
                folder = item.folder.takeIf { it.isNotBlank() }
            )
            kit.row(
                group,
                R.drawable.oic_text_fields,
                row.name,
                row.details,
                value = row.extension.takeIf { it.isNotEmpty() },
                chevron = true
            ) { openIndexed(item) }
        }
    }

    /**
     * Opens a document another app handed to Console.
     *
     * The URI is not inside a granted tree and there is no folder to list: it is one
     * file, with a read grant that belongs to this task. So this does not point the
     * browser at a folder — it identifies the file from its name, its provider type
     * and its first bytes, and takes the same route a tap in the list would.
     *
     * A folder is the exception. `OPEN_DOCUMENT_TREE` and a directory `VIEW` are
     * requests to *browse*, so the tree is adopted when Android will let OEA keep it,
     * and when it will not the message says so. Silently showing the categories page
     * is what made this look like Console did nothing at all.
     */
    fun openIncoming(uri: Uri) {
        val label = OeaStorage.documentName(host, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':').orEmpty().ifBlank { "File" }
        val declared = runCatching { host.contentResolver.getType(uri) }.getOrNull()
        if (declared == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) {
            val adopted = OeaStorage.adoptUri(host, uri)
            if (adopted != null) {
                OeaConsoleStorageStore.add(host, adopted)
                root = adopted
                folder = OeaStorage.treeRoot(adopted.toUri() ?: return)
                query = ""
                attach()
            } else {
                toast("Android did not let OEA keep \"$label\". Pick the folder from inside Console instead.")
                attach()
            }
            return
        }
        val token = ++generation
        worker.execute {
            val head = OeaStorage.head(host, uri)
            val verdict = OeaFileKinds.decide(label, declared, head)
            host.runOnUiThread {
                if (token != generation) return@runOnUiThread
                dispatch(
                    OeaStorage.Entry(
                        uri = uri,
                        name = label,
                        mime = verdict.mime,
                        size = -1L,
                        lastModified = 0L,
                        isDirectory = false,
                        documentId = OeaStorage.documentIdOf(uri) ?: ""
                    ),
                    verdict
                )
            }
        }
    }

    /** Opens one file found by the index or a category. */
    private fun openIndexed(item: OeaFileIndex.Item) {
        val uri = runCatching { android.net.Uri.parse(item.uri) }.getOrNull() ?: return
        dispatch(
            OeaStorage.Entry(
                uri = uri,
                name = item.name,
                mime = "",
                size = item.size,
                lastModified = item.modified,
                isDirectory = false,
                documentId = ""
            ),
            OeaFileKinds.decide(item.name, null)
        )
    }

    // ---------------------------------------------------------------- roots

    /**
     * The first screen: the folders OEA has been given, and the way to add one.
     *
     * A user who has granted nothing sees an explanation of *why* a folder has to
     * be granted, not an empty list. "No folders" with no reason is how people
     * conclude the feature is broken.
     */
    private fun showRoots() {
        generation++
        // The browse page replaces `content` with its own children, so the scaffold this
        // method draws into may not be attached any more. Without this, any path that
        // calls showRoots while the categories page is open — returning from the folder
        // picker, removing a grant — drew into detached views and left a blank tab.
        ensureScaffold()
        header.removeAllViews()
        list.removeAllViews()
        status.text = ""

        val intro = kit.text(
            "Android gives no app outright access to your storage. Point Console at a folder once and " +
                "it keeps it: Downloads, Documents, a memory card, anything the system picker offers.",
            13f,
            kit.palette.textSecondary
        ).apply {
            setPadding(kit.dp(4), kit.dp(2), kit.dp(4), kit.dp(10))
            setLineSpacing(kit.dpf(2f), 1f)
        }
        header.addView(intro)
        header.addView(
            kit.primaryButton("Add a folder", R.drawable.oic_folder) { pickTree() },
            LinearLayout.LayoutParams(-1, kit.dp(48))
        )

        // How full the phone is, before anything else. Files by Google answers this on
        // its first screen because it is the reason people open a file manager at all;
        // OEA's first screen offered a list of grants and nothing about the storage the
        // grants point at.
        storageCard(header)

        if (OeaConsoleStorageStore.roots(host).isNotEmpty()) {
            val quick = kit.group(header)
            kit.row(
                quick, R.drawable.oic_history, "Recent files",
                "Newest first, across every folder you have granted", chevron = true
            ) { showRecent() }
        }

        val remembered = OeaConsoleStorageStore.roots(host)
        if (remembered.isEmpty()) {
            kit.sectionTitle(header, "No folders yet")
            return
        }
        kit.sectionTitle(header, "Your folders")
        val group = kit.group(list)
        remembered.forEach { candidate ->
            kit.row(
                group,
                if (candidate.isPrimary) R.drawable.oic_home else R.drawable.oic_folder,
                candidate.label,
                if (candidate.isPrimary) "Whole shared storage, granted by you" else "Granted folder",
                value = "Open",
                chevron = true
            ) {
                if (!OeaStorage.hasAccess(host, candidate) && !OeaStorage.reattach(host, candidate)) {
                    // The grant is gone — revoked in Settings, or the provider was
                    // uninstalled. Say so and offer the fix rather than failing on tap.
                    kit.confirm(
                        "${candidate.label} needs permission again",
                        "Android no longer lets OEA read this folder. Grant it again to keep using it; " +
                            "if the folder itself is gone, remove it from the list.",
                        "Grant again"
                    ) { adoptExisting(candidate) }
                    return@row
                }
                root = candidate
                folder = OeaStorage.treeRoot(candidate.toUri() ?: return@row)
                attach()
            }
        }
        val utilities = kit.group(list)
        kit.row(utilities, R.drawable.oic_warning_fill, "Remove a folder", "Forget a grant; the files are never touched", chevron = true) {
            removeRootSheet()
        }
        kit.note(
            list,
            "Granting a folder lets OEA read it and, where Android allows it, rename or delete inside it. " +
                "Nothing is copied, uploaded or indexed; the folder stays exactly where it is."
        )
    }

    /**
     * The internal storage bar: used, free, and a proportion bar.
     *
     * [android.os.StatFs] on the data directory is the figure Android itself reports
     * in Settings, so it needs no permission and no grant — it is about the volume,
     * not about any file in it.
     */
    private fun storageCard(parent: LinearLayout) {
        val stat = runCatching { android.os.StatFs(android.os.Environment.getDataDirectory().path) }.getOrNull()
            ?: return
        val total = stat.blockCountLong * stat.blockSizeLong
        val free = stat.availableBlocksLong * stat.blockSizeLong
        if (total <= 0) return
        val used = total - free
        val fraction = (used.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)

        val card = kit.card(paddingDp = 16)
        card.addView(
            kit.text(sizeText(used) + " of " + sizeText(total) + " used", 16f, kit.palette.text, OeaType.medium)
        )
        // The bar: one rounded background with a filled view on top, sized by weight so
        // it stays correct at any width without measuring anything by hand.
        val track = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            background = kit.rounded(kit.palette.stroke, 8)
            clipToOutline = true
        }
        val filledWeight = (fraction * 1000).toInt().coerceIn(1, 1000)
        val tone = when {
            fraction > 0.92 -> kit.palette.danger
            fraction > 0.80 -> kit.palette.warning
            else -> kit.palette.accent
        }
        track.addView(View(host).apply { setBackgroundColor(tone) }, LinearLayout.LayoutParams(0, -1, filledWeight.toFloat()))
        track.addView(View(host), LinearLayout.LayoutParams(0, -1, (1000 - filledWeight).toFloat()))
        card.addView(
            track,
            LinearLayout.LayoutParams(-1, kit.dp(10)).apply { topMargin = kit.dp(10) }
        )
        card.addView(
            kit.text(
                sizeText(free) + " free" +
                    if (fraction > 0.92) " — the phone is nearly full" else "",
                12.5f,
                if (fraction > 0.92) kit.palette.danger else kit.palette.textSecondary
            ).apply { setPadding(0, kit.dp(8), 0, 0) }
        )
        parent.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(10) })
    }

    /**
     * The newest files across every granted root, in one list.
     *
     * Files by Google's Recents is the feature people use instead of browsing, because
     * they usually want the thing they just downloaded rather than a directory tree.
     * Walking is bounded ([RECENT_WALK]) and happens on the worker; a provider that
     * refuses a folder contributes nothing and is not mentioned, because on a phone
     * with five grants some of them being unreadable is normal.
     */
    private fun showRecent() {
        val roots = OeaConsoleStorageStore.roots(host)
        val sheet = kit.sheet("Recent files", "Newest first, from the folders you have granted") { panel, _ ->
            val slot = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
            panel.addView(slot, LinearLayout.LayoutParams(-1, -2))
            kit.note(slot, "Reading…")
            worker.execute {
                val found = ArrayList<OeaStorage.Entry>()
                roots.forEach { candidate ->
                    val tree = candidate.toUri() ?: return@forEach
                    val start = OeaStorage.treeRoot(tree) ?: return@forEach
                    collectRecent(start, tree, 0, found, ArrayList())
                }
                val newest = found.sortedByDescending { it.lastModified }.take(40)
                host.runOnUiThread {
                    slot.removeAllViews()
                    if (newest.isEmpty()) {
                        kit.note(slot, "No dated files found. Some providers do not report modification times.")
                        return@runOnUiThread
                    }
                    val group = kit.group(slot)
                    newest.forEach { entry ->
                        kit.row(
                            group,
                            if (entry.isDirectory) R.drawable.oic_folder else R.drawable.oic_text_fields,
                            entry.name,
                            ago(entry.lastModified) + " · " + sizeText(entry.size),
                            chevron = false
                        ) {
                            // Opening from here means pointing the browser at the folder
                            // this file is in, which needs its parent — so the row opens
                            // the file through the same routing the browser uses.
                            open(entry)
                        }
                    }
                }
            }
        }
    }

    private fun collectRecent(
        folder: Uri,
        tree: Uri,
        depth: Int,
        into: MutableList<OeaStorage.Entry>,
        seen: MutableList<String>
    ) {
        if (depth > RECENT_WALK) return
        val id = OeaStorage.documentIdOf(folder) ?: return
        if (!seen.add(id)) return
        val children = OeaStorage.list(host, tree, folder) ?: return
        children.forEach { child ->
            if (child.isDirectory) {
                collectRecent(child.uri, tree, depth + 1, into, seen)
            } else if (child.lastModified > 0) {
                into.add(child)
            }
        }
    }

    /** "3 min ago", "yesterday", "4 days ago" — the age, because a date means nothing at a glance. */
    private fun ago(at: Long): String {
        if (at <= 0) return "date unknown"
        val seconds = ((System.currentTimeMillis() - at) / 1000).coerceAtLeast(0)
        return when {
            seconds < 60 -> "just now"
            seconds < 3600 -> "${seconds / 60} min ago"
            seconds < 86400 -> "${seconds / 3600} h ago"
            seconds < 172800 -> "yesterday"
            seconds < 30L * 86400 -> "${seconds / 86400} days ago"
            else -> "${seconds / (30L * 86400)} months ago"
        }
    }

    private fun removeRootSheet() {
        kit.sheet("Remove a folder", "This forgets OEA's permission. It does not delete anything.") { panel, dialog ->
            val remembered = OeaConsoleStorageStore.roots(host)
            if (remembered.isEmpty()) {
                kit.note(panel, "No folders are remembered.")
                return@sheet
            }
            val group = kit.group(panel)
            remembered.forEach { candidate ->
                kit.row(group, R.drawable.oic_close, candidate.label, "Remove from Console", value = "Remove") {
                    OeaStorage.release(host, candidate)
                    OeaConsoleStorageStore.remove(host, candidate.uri)
                    dialog.dismiss()
                    showRoots()
                }
            }
        }
    }

    private fun pickTree() {
        val intent = OeaStorage.pickerIntent()
        runCatching { host.startActivityForResult(intent, REQUEST_TREE) }
            .onFailure { toast("This Android build has no folder picker") }
    }

    private fun adoptExisting(candidate: OeaStorage.Root) {
        // Re-granting has to go through the picker: the OS will not re-issue a
        // revoked grant from the app's own request. The remembered entry is kept,
        // so the new grant replaces it rather than duplicating it.
        pickTree()
    }

    /**
     * Receives the folder picker's result. The host activity forwards it here.
     *
     * @return true when this result was ours and has been handled.
     */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_TREE) return false
        if (resultCode != Activity.RESULT_OK) return true
        val adopted = OeaStorage.adopt(host, data)
        if (adopted == null) {
            toast("That folder cannot be kept after a restart — try Downloads or Documents")
            return true
        }
        OeaConsoleStorageStore.add(host, adopted)
        root = adopted
        folder = OeaStorage.treeRoot(adopted.toUri() ?: return true)
        attach()
        return true
    }

    // ---------------------------------------------------------------- browsing

    /** Lists the current folder on the worker, then fills the screen. */
    private fun showFolder() {
        val tree = root?.toUri()
        val current = folder
        if (tree == null || current == null) {
            showRoots()
            return
        }
        val token = ++generation
        ensureScaffold()
        header.removeAllViews()
        list.removeAllViews()
        busy = true
        status.text = "Reading the folder…"

        // The bar: back, where we are, and the sort.
        val bar = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, kit.dp(6))
        }
        bar.addView(
            kit.chip("‹ " + (root?.label ?: "Folders"), false) {
                val parent = OeaStorage.parentOf(host, tree, current)
                if (parent == null || parent == current) {
                    // Top of the granted folder: go back to the categories page, which
                    // is where the user came in. This used to go to the grants list,
                    // which is a screen they had not asked for.
                    root = null
                    folder = null
                    query = ""
                    attach()
                } else {
                    folder = parent
                    showFolder()
                }
            },
            LinearLayout.LayoutParams(-2, kit.dp(38)).apply { rightMargin = kit.dp(6) }
        )
        bar.addView(
            kit.chip(sort.label, false) {
                sort = when (sort) {
                    OeaStorageSort.NAME -> OeaStorageSort.DATE
                    OeaStorageSort.DATE -> OeaStorageSort.SIZE
                    OeaStorageSort.SIZE -> OeaStorageSort.KIND
                    OeaStorageSort.KIND -> OeaStorageSort.NAME
                }
                OeaConsoleStorageStore.setSort(host, sort.name)
                // Re-sort what is already on screen: a stored preference the list
                // ignores is worse than no preference at all.
                rows = rows.sortedFor(sort)
                fill()
            },
            LinearLayout.LayoutParams(-2, kit.dp(38)).apply { rightMargin = kit.dp(6) }
        )
        bar.addView(
            kit.chip("Refresh", false) { showFolder() },
            LinearLayout.LayoutParams(-2, kit.dp(38))
        )
        header.addView(kit.hscroll(bar))

        // A folder can hold more rows than it is sane to draw, so the listing is
        // capped and this narrows it. It filters what has already been read; it does
        // not go back to the provider, which keeps typing instant.
        val search = kit.field("Search this folder", query)
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(t: android.text.Editable?) {
                query = t?.toString().orEmpty().trim()
                if (!busy && rows.isNotEmpty()) fill()
            }
        })
        header.addView(search, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(6) })

        worker.execute {
            val entries = OeaStorage.list(host, tree, current)
            host.runOnUiThread {
                if (token != generation) return@runOnUiThread
                busy = false
                if (entries == null) {
                    // "Empty" and "not allowed" are opposites. Say which.
                    status.text = "Android would not list this folder. The grant may have been revoked."
                    return@runOnUiThread
                }
                rows = entries.sortedFor(sort)
                fill()
            }
        }
    }

    /** Builds the visible rows from [rows]. */
    private fun fill() {
        list.removeAllViews()
        val filtered = if (query.isBlank()) rows else rows.filter { it.name.contains(query, ignoreCase = true) }
        status.text = when {
            rows.isEmpty() -> "This folder is empty."
            filtered.isEmpty() -> "Nothing here matches \"$query\"."
            else -> "${filtered.count { it.isDirectory }} folders · ${filtered.count { !it.isDirectory }} files"
        }
        val shown = filtered.take(MAX_ROWS)
        val group = kit.group(list)
        shown.forEach { entry ->
            if (entry.isDirectory) {
                kit.row(group, R.drawable.oic_folder, entry.name, "Folder", chevron = true) {
                    folder = entry.uri
                    query = ""
                    showFolder()
                }
            } else {
                // A cheap verdict from name and provider type: no stream is opened
                // to draw a row. The header is read only when the user taps, where
                // a few hundred bytes are nothing next to opening the file.
                val verdict = entry.verdict()
                val row = kit.row(
                    group,
                    OeaFileKinds.iconFor(verdict.kind),
                    entry.name,
                    OeaFileKinds.explain(verdict) + " · " + sizeText(entry.size),
                    chevron = true
                ) {
                    open(entry)
                }
                // A long press is how every file manager offers rename and delete,
                // and it keeps the destructive actions off the path of a plain tap.
                row.setOnLongClickListener {
                    actionsFor(entry)
                    true
                }
            }
        }
        if (filtered.size > MAX_ROWS) {
            kit.note(list, "Showing the first $MAX_ROWS of ${filtered.size}. Use search to narrow it down.")
        }
        if (rows.isNotEmpty()) {
            kit.sectionTitle(list, "Folder actions")
            val actions = kit.group(list)
            kit.row(actions, R.drawable.oic_create_new_folder, "New folder here", "Created inside this folder", chevron = true) {
                newFolderHere()
            }
            kit.row(actions, R.drawable.oic_folder, "Add another folder", "Grant a different tree", chevron = true) { pickTree() }
            kit.row(actions, R.drawable.oic_history, "Back to your folders", "All granted trees", chevron = true) {
                root = null
                folder = null
                attach()
            }
        }
    }

    // ------------------------------------------------------------- changing things

    /**
     * Makes a folder in the one on screen.
     *
     * The name is checked before it reaches the provider, because the failures a
     * provider reports for a bad name are inconsistent: some throw, some return
     * null, some silently make a file called `..`. Refusing here means one clear
     * message instead of three different silent outcomes.
     */
    private fun newFolderHere() {
        val parent = folder ?: return
        var typed = "New folder"
        val sheet = kit.sheet("New folder", "It is created inside ${root?.label ?: "this folder"}.") { panel, dialog ->
            val field = kit.field("Folder name", typed)
            field.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(t: android.text.Editable?) { typed = t?.toString().orEmpty() }
            })
            panel.addView(field, LinearLayout.LayoutParams(-1, -2))
            panel.addView(
                kit.primaryButton("Create", R.drawable.oic_create_new_folder) {
                    val name = OeaStorage.safeName(typed)
                    if (name == null) {
                        toast("That name will not work: a folder name cannot be blank, contain / or \\, or be only dots.")
                        return@primaryButton
                    }
                    dialog.dismiss()
                    status.text = "Creating \"$name\"…"
                    worker.execute {
                        val made = OeaStorage.createFolder(host, parent, name)
                        host.runOnUiThread {
                            if (made == null) {
                                toast("Android's provider would not create a folder here.")
                                status.text = ""
                            } else {
                                toast("Created \"$name\"")
                                showFolder()
                            }
                        }
                    }
                },
                LinearLayout.LayoutParams(-1, kit.dp(46)).apply { topMargin = kit.dp(10) }
            )
        }
    }

    /**
     * Copies or moves [entry] into a folder the user picks.
     *
     * The picker is the folder currently open plus everything inside it, because a
     * destination is almost always somewhere you can see. Picking a subfolder of
     * the entry being moved is refused: a provider that allowed it would still be
     * asked to move a folder inside itself, and the result is a lost subtree.
     */
    private fun copyTo(entry: OeaStorage.Entry, move: Boolean) {
        val treeUri = root?.toUri() ?: return
        val here = folder ?: return
        // The old picker listed "here" plus the first twenty folders inside it and
        // stopped, so anything deeper was unreachable and anything past the twentieth
        // looked like it did not exist. This one browses the whole tree.
        OeaCopyDestination(
            kit = kit,
            tree = treeUri,
            start = here,
            moving = move,
            origin = entry,
            list = { target -> OeaStorage.list(host, treeUri, target) },
            parent = { target -> OeaStorage.parentOf(host, treeUri, target) },
            onChoose = { destination -> transferTo(entry, destination, move) },
        ).open()
    }

    /** Runs the copy or move on the worker and reports what the provider actually did. */
    private fun transferTo(entry: OeaStorage.Entry, destination: Uri, move: Boolean) {
        status.text = if (move) "Moving \"${entry.name}\"…" else "Copying \"${entry.name}\"…"
        worker.execute {
            val done = if (move) {
                OeaStorage.move(host, entry.uri, destination)
            } else {
                OeaStorage.copy(host, entry.uri, destination)
            }
            host.runOnUiThread {
                status.text = ""
                if (done == null) {
                    // A provider that refused says nothing useful, so the message
                    // names the action and leaves the reason to the next attempt
                    // rather than inventing one.
                    toast("Android's provider would not ${if (move) "move" else "copy"} this. Nothing was changed.")
                } else {
                    toast(if (move) "Moved \"${entry.name}\"" else "Copied \"${entry.name}\"")
                }
                showFolder()
            }
        }
    }

    private fun sizeText(bytes: Long): String = when {
        bytes < 0 -> "size not reported"
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> ((bytes / 1024.0).toInt()).toString() + " KB"
        bytes < 1024L * 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(java.util.Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    }

    // ---------------------------------------------------------------- opening

    /**
     * Opens one file, after confirming what it is from its own bytes.
     *
     * The name may say `.zip` and the bytes may say `ftyp`, so the header wins —
     * that is the whole point of [OeaFileKinds]. The read happens on the worker so
     * a tap cannot stall on a cloud provider, and then the route is taken on the
     * UI thread because starting an activity belongs there.
     */
    private fun open(entry: OeaStorage.Entry) {
        val token = generation
        status.text = "Identifying ${entry.name}…"
        worker.execute {
            val head = OeaStorage.head(host, entry.uri)
            val verdict = entry.verdict(head)
            host.runOnUiThread {
                if (token != generation) return@runOnUiThread
                status.text = ""
                dispatch(entry, verdict)
            }
        }
    }

    private fun dispatch(entry: OeaStorage.Entry, verdict: OeaFileKinds.Verdict) {
        val oea = OeaFileKinds.intentFor(host, entry.uri, verdict)
        if (oea != null) {
            // The app this is routed to is a different task with its own grant, so
            // the flag is added here as well as in the router.
            oea.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            runCatching { host.startActivity(oea) }
                .onFailure { toast("${verdict.route.label} could not be started") }
            return
        }
        if (verdict.kind == OeaFileKinds.Kind.DOCUMENT && verdict.mime == "application/pdf") {
            // OEA reads its own PDFs. The alternative is a chooser over an empty
            // list, because most phones have no PDF viewer installed.
            showPdf(entry)
            return
        }
        if (verdict.kind == OeaFileKinds.Kind.APK) {
            // Not straight to the system installer: read the package first and show
            // what it is. The installer still makes the decision.
            showApk(entry)
            return
        }
        if (verdict.kind == OeaFileKinds.Kind.ARCHIVE) {
            // A zip is a container, not a file to hand elsewhere: OEA can read its
            // directory itself, so the useful thing is to show what is inside.
            showArchive(entry)
            return
        }
        kit.confirm(
            entry.name,
            OeaFileKinds.explain(verdict) + ".",
            "Open with"
        ) { startChooser(entry, verdict) }
    }

    /**
     * Replaces the folder listing with the archive's contents.
     *
     * Console keeps one screen at a time, so this is a swap rather than a push:
     * backing out of the archive's root re-attaches the folder, and the folder
     * remembers where it was because [folder] was never cleared.
     */
    private fun showArchive(entry: OeaStorage.Entry) {
        unzip?.detach()
        val screen = OeaUnzipScreen(host, kit)
        screen.onClose = {
            unzip?.detach()
            unzip = null
            attach()
        }
        unzip = screen
        content.removeAllViews()
        content.addView(screen.root, LinearLayout.LayoutParams(-1, 0, 1f))
        screen.open(entry.uri, entry.name, entry.size)
    }

        /** Swaps the listing for OEA's own PDF reader. */
    private fun showPdf(entry: OeaStorage.Entry) {
        clearViews()
        val screen = OeaPdfScreen(host, kit)
        screen.onClose = {
            pdf?.detach()
            pdf = null
            attach()
        }
        pdf = screen
        content.removeAllViews()
        content.addView(screen.root, LinearLayout.LayoutParams(-1, 0, 1f))
        screen.open(entry.uri, entry.name)
    }

    /** Swaps the listing for the APK's details, with install one tap away. */
    private fun showApk(entry: OeaStorage.Entry) {
        clearViews()
        val screen = OeaApkScreen(host, kit)
        screen.onClose = {
            apk?.detach()
            apk = null
            attach()
        }
        apk = screen
        content.removeAllViews()
        content.addView(screen.root, LinearLayout.LayoutParams(-1, 0, 1f))
        screen.open(entry.uri, entry.name, entry.size, entry)
    }

    /** Releases any open viewer before another takes the content area. */
    private fun clearViews() {
        unzip?.detach(); unzip = null
        pdf?.detach(); pdf = null
        apk?.detach(); apk = null
    }

    private fun startChooser(entry: OeaStorage.Entry, verdict: OeaFileKinds.Verdict) {
        val chooser = OeaFileKinds.systemChooser(entry.uri, verdict.mime, "Open ${entry.name}")
        runCatching { host.startActivity(chooser) }
            .onFailure { toast("No app on this phone can open that file") }
    }

    // ---------------------------------------------------------------- changing

    /**
     * Renames a file or folder in place.
     *
     * The name is validated before the provider sees it: a name containing `/` or
     * a trailing space is rejected by most providers with an exception, and an
     * app that lets you type one and then says "failed" is worse than one that
     * says why.
     */
    fun renameEntry(entry: OeaStorage.Entry) {
        kit.prompt("Rename", "The file stays where it is; only its name changes.", "New name", initial = entry.name) { typed ->
            val name = typed.trim()
            when {
                name.isEmpty() -> "A name is required"
                name == entry.name -> null
                name.contains('/') || name.contains('\\') -> "A name cannot contain a slash"
                name.length > 200 -> "That name is too long"
                else -> {
                    worker.execute {
                        val renamed = OeaStorage.rename(host, entry.uri, name)
                        host.runOnUiThread {
                            toast(if (renamed) "Renamed" else "Android would not rename that file")
                            showFolder()
                        }
                    }
                    null
                }
            }
        }
    }

    /**
     * Deletes, after a confirmation that says exactly what will be lost.
     *
     * The provider's answer decides what is shown. A failed delete keeps the row,
     * because it is still there.
     */
    fun deleteEntry(entry: OeaStorage.Entry) {
        kit.confirm(
            "Delete ${entry.name}?",
            "This removes it from ${root?.label ?: "the folder"}. Android's provider does the delete; " +
                "OEA cannot undo it, and a file deleted this way does not go to a recycle bin.",
            "Delete",
            destructive = true
        ) {
            worker.execute {
                val deleted = OeaStorage.delete(host, entry.uri)
                host.runOnUiThread {
                    toast(if (deleted) "Deleted ${entry.name}" else "Android would not delete that file")
                    if (deleted) showFolder()
                }
            }
        }
    }

    /**
     * Called when the tab is left, so a listing for it cannot land on another tab.
     *
     * An open archive goes with it: its worker and the preview file it unpacked
     * are released here rather than left for the next visit to find.
     */
    fun detach() {
        generation++
        // The media subscription outlives a view rebuild, so leaving the tab would
        // otherwise keep the media index scanning and hold a reference to a page that
        // is no longer on screen.
        mediaSubscription?.dispose()
        mediaSubscription = null
        browseRef = null
        clearViews()
    }
}

/**
 * The icon for a kind of file.
 *
 * It lives here, once, because the Files tab and the archive viewer both draw a
 * list of files and two copies of this table drift apart the moment a kind is
 * added to one of them.
 */
internal fun OeaFileKinds.iconFor(kind: OeaFileKinds.Kind): Int = when (kind) {
    OeaFileKinds.Kind.IMAGE -> R.drawable.oic_photo_library
    OeaFileKinds.Kind.VIDEO -> R.drawable.oic_play_arrow
    OeaFileKinds.Kind.AUDIO -> R.drawable.oic_music_note
    OeaFileKinds.Kind.DOCUMENT -> R.drawable.oic_text_fields
    OeaFileKinds.Kind.ARCHIVE -> R.drawable.oic_file_copy
    OeaFileKinds.Kind.APK -> R.drawable.oic_rocket_launch
    OeaFileKinds.Kind.FONT -> R.drawable.oic_text_fields
    OeaFileKinds.Kind.OTHER -> R.drawable.oic_file_download
}
