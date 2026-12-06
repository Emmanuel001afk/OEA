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

    /** What the grid needs to know about one category. */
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

        // -------------------------------------------------------------- recents
        // Both reference apps put the newest files above the folders, with thumbnails
        // rather than a list of names. The data is already here — the media index knows
        // the thumbnails and the file index knows the rest — so this is a strip, not
        // another walk.
        val recent = recentItems()
        if (recent.isNotEmpty()) {
            kit.sectionTitle(content, "Recent")
            val strip = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
            recent.forEachIndexed { index, item ->
                strip.addView(
                    recentTile(item),
                    LinearLayout.LayoutParams(kit.dp(96), -2).apply { if (index > 0) leftMargin = kit.dp(10) }
                )
            }
            content.addView(
                kit.hscroll(strip),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(4) }
            )
        }

        // ------------------------------------------------------------ locations
        kit.sectionTitle(content, "Locations")
        val places = kit.group(content)
        kit.row(
            places, R.drawable.oic_phone_android, "My Phone",
            "The folders you have granted, in one place", chevron = true
        ) { onManageFolders() }
        kit.row(
            places, R.drawable.oic_folder, "Add a folder",
            "Downloads, Documents, a memory card — grant once", chevron = true
        ) { onPickFolder() }

        // --------------------------------------------------------------- footer
        val age = if (index.at <= 0) "" else " · counted " + OeaFilesFormat.ago(index.at)
        val note = buildString {
            append("Categories are counted from this phone's own media index and the folders you granted.")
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
        column.addView(
            kit.text(item.name, 11.5f, kit.palette.textSecondary).apply {
                maxLines = 2
                setPadding(0, kit.dp(5), 0, 0)
            }
        )
        column.addView(
            kit.text(OeaFilesFormat.ago(item.modified), 11f, kit.palette.textTertiary)
        )
        column.setOnClickListener { onOpenItem(item) }
        return column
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
                    OeaFilesFormat.size(volume.used) + " used of " + OeaFilesFormat.size(volume.total),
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
                    OeaFilesFormat.size(volume.free) + " free" +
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
     * The three media categories come from the system's media index, which the launcher
     * has permission for; the rest come from the index of granted folders. A category
     * with no source is marked as needing access rather than reported as empty — those
     * are opposite statements and only one of them is true.
     */
    private fun tiles(): List<Tile> {
        val hasMedia = media != null && !(media?.permissionMissing ?: false)
        val hasFiles = index.items.isNotEmpty()
        val mediaGap = "Grant photo/video/audio access to count these"
        val filesGap = "Add a folder to count these"
        return OeaFileCategory.grid.map { category ->
            when (category) {
                OeaFileCategory.IMAGE -> Tile(
                    category, R.drawable.oic_photo_library,
                    media?.images?.sumOf { it.size } ?: 0L,
                    media?.images?.size ?: 0,
                    if (!hasMedia) mediaGap else null
                )
                OeaFileCategory.VIDEO -> Tile(
                    category, R.drawable.oic_play_arrow,
                    media?.videos?.sumOf { it.size } ?: 0L,
                    media?.videos?.size ?: 0,
                    if (!hasMedia) mediaGap else null
                )
                OeaFileCategory.AUDIO -> Tile(
                    category, R.drawable.oic_music_note,
                    media?.audio?.sumOf { it.size } ?: 0L,
                    media?.audio?.size ?: 0,
                    if (!hasMedia) mediaGap else null
                )
                else -> Tile(
                    category, iconFor(category),
                    index.totalBytes(category),
                    index.count(category),
                    if (!hasFiles && index.at <= 0) filesGap else null
                )
            }
        }
    }

    private fun iconFor(category: OeaFileCategory): Int = when (category) {
        OeaFileCategory.DOWNLOAD -> R.drawable.oic_file_download
        OeaFileCategory.DOCUMENT -> R.drawable.oic_text_fields
        OeaFileCategory.APK -> R.drawable.oic_phone_android
        OeaFileCategory.ARCHIVE -> R.drawable.oic_file_copy
        else -> R.drawable.oic_folder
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
            else -> OeaFilesFormat.size(tile.bytes) + " · " + tile.count + if (tile.count == 1) " file" else " files"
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
        content.removeAllViews()
        val back = kit.chip("‹ Categories", false) { render() }
        content.addView(back, LinearLayout.LayoutParams(-2, kit.dp(38)).apply { bottomMargin = kit.dp(8) })
        kit.sectionTitle(content, tile.category.label)

        val items = when (tile.category) {
            OeaFileCategory.IMAGE -> media?.images.orEmpty().map { it.toBrowseItem(OeaFileCategory.IMAGE) }
            OeaFileCategory.VIDEO -> media?.videos.orEmpty().map { it.toBrowseItem(OeaFileCategory.VIDEO) }
            OeaFileCategory.AUDIO -> media?.audio.orEmpty().map { it.toBrowseItem(OeaFileCategory.AUDIO) }
            else -> index.of(tile.category)
        }.sortedByDescending { it.modified }

        if (items.isEmpty()) {
            kit.note(content, "Nothing here that OEA can read.")
            return
        }
        val group = kit.group(content)
        items.take(300).forEach { item ->
            kit.row(
                group,
                iconFor(item.category).takeIf { it != R.drawable.oic_folder } ?: R.drawable.oic_text_fields,
                item.name,
                OeaFilesFormat.ago(item.modified) + " · " + OeaFilesFormat.size(item.size) +
                    if (item.folder.isNotBlank()) " · " + item.folder else "",
                chevron = true
            ) { onOpenItem(item) }
        }
        if (items.size > 300) {
            kit.note(content, "Showing the first 300 of ${items.size}.")
        }
    }

    private fun OeaMediaLibrary.Item.toBrowseItem(category: OeaFileCategory) = OeaFileIndex.Item(
        name = name,
        uri = uri.toString(),
        size = size,
        modified = takenAt,
        category = category,
        folder = album
    )
}

/** Sizes and ages, in the words the rest of the launcher uses. */
internal object OeaFilesFormat {

    fun size(bytes: Long): String = when {
        bytes < 0 -> "size unknown"
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        bytes < 1024L * 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(java.util.Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    }

    fun ago(at: Long): String {
        if (at <= 0) return "date unknown"
        val seconds = ((System.currentTimeMillis() - at) / 1000).coerceAtLeast(0)
        return when {
            seconds < 60 -> "just now"
            seconds < 3600 -> "${seconds / 60} min ago"
            seconds < 86_400 -> "${seconds / 3600} h ago"
            seconds < 172_800 -> "yesterday"
            seconds < 30L * 86_400 -> "${seconds / 86_400} days ago"
            else -> "${seconds / (30L * 86_400)} months ago"
        }
    }
}
