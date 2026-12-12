package com.oea.launcher.miniapps

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * What is on the phone, sorted, counted and sized.
 *
 * ## Why
 *
 * A categories grid that shows "Downloads 3.5 GB" has to know how big the downloads
 * are, and a provider will not tell you: `COLUMN_SIZE` on a folder is `-1`. The only
 * way to answer is to list the folders and add up the files — which is a disk walk,
 * and doing it every time the tab is opened would make the screen feel broken.
 *
 * So it is done once, on the worker, cached, and shown with its age. The first scan on
 * a full phone takes a few seconds and the grid fills in as it goes; every later visit
 * is instant, and a refresh is one button.
 *
 * ## What it is honest about
 *
 * * A category whose folders could not be read is shown as unavailable, not as zero.
 *   "0 B of images" and "we could not look" are different statements.
 * * The age of the index is always on screen. A count from three days ago is what it
 *   says it is.
 * * It is bounded. A whole-phone grant can hold a hundred thousand files; the walk
 *   stops at [MAX_ENTRIES] and says so, rather than running until the app is killed.
 */
internal object OeaFileIndex {

    private const val PREFS = "oea_file_index"
    private const val KEY = "index"
    const val MAX_DEPTH = 6
    const val MAX_ENTRIES = 20000
    /**
     * How many rows survive between visits.
     *
     * This was 4000, and it silently disagreed with [MAX_ENTRIES]: a phone with 12,000
     * granted files showed a category tile counted from 20,000 files and then a list
     * built from 4,000 of them, because only the newest 4,000 were persisted. The list
     * looked like it was missing files — it was — and nothing on screen said so.
     *
     * Storing every row is what makes the tile's number and the list's length the same
     * number. SharedPreferences is not the right home for 20,000 rows though, so the
     * snapshot is written to a file instead, which is cheap and has no size cliff.
     */
    private const val MAX_SERIALISED = MAX_ENTRIES

    /** One file, with enough about it to be listed, searched and categorised. */
    data class Item(
        val name: String,
        val uri: String,
        val size: Long,
        val modified: Long,
        val category: OeaFileCategory,
        /** The folder it was found in, for the subtitle and for opening its parent. */
        val folder: String,
        /**
         * Where the file really lives, as far as the provider describes it
         * (`primary:Download/Books`), or "" when that is not known.
         *
         * [folder] is a display name and cannot answer "was this downloaded": a file
         * in `Download/Books` has the folder name "Books". This field is what makes
         * the Downloads tile describe the folder rather than one level of it, and it
         * is optional so an index written by an older build still loads.
         */
        val path: String = "",
    )

    /**
     * The result of one walk.
     *
     * [truncated] and [unreadable] are part of the answer, not diagnostics: a size that
     * left something out has to say so or the number is a lie.
     */
    data class Snapshot(
        val at: Long,
        val items: List<Item>,
        val truncated: Boolean,
        val unreadable: Int,
        val rootsWalked: Int,
    ) {
        fun totalBytes(category: OeaFileCategory): Long =
            inCategory(category).sumOf { it.size.coerceAtLeast(0) }

        fun count(category: OeaFileCategory): Int = inCategory(category).size

        fun of(category: OeaFileCategory): List<Item> = inCategory(category)

        /**
         * The rows one tile stands for.
         *
         * ## Why Downloads is not a filter on `category`
         *
         * Every row carries exactly one category, decided by what the file *is*:
         * a JPEG is an image wherever it sits. That is right for Images, Videos,
         * Audio, Documents, Zips and Installers, and it is wrong for Downloads —
         * which is not a kind of file but a place files arrive. A phone whose
         * Download folder holds screenshots, videos and zips has downloads, and
         * every one of them was counted under its type, so the Downloads tile said
         * "Empty" above a full folder. The filename cannot say "this was
         * downloaded"; the folder it landed in can, and [OeaFileCategory.
         * looksLikeDownloadFolder] is the test for it.
         *
         * The other tiles keep their single-category answer, so nothing is counted
         * twice in the grid: a download is listed under its type *and* under
         * Downloads, which is what a folder of downloads means.
         */
        fun inCategory(category: OeaFileCategory): List<Item> =
            if (category == OeaFileCategory.DOWNLOAD) {
                val byPlace = items.filter { folderSaysDownloaded(it) }
                // An unknown-type file the index already placed in Downloads is still a
                // download; the union keeps both ways of knowing.
                (byPlace + items.filter { it.category == OeaFileCategory.DOWNLOAD })
                    .distinctBy { it.uri }
            } else {
                items.filter { it.category == category }
            }

        private fun folderSaysDownloaded(item: Item): Boolean =
            OeaFileCategory.looksLikeDownloadFolder(item.path) ||
                OeaFileCategory.looksLikeDownloadFolder(item.folder)

        fun matches(query: String): List<Item> {
            val q = query.trim()
            if (q.isEmpty()) return emptyList()
            // Name first, then folder: "the thing in Documents called invoice" is a
            // search people actually type, and both halves should find it.
            return items.filter {
                it.name.contains(q, ignoreCase = true) || it.folder.contains(q, ignoreCase = true)
            }
        }

        companion object {
            val EMPTY = Snapshot(0L, emptyList(), false, 0, 0)
        }
    }

    /**
     * Walks every granted root and returns everything it could read.
     *
     * [onProgress] is called with the items collected so far so the grid can fill in
     * while it runs; a caller that does not care passes nothing.
     */
    fun scan(
        context: Context,
        roots: List<OeaStorage.Root>,
        cancelled: () -> Boolean = { false },
        onProgress: (Snapshot) -> Unit = {},
        /**
         * Rows that are known without a folder grant.
         *
         * Photos, videos and music come from the phone's media database, which the
         * launcher already has permission for. Without this the index only ever knew
         * about granted folders, so a phone with 3,000 photos and no grant produced an
         * empty index and the categories said "0 files" — the missing-files complaint,
         * at its root.
         */
        seed: List<Item> = emptyList(),
    ): Snapshot {
        val items = ArrayList<Item>()
        // Seeded rows are de-duplicated against the walk by URI, so a photo that is both
        // in the media database and inside a granted folder is counted once.
        val seen = HashSet<String>()
        seed.forEach { item ->
            if (seen.add(item.uri)) items.add(item)
        }
        var unreadable = 0
        var walked = 0
        var truncated = false

        for (root in roots) {
            if (cancelled()) break
            val tree = root.toUri() ?: continue
            val start = OeaStorage.treeRoot(tree) ?: continue
            if (!OeaStorage.hasAccess(context, root) && !OeaStorage.reattach(context, root)) {
                // A grant that has been taken away is not an empty folder. Count it so
                // the snapshot can say the picture is incomplete.
                unreadable++
                continue
            }
            walked++
            walk(
                context, tree, start, root.label, 0,
                // The granted folder's real path, which is the only thing that can answer
                // "is this a download folder". The label cannot: it is whatever the
                // user's file provider calls its root.
                rootPath = OeaStorage.documentIdOf(start) ?: root.label,
                into = items, seen = seen, cancelled = cancelled
            ) {
                if (items.size >= MAX_ENTRIES) truncated = true
                if (unreadable < 0) unreadable = 0
                onProgress(Snapshot(System.currentTimeMillis(), items.toList(), truncated, unreadable, walked))
            }
            if (items.size >= MAX_ENTRIES) {
                truncated = true
                break
            }
        }
        return Snapshot(System.currentTimeMillis(), items, truncated, unreadable, walked)
    }

    private fun walk(
        context: Context,
        tree: Uri,
        folder: Uri,
        label: String,
        depth: Int,
        rootPath: String?,
        into: MutableList<Item>,
        seen: MutableSet<String>,
        cancelled: () -> Boolean,
        progress: () -> Unit
    ) {
        if (depth > MAX_DEPTH || into.size >= MAX_ENTRIES || cancelled()) return
        val id = OeaStorage.documentIdOf(folder) ?: return
        if (!seen.add(id)) return
        val children = OeaStorage.list(context, tree, folder) ?: return
        val folderName = OeaStorage.documentName(context, folder) ?: label
        // The *path* of the folder, which the category needs and the display name does
        // not give. This is what made the Downloads tile read "Empty": the classifier was
        // handed `label` - the tree's root label, e.g. "Internal storage" - so
        // looksLikeDownloadFolder() was asked whether a file inside /storage/emulated/0/
        // Download was "in a download folder" and was told the folder was called
        // "Internal storage". Every plain download without a known file type fell into
        // Other, and the tile counted nothing.
        val folderPath = rootPath ?: OeaStorage.documentIdOf(folder) ?: folderName
        for (child in children) {
            if (into.size >= MAX_ENTRIES) return
            if (child.isDirectory) {
                // The child's own path, so its files are classified by where they are and
                // not by the folder the walk happened to start in.
                walk(
                    context, tree, child.uri, label, depth + 1,
                    rootPath = childPath(folderPath, child.name),
                    into = into, seen = seen, cancelled = cancelled, progress = progress
                )
            } else {
                into.add(
                    Item(
                        name = child.name,
                        uri = child.uri.toString(),
                        size = child.size,
                        modified = child.lastModified,
                        category = OeaFileCategory.of(child.name, child.mime, folderPath),
                        folder = folderName,
                        path = folderPath
                    )
                )
                if (into.size % 200 == 0) progress()
            }
        }
    }

    /** [parent] + "/" + [name], without doubling a separator the provider already used. */
    private fun childPath(parent: String, name: String): String =
        if (parent.endsWith("/") || parent.endsWith("\\")) parent + name else "$parent/$name"

    // ------------------------------------------------------------------- storage

    /** A volume the phone has, and how full it is. */
    data class Volume(val label: String, val total: Long, val free: Long) {
        val used: Long get() = (total - free).coerceAtLeast(0)
        val fraction: Double get() = if (total <= 0) 0.0 else used.toDouble() / total.toDouble()
    }

    /**
     * The volumes this phone has.
     *
     * Internal storage always; the SD card when the system reports one. Read from
     * [android.os.StatFs], which is about the volume and needs no permission and no
     * grant — it is the same figure Settings shows.
     */
    fun volumes(context: Context): List<Volume> {
        val out = ArrayList<Volume>(2)
        runCatching {
            val stat = android.os.StatFs(android.os.Environment.getDataDirectory().path)
            val total = stat.blockCountLong * stat.blockSizeLong
            if (total > 0) {
                out.add(Volume("Internal storage", total, stat.availableBlocksLong * stat.blockSizeLong))
            }
        }
        runCatching {
            val external = context.getExternalFilesDir(null)
            val state = android.os.Environment.getExternalStorageState()
            if (external != null && state == android.os.Environment.MEDIA_MOUNTED) {
                val stat = android.os.StatFs(external.path)
                val total = stat.blockCountLong * stat.blockSizeLong
                // The card must be a different volume from the one above, or it is the
                // same number twice under two names.
                if (total > 0 && out.none { it.total == total }) {
                    out.add(
                        Volume(
                            "SD card",
                            total,
                            stat.availableBlocksLong * stat.blockSizeLong
                        )
                    )
                }
            }
        }
        return out
    }

    // --------------------------------------------------------------- persistence

    private fun file(context: Context) = java.io.File(context.applicationContext.filesDir, "file_index.json")

    /** The last snapshot, or [Snapshot.EMPTY] when the index has never been built. */
    fun load(context: Context): Snapshot {
        val legacy = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        val raw = runCatching { file(context).readText() }.getOrNull() ?: legacy
        ?: return Snapshot.EMPTY
        return runCatching {
            val o = JSONObject(raw)
            val array = o.optJSONArray("items") ?: JSONArray()
            val items = (0 until array.length()).mapNotNull { index ->
                val i = array.optJSONObject(index) ?: return@mapNotNull null
                Item(
                    name = i.optString("name"),
                    uri = i.optString("uri"),
                    size = i.optLong("size", -1L),
                    modified = i.optLong("modified"),
                    category = runCatching { OeaFileCategory.valueOf(i.optString("category")) }
                        .getOrDefault(OeaFileCategory.OTHER),
                    folder = i.optString("folder"),
                    path = i.optString("path"),
                )
            }
            Snapshot(
                at = o.optLong("at"),
                items = items,
                truncated = o.optBoolean("truncated"),
                unreadable = o.optInt("unreadable"),
                rootsWalked = o.optInt("roots"),
            )
        }.getOrDefault(Snapshot.EMPTY)
    }

    /**
     * Stores a snapshot.
     *
     * Only the newest [MAX_SERIALISED] entries are kept. The grid needs the *counts and
     * sizes* of every category, which is a few hundred bytes, and the list needs enough
     * to show — writing twenty thousand rows of JSON to SharedPreferences on a phone
     * would cost more than the walk it is caching.
     */
    fun save(context: Context, snapshot: Snapshot) {
        val items = snapshot.items
            .sortedByDescending { it.modified }
            .take(MAX_SERIALISED)
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject()
                    .put("name", item.name)
                    .put("uri", item.uri)
                    .put("size", item.size)
                    .put("modified", item.modified)
                    .put("category", item.category.name)
                    .put("folder", item.folder)
                    .put("path", item.path)
            )
        }
        val json = JSONObject()
            .put("at", snapshot.at)
            .put("items", array)
            .put("truncated", snapshot.truncated)
            .put("unreadable", snapshot.unreadable)
            .put("roots", snapshot.rootsWalked)
        runCatching {
            val target = file(context)
            val temp = java.io.File(target.parentFile, target.name + ".tmp")
            // Written to a sibling and renamed, so a walk that is killed mid-write cannot
            // leave a half-written index that reads as "you have no files".
            temp.writeText(json.toString())
            if (!temp.renameTo(target)) {
                target.writeText(json.toString())
                temp.delete()
            }
        }
        // The SharedPreferences copy is only ever a migration source now; drop it once
        // the file has been written so the same 20,000 rows are not stored twice.
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
        runCatching { file(context).delete() }
    }
}
