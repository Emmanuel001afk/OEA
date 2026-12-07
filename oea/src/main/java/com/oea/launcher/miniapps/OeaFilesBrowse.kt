package com.oea.launcher.miniapps

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.oea.launcher.R
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.ui.OeaType

/**
 * The screen a file manager opens on.
 *
 * ## What this replaces
 *
 * OEA's Files tab opened on a wall of explanation and an "Add a folder" button, and
 * showed nothing at all until the user had found and granted a folder. That is not a
 * file manager being minimal; it is a file manager that looks broken. Both of the apps
 * people compare it against — Files by Google and the phone's own manager — open on
 * the same four things, in the same order:
 *
 * 1. a **search box**, because people know the name of what they want;
 * 2. a **storage bar**: "34.34 GB used of 64.00 GB", with a way to free space;
 * 3. a **categories grid** with the size of each one — Images, Videos, Audio,
 *    Documents, Downloads, Apps, Zips — which answers "what is eating my storage"
 *    without a single tap;
 * 4. **locations**: My Phone, and any folder granted.
 *
 * This builds exactly that, and it is populated on first open with no grant at all:
 * photos, videos and music come from [OeaMediaLibrary], which the launcher already
 * has permission for. Downloads, documents, zips and installers need a granted folder,
 * and the tile says so rather than showing "0 B" and letting the user believe there is
 * nothing there.
 *
 * ## Why the tiles take two sources
 *
 * Media and files are different questions with different answers. A photo is a photo
 * because the system's media database says so; a zip is a zip because of its name and
 * its folder. Merging them would mean one of the two lies about the other. So the grid
 * composes both, and a category that one source covers is complete while another is
 * marked as needing access — which is also what makes it obvious why the sizes on this
 * screen are right.
 */
private const val RECENT_COUNT = 12

internal class OeaFilesBrowse(
    private val host: Activity,
    private val kit: OeaKit,
    private val content: LinearLayout,
    private val onOpenItem: (OeaFileIndex.Item) -> Unit,
    private val onOpenPath: (OeaStorage.Root, String?) -> Unit,
    private val onPickFolder: () -> Unit,
    private val onManageFolders: () -> Unit,
    private val onRefresh: () -> Unit,
    private val onSearch: (String) -> Unit,
) {

    /** Where the tab is, so a redraw after a background count stays where the user was. */
    private sealed interface Location {
        data object Categories : Location
        data class Category(val category: OeaFileCategory, val shown: Int) : Location
        data class Folder(val root: OeaStorage.Root, val documentId: String?, val name: String, val shown: Int) : Location
        data object Grant : Location
    }

    /** What this grid needs to know about one category. */
    private data class Tile(
        val category: OeaFileCategory,
        val icon: Int,
        val bytes: Long,
        val count: Int,
        /** Null when this category has a source; a sentence when it does not. */
        val unavailable: String?,
    )

    private var query = ""
    private var media = OeaMediaLibrary.cached()
    private var index = OeaFileIndex.load(host)
    private var location: Location = Location.Categories

    /**
     * Draws the whole page.
     *
     * Everything here is either already in memory ([media], [index]) or a single cheap
     * system call ([OeaFileIndex.volumes]). Nothing walks the disk on this path: the
     * first visit shows the tiles with whatever is known, and [OeaConsoleApp] kicks off
     * a background build that calls [update] when it lands.
     */
    fun render() {
        content.removeAllViews()
        when (val here = location) {
            is Location.Categories -> renderCategories()
            is Location.Category -> renderCategory(here.category, here.shown)
            is Location.Folder -> renderFolder(here)
            is Location.Grant -> renderGrant()
        }
    }

    // ------------------------------------------------------------- categories

    private fun renderCategories() {
        // ------------------------------------------------------------- search
        val search = kit.field("Search files and folders", query)
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(t: android.text.Editable?) {
                query = t?.toString().orEmpty()
                onSearch(query)
            }
        })
        content.addView(search, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(12) })

        // ------------------------------------------------------------- storage
        volumes()
        content.addView(View(host), LinearLayout.LayoutParams(1, kit.dp(4)))

        // ---------------------------------------------------------- categories
        kit.sectionTitle(content, "Categories")
        val tiles = tiles()
        val grid = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        // Two columns, as both reference apps use: one column wastes half a phone
        // screen and three make the labels too narrow to read.
        tiles.chunked(2).forEachIndexed { rowIndex, pair ->
            val row = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { column, tile ->
                row.addView(
                    tileView(tile),
                    LinearLayout.LayoutParams(0, -2, 1f).apply {
                        if (column > 0) leftMargin = kit.dp(10)
                    }
                )
            }
            if (pair.size == 1) {
                // Keep the last odd tile the same width as the rest instead of letting
                // it stretch across the whole screen.
                row.addView(View(host), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = kit.dp(10) })
            }
            grid.addView(row, LinearLayout.LayoutParams(-1, -2).apply { if (rowIndex > 0) topMargin = kit.dp(10) })
        }
        content.addView(grid, LinearLayout.LayoutParams(-1, -2))

        // The files that fit no category — fonts, databases, unknown extensions — had no
        // route from this page at all. They are kept out of the grid because a mixed
        // bucket is not a category, but "no tile" must not mean "no way to see them", so
        // the count is stated here and opens a plain list.
        val other = itemsOf(OeaFileCategory.OTHER)
        if (other.isNotEmpty()) {
            val tail = kit.group(content)
            kit.row(
                tail, iconFor(OeaFileCategory.OTHER),
                "Everything else",
                "${other.size} ${if (other.size == 1) "file" else "files"} that fit no category · " +
                    OeaFileList.size(other.sumOf { it.size.coerceAtLeast(0) }),
                chevron = true
            ) {
                location = Location.Category(OeaFileCategory.OTHER, OeaFileList.PAGE)
                render()
            }
        }

        // -------------------------------------------------------------- recents
        val recent = recentItems()
        if (recent.isNotEmpty()) {
            kit.sectionTitle(content, "Recent")
            val strip = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
            recent.forEachIndexed { i, item ->
                strip.addView(
                    recentTile(item),
                    LinearLayout.LayoutParams(kit.dp(96), -2).apply { if (i > 0) leftMargin = kit.dp(10) }
                )
            }
            content.addView(
                kit.hscroll(strip),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(4) }
            )
        }

        // ------------------------------------------------------------ locations
        kit.sectionTitle(content, "Folders")
        val places = kit.group(content)
        kit.row(
            places, R.drawable.oic_phone_android, "All folders",
            "Every folder you have granted, browsable", chevron = true
        ) { location = Location.Grant; render() }
        kit.row(
            places, R.drawable.oic_folder, "Add a folder",
            "Downloads, Documents, a memory card — grant once", chevron = true
        ) { onPickFolder() }

        // --------------------------------------------------------------- footer
        val age = if (index.at <= 0) "" else " · counted " + OeaFileList.ago(index.at)
        val note = buildString {
            append("Counted from this phone's media index and the folders you granted.")
            append(age)
            if (index.truncated) append(" The count stopped at ${OeaFileIndex.MAX_ENTRIES} files and is incomplete.")
            if (index.unreadable > 0) append(" ${index.unreadable} granted folder(s) could not be read.")
        }
        kit.note(content, note)
        if (media?.empty != false && index.items.isEmpty()) {
            val retry = kit.group(content)
            kit.row(retry, R.drawable.oic_refresh, "Count my files", "Builds the categories above", chevron = true) {
                onRefresh()
            }
        }
    }

    /**
     * The handful of most recent files.
     *
     * Media first, because those are the ones with a real thumbnail: the phone's own
     * manager shows a row of pictures and video frames, and a strip of grey document
     * icons would be a worse answer to the same question. Files follow when there are
     * fewer than [RECENT_COUNT] pictures, so a phone with no photos still shows
     * something recent rather than an empty heading.
     */
    private fun recentItems(): List<OeaFileIndex.Item> {
        val fromMedia = (media?.images.orEmpty().map { it.toBrowseItem(OeaFileCategory.IMAGE) } +
            media?.videos.orEmpty().map { it.toBrowseItem(OeaFileCategory.VIDEO) })
            .sortedByDescending { it.modified }
        val fromFiles = index.items.sortedByDescending { it.modified }
        return (fromMedia + fromFiles)
            .distinctBy { it.uri }
            .sortedByDescending { it.modified }
            .take(RECENT_COUNT)
    }

    /** One recent file: a picture when there is one, its name under it. */
    private fun recentTile(item: OeaFileIndex.Item): View {
        val column = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
        }
        val frame = android.widget.FrameLayout(host).apply {
            background = kit.rounded(kit.palette.card, 14, kit.palette.stroke, 1)
        }
        val picture = android.widget.ImageView(host).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            // A document has no bitmap to decode, so it keeps its icon rather than a
            // grey rectangle that reads as a broken thumbnail.
            if (item.category == OeaFileCategory.IMAGE || item.category == OeaFileCategory.VIDEO) {
                setImageResource(if (item.category == OeaFileCategory.VIDEO) R.drawable.oic_play_arrow else R.drawable.oic_photo_library)
            } else {
                setImageResource(iconFor(item.category))
                setColorFilter(kit.palette.textSecondary)
            }
        }
        frame.addView(picture, android.widget.FrameLayout.LayoutParams(-1, -1))
        column.addView(frame, LinearLayout.LayoutParams(kit.dp(96), kit.dp(82)))
        // Only image and video URIs can be decoded here without blocking the frame;
        // anything else shows its kind, which is still enough to recognise the file.
        if (item.category == OeaFileCategory.IMAGE || item.category == OeaFileCategory.VIDEO) {
            runCatching { android.net.Uri.parse(item.uri) }.getOrNull()?.let { uri ->
                com.oea.launcher.ui.OeaThumbnails.load(
                    picture, uri, kit.dp(96),
                    video = item.category == OeaFileCategory.VIDEO,
                    cornerRadiusPx = kit.dp(14)
                )
            }
        }
        // The extension sits on its own line: a truncated name loses exactly the part
        // that says what the file is, and that was half of the naming complaint.
        val ext = OeaFileList.extension(item.name)
        column.addView(
            kit.text(item.name, 11.5f, kit.palette.textSecondary).apply {
                maxLines = 2
                setPadding(0, kit.dp(5), 0, 0)
            }
        )
        column.addView(
            kit.text(
                (if (ext.isNotEmpty()) ext + " · " else "") + OeaFileList.ago(item.modified),
                11f, kit.palette.textTertiary
            )
        )
        column.setOnClickListener { onOpenItem(item) }
        return column
    }

    // --------------------------------------------------------------- one category

    /**
     * Everything in one category, page by page.
     *
     * This used to draw into `content` itself and be unreachable afterwards: a redraw
     * after a background count put the categories back, and the only way on was Back.
     * It is now a [Location], so a count landing mid-browse refreshes the list instead
     * of throwing the user out of it.
     */
    private fun renderCategory(category: OeaFileCategory, shown: Int) {
        backChip("‹ Categories") { location = Location.Categories; render() }
        kit.sectionTitle(content, if (category == OeaFileCategory.OTHER) "Everything else" else category.label)
        val items = itemsOf(category)
        if (items.isEmpty()) {
            kit.note(content, "Nothing here that OEA can read yet.")
            sourceNote(category)
            return
        }
        val page = OeaFileList.page(items, 0, shown.coerceAtLeast(OeaFileList.PAGE))
        kit.note(
            content,
            "${items.size} ${if (items.size == 1) "file" else "files"} · " +
                OeaFileList.size(items.sumOf { it.size.coerceAtLeast(0) })
        )
        rows(page.shown, category)
        if (page.hasMore || shown > OeaFileList.PAGE) {
            content.addView(
                kit.tonalButton(if (page.hasMore) OeaFileList.moreLabel(page) else "Show fewer") {
                    location = Location.Category(category, if (page.hasMore) shown + OeaFileList.PAGE else OeaFileList.PAGE)
                    render()
                },
                LinearLayout.LayoutParams(-1, kit.dp(46)).apply { topMargin = kit.dp(10) }
            )
        }
        sourceNote(category)
    }

    /** Says where this category's rows came from, when it is not the whole phone. */
    private fun sourceNote(category: OeaFileCategory) {
        when (category) {
            OeaFileCategory.IMAGE, OeaFileCategory.VIDEO, OeaFileCategory.AUDIO -> {
                if (media?.permissionMissing == true) {
                    kit.note(content, "OEA does not have photo, video or audio access, so this list is only what the granted folders hold.")
                } else {
                    kit.note(content, "From this phone's media library, plus the folders you granted.")
                }
            }
            else -> {
                if (index.items.isEmpty()) {
                    kit.note(
                        content,
                        "This comes only from folders you grant. Tap Add a folder on the Categories page."
                    )
                } else if (index.unreadable > 0) {
                    kit.note(
                        content,
                        "${index.unreadable} granted folder(s) could not be read, so this list may be missing files."
                    )
                }
            }
        }
    }

    /**
     * Every file in a category, from both sources.
     *
     * Images, videos and audio were previously served *only* from the media library and
     * everything else *only* from the folder index — so a photo in a granted folder that
     * the media database had not indexed was missing, and a document was missing from
     * search unless a folder had been granted. Both are now merged and de-duplicated by
     * URI, which is the same rule the Recents strip already used.
     */
    private fun itemsOf(category: OeaFileCategory): List<OeaFileIndex.Item> {
        // `of()` is the category filter; concatenating the whole index again doubled
        // every row before de-duplication made it look correct.
        val fromIndex = index.of(category)
        val fromMedia = when (category) {
            OeaFileCategory.IMAGE -> media?.images.orEmpty().map { it.toBrowseItem(OeaFileCategory.IMAGE) }
            OeaFileCategory.VIDEO -> media?.videos.orEmpty().map { it.toBrowseItem(OeaFileCategory.VIDEO) }
            OeaFileCategory.AUDIO -> media?.audio.orEmpty().map { it.toBrowseItem(OeaFileCategory.AUDIO) }
            else -> emptyList()
        }
        return (fromIndex + fromMedia)
            .distinctBy { it.uri }
            .sortedByDescending { it.modified }
    }

    /**
     * A list of files, with the extension, the kind and the size.
     *
     * Media rows are also given their folder, because "in Camera" is what tells two
     * identical filenames apart.
     */
    private fun rows(items: List<OeaFileIndex.Item>, category: OeaFileCategory) {
        if (items.isEmpty()) return
        val group = kit.group(content)
        items.forEach { item ->
            val row = OeaFileList.row(
                name = item.name,
                modified = item.modified,
                size = item.size,
                folder = item.folder.takeIf { it.isNotBlank() && it != item.name },
                mime = null
            )
            kit.row(
                group,
                iconFor(category),
                row.name,
                row.details,
                value = row.extension.takeIf { it.isNotEmpty() },
                chevron = true
            ) { onOpenItem(item) }
        }
    }

    // ------------------------------------------------------------------- folders

    /**
     * A real folder browser.
     *
     * The previous version answered "All folders" with the same grants screen the user
     * had just come from, so the row did nothing. This lists the granted roots and then
     * the folders and files inside them, using the document tree the grant already
     * carries — no new permission, and no walking: one `list()` per folder on screen.
     */
    private fun renderGrant() {
        backChip("‹ Categories") { location = Location.Categories; render() }
        kit.sectionTitle(content, "All folders")
        val roots = OeaConsoleStorageStore.roots(host)
        if (roots.isEmpty()) {
            kit.note(
                content,
                "No folder has been granted yet. Android will not let any file manager see " +
                    "your storage without one — grant Downloads or your whole phone once."
            )
            content.addView(
                kit.primaryButton("Add a folder", R.drawable.oic_folder) { onPickFolder() },
                LinearLayout.LayoutParams(-1, kit.dp(50)).apply { topMargin = kit.dp(12) }
            )
            return
        }
        val group = kit.group(content)
        roots.forEach { root ->
            val count = index.items.count { it.folder == root.label }
            kit.row(
                group, R.drawable.oic_folder, root.label,
                if (count > 0) "$count files counted" else "Tap to browse",
                chevron = true
            ) {
                location = Location.Folder(root, null, root.label, OeaFileList.PAGE)
                render()
            }
        }
        content.addView(
            kit.tonalButton("Add a folder", R.drawable.oic_folder) { onPickFolder() },
            LinearLayout.LayoutParams(-1, kit.dp(46)).apply { topMargin = kit.dp(12) }
        )
        kit.note(content, "${roots.size} granted · this is the root of each one. Tap to go inside.")
    }

    /**
     * The contents of one folder, with folders first.
     *
     * Listing happens on the frame here rather than the worker because it is a single
     * provider query for one directory — the multi-second cost was the recursive walk,
     * which this does not do.
     */
    private fun renderFolder(state: Location.Folder) {
        backChip(if (state.documentId == null) "‹ Categories" else "‹ " + state.name) {
            location = if (state.documentId == null) {
                Location.Grant
            } else {
                Location.Folder(state.root, null, state.root.label, OeaFileList.PAGE)
            }
            render()
        }
        kit.sectionTitle(content, state.name)
        val tree = state.root.toUri()
        if (tree == null) {
            kit.note(content, "That folder's permission is gone. Grant it again to browse it.")
            return
        }
        if (!OeaStorage.hasAccess(host, state.root) && !OeaStorage.reattach(host, state.root)) {
            kit.note(
                content,
                "Android has taken this folder's access away. It has to be granted again " +
                    "before its contents can be listed."
            )
            content.addView(
                kit.tonalButton("Grant it again") { onPickFolder() },
                LinearLayout.LayoutParams(-1, kit.dp(46)).apply { topMargin = kit.dp(10) }
            )
            return
        }
        val folder = if (state.documentId == null) {
            OeaStorage.treeRoot(tree)
        } else {
            android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, state.documentId)
        }
        val children = folder?.let { OeaStorage.list(host, tree, it) }
        if (children == null) {
            kit.note(content, "This folder could not be listed. It may have been removed, or its grant withdrawn.")
            return
        }
        if (children.isEmpty()) {
            kit.note(content, "This folder is empty.")
            return
        }
        val folders = children.filter { it.isDirectory }.sortedBy { it.name.lowercase() }
        val files = children.filterNot { it.isDirectory }.sortedByDescending { it.lastModified }

        if (folders.isNotEmpty()) {
            val group = kit.group(content)
            folders.forEach { child ->
                kit.row(group, R.drawable.oic_folder, child.name, "Folder", chevron = true) {
                    location = Location.Folder(
                        state.root,
                        child.documentId,
                        child.name,
                        OeaFileList.PAGE
                    )
                    render()
                }
            }
        }
        if (files.isNotEmpty()) {
            val page = OeaFileList.page(files, 0, state.shown.coerceAtLeast(OeaFileList.PAGE))
            kit.note(
                content,
                "${files.size} ${if (files.size == 1) "file" else "files"} in this folder, " +
                    "${folders.size} folder(s)"
            )
            val group = kit.group(content)
            page.shown.forEach { child ->
                val row = OeaFileList.row(
                    name = child.name,
                    modified = child.lastModified,
                    size = child.size,
                    folder = null,
                    mime = child.mime
                )
                kit.row(
                    group,
                    iconFor(OeaFileCategory.of(child.name, child.mime)),
                    row.name,
                    row.details,
                    value = row.extension.takeIf { it.isNotEmpty() },
                    chevron = true
                ) {
                    onOpenItem(
                        OeaFileIndex.Item(
                            name = child.name,
                            uri = child.uri.toString(),
                            size = child.size,
                            modified = child.lastModified,
                            category = OeaFileCategory.of(child.name, child.mime),
                            folder = state.name
                        )
                    )
                }
            }
            if (page.hasMore || state.shown > OeaFileList.PAGE) {
                content.addView(
                    kit.tonalButton(
                        if (page.hasMore) OeaFileList.moreLabel(page) else "Show fewer"
                    ) {
                        location = state.copy(
                            shown = if (page.hasMore) state.shown + OeaFileList.PAGE else OeaFileList.PAGE
                        )
                        render()
                    },
                    LinearLayout.LayoutParams(-1, kit.dp(46)).apply { topMargin = kit.dp(10) }
                )
            }
        }
    }

    private fun backChip(label: String, onClick: () -> Unit) {
        content.addView(
            kit.chip(label, false, onClick = onClick),
            LinearLayout.LayoutParams(-2, kit.dp(38)).apply { bottomMargin = kit.dp(8) }
        )
    }

    /** Called when a background count finishes, so the grid can fill in. */
    fun update(newIndex: OeaFileIndex.Snapshot, newMedia: OeaMediaLibrary.Snapshot?) {
        index = newIndex
        if (newMedia != null) media = newMedia
        render()
    }

    fun setQuery(value: String) {
        query = value
    }

    /** True when Back should return to the categories rather than leave the tab. */
    fun goUp(): Boolean = when (location) {
        is Location.Categories -> false
        is Location.Category, is Location.Folder -> {
            location = Location.Categories
            render()
            true
        }
        is Location.Grant -> {
            location = Location.Categories
            render()
            true
        }
    }

    // ------------------------------------------------------------------ pieces

    private fun volumes() {
        val all = OeaFileIndex.volumes(host)
        if (all.isEmpty()) return
        all.forEach { volume ->
            val card = kit.card(paddingDp = 14)
            val top = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(
                kit.text(
                    OeaFileList.size(volume.used) + " used of " + OeaFileList.size(volume.total),
                    15f, kit.palette.text, OeaType.medium
                ),
                LinearLayout.LayoutParams(0, -2, 1f)
            )
            top.addView(
                kit.text(volume.label, 12f, kit.palette.textSecondary)
            )
            card.addView(top)
            card.addView(
                bar(volume.fraction),
                LinearLayout.LayoutParams(-1, kit.dp(8)).apply { topMargin = kit.dp(9) }
            )
            card.addView(
                kit.text(
                    OeaFileList.size(volume.free) + " free" +
                        if (volume.fraction > 0.92) " — nearly full" else "",
                    12f,
                    if (volume.fraction > 0.92) kit.palette.danger else kit.palette.textSecondary
                ).apply { setPadding(0, kit.dp(7), 0, 0) }
            )
            content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(10) })
        }
    }

    /**
     * The proportion bar.
     *
     * Weighted children rather than a hand-measured fill: a weight is correct at every
     * width and does not need re-measuring when the card changes size.
     */
    private fun bar(fraction: Double): View {
        val track = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            background = kit.rounded(kit.palette.stroke, 6)
            clipToOutline = true
        }
        val filled = (fraction * 1000).toInt().coerceIn(1, 1000)
        val tone = when {
            fraction > 0.92 -> kit.palette.danger
            fraction > 0.80 -> kit.palette.warning
            else -> kit.palette.accent
        }
        track.addView(View(host).apply { setBackgroundColor(tone) }, LinearLayout.LayoutParams(0, -1, filled.toFloat()))
        track.addView(View(host), LinearLayout.LayoutParams(0, -1, (1000 - filled).toFloat()))
        return track
    }

    /**
     * Every category, with its size.
     *
     * The counts merge both sources, matching [itemsOf]: a category is complete only
     * when every source it has is included, and the tile's number is the number of rows
     * the list will actually show.
     */
    private fun tiles(): List<Tile> {
        val hasMedia = media != null && !(media?.permissionMissing ?: false)
        val hasFiles = index.items.isNotEmpty() || index.at > 0
        val mediaGap = "Grant photo/video/audio access to count these"
        val filesGap = "Add a folder to count these"
        return OeaFileCategory.grid.map { category ->
            val counted = itemsOf(category)
            when (category) {
                OeaFileCategory.IMAGE, OeaFileCategory.VIDEO, OeaFileCategory.AUDIO -> Tile(
                    category,
                    iconFor(category),
                    counted.sumOf { it.size.coerceAtLeast(0) },
                    counted.size,
                    if (!hasMedia && counted.isEmpty()) mediaGap else null
                )
                else -> Tile(
                    category,
                    iconFor(category),
                    counted.sumOf { it.size.coerceAtLeast(0) },
                    counted.size,
                    if (!hasFiles && counted.isEmpty()) filesGap else null
                )
            }
        }
    }

    private fun iconFor(category: OeaFileCategory): Int = when (category) {
        OeaFileCategory.IMAGE -> R.drawable.oic_photo_library
        OeaFileCategory.VIDEO -> R.drawable.oic_play_arrow
        OeaFileCategory.AUDIO -> R.drawable.oic_music_note
        OeaFileCategory.DOWNLOAD -> R.drawable.oic_file_download
        OeaFileCategory.DOCUMENT -> R.drawable.oic_text_fields
        OeaFileCategory.APK -> R.drawable.oic_phone_android
        OeaFileCategory.ARCHIVE -> R.drawable.oic_file_copy
        else -> R.drawable.oic_info
    }

    /** One tile: icon, name, and the size underneath — the shape both apps use. */
    private fun tileView(tile: Tile): View {
        val card = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.rounded(kit.palette.card, 20, kit.palette.stroke, 1)
            setPadding(kit.dp(14), kit.dp(14), kit.dp(14), kit.dp(14))
            isClickable = true
            isFocusable = true
        }
        val icon = android.widget.ImageView(host).apply {
            setImageResource(tile.icon)
            setColorFilter(if (tile.unavailable != null) kit.palette.textTertiary else kit.palette.accent)
        }
        card.addView(icon, LinearLayout.LayoutParams(kit.dp(30), kit.dp(30)))
        card.addView(
            kit.text(tile.category.label, 14.5f, kit.palette.text, OeaType.medium)
                .apply { setPadding(0, kit.dp(10), 0, 0) }
        )
        val detail = when {
            tile.unavailable != null -> tile.unavailable
            tile.count == 0 -> "Empty"
            else -> OeaFileList.size(tile.bytes) + " · " + tile.count + if (tile.count == 1) " file" else " files"
        }
        card.addView(
            kit.text(
                detail,
                12.5f,
                if (tile.unavailable != null) kit.palette.textTertiary else kit.palette.textSecondary
            ).apply {
                setPadding(0, kit.dp(3), 0, 0)
                if (tile.unavailable != null) maxLines = 2
            }
        )
        card.setOnClickListener { openCategory(tile) }
        return card
    }

    /** Tapping a tile lists what is in it, in the same tab. */
    private fun openCategory(tile: Tile) {
        if (tile.unavailable != null) {
            if (tile.unavailable.contains("folder")) onPickFolder() else onRefresh()
            return
        }
        if (tile.count == 0) {
            android.widget.Toast.makeText(host, "Nothing in ${tile.category.label}.", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        location = Location.Category(tile.category, OeaFileList.PAGE)
        render()
    }

    private fun OeaMediaLibrary.Item.toBrowseItem(category: OeaFileCategory) = OeaFileIndex.Item(
        name = name,
        uri = uri.toString(),
        size = size,
        modified = takenAt,
        category = category,
        // The album is the folder the file lives in as far as the media index knows,
        // which is more useful than a bare file name beside an identical one.
        folder = album
    )
}

/**
 * Sizes and ages, under the name the rest of the module already imports.
 *
 * The formatting moved into [OeaFileList], which is where the row decisions live and
 * where they can be tested. This keeps [ConsoleFiles]' search results on the same
 * numbers as the file list instead of a second copy that can drift.
 */
internal object OeaFilesFormat {
    fun size(bytes: Long): String = OeaFileList.size(bytes)
    fun ago(at: Long): String = OeaFileList.ago(at)
}
