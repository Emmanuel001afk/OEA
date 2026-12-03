package com.oea.launcher.miniapps

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * The folders Console has been granted, remembered across restarts.
 *
 * A Storage Access Framework grant survives a reboot but the *list* of folders
 * does not — Android remembers the URI, not why the app asked for it. So the
 * roots are kept here, and on startup each one is re-attached against the OS. A
 * root whose grant has since been revoked is kept and marked, not silently
 * dropped: "the folder you added is no longer allowed" is information the user
 * needs, and an entry that quietly disappears is how people conclude the app ate
 * their files.
 *
 * The store is deliberately JSON in SharedPreferences rather than a database.
 * There are rarely more than a handful of roots, they are read once at startup,
 * and a corrupt row should lose one folder rather than fail the whole list —
 * [load] drops unreadable entries individually for exactly that reason.
 */
/**
 * Remembers which trees the user granted Console, so the browser has roots on the
 * next launch.
 *
 * It is internal because every type it deals in (`OeaStorage.Root`, `OeaStorage.Entry`)
 * is internal to the mini-app package: a public function here would expose them and
 * the compiler refuses exactly that.
 */
internal object OeaConsoleStorageStore {

    private const val PREFS = "oea_console_files_v1"
    private const val KEY_ROOTS = "roots"
    private const val KEY_COLUMNS = "columns"
    private const val KEY_SORT = "sort"
    private const val KEY_SHOW_HIDDEN = "show_hidden"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The remembered roots, in the order the user added them. */
    internal fun roots(context: Context): List<OeaStorage.Root> {
        val raw = prefs(context).getString(KEY_ROOTS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        val out = ArrayList<OeaStorage.Root>()
        runCatching {
            val array = JSONArray(raw)
            for (index in 0 until array.length()) {
                // One unreadable entry loses one folder, not the list.
                val row = array.optJSONObject(index) ?: continue
                val uri = row.optString("uri", "")
                if (uri.isBlank()) continue
                out.add(
                    OeaStorage.Root(
                        uri = uri,
                        label = row.optString("label", "Folder").ifBlank { "Folder" },
                        isPrimary = row.optBoolean("primary", false)
                    )
                )
            }
        }
        return out
    }

    /** Adds a root, replacing an existing grant of the same tree rather than duplicating it. */
    internal fun add(context: Context, root: OeaStorage.Root): List<OeaStorage.Root> {
        val current = roots(context).filterNot { it.uri == root.uri }
        return save(context, current + root)
    }

    /** Forgets a root. The OS grant is released by the caller, because that can fail. */
    internal fun remove(context: Context, uri: String): List<OeaStorage.Root> =
        save(context, roots(context).filterNot { it.uri == uri })

    /** Renames a root's label only; the grant is untouched. */
    internal fun relabel(context: Context, uri: String, label: String): List<OeaStorage.Root> =
        save(context, roots(context).map { if (it.uri == uri) it.copy(label = label) else it })

    private fun save(context: Context, list: List<OeaStorage.Root>): List<OeaStorage.Root> {
        val array = JSONArray()
        list.forEach { root ->
            array.put(
                JSONObject()
                    .put("uri", root.uri)
                    .put("label", root.label)
                    .put("primary", root.isPrimary)
            )
        }
        prefs(context).edit().putString(KEY_ROOTS, array.toString()).apply()
        return list
    }

    /**
     * Drops every root the OS no longer grants, returning what was removed.
     *
     * Called once when the browser opens. Keeping the entry would be worse than
     * useless: tapping it would throw `SecurityException`, and an app that crashes
     * when you tap a folder has lost your trust faster than one that says "this
     * folder needs permission again".
     */
    internal fun pruneRevoked(context: Context): List<OeaStorage.Root> {
        val held = OeaStorage.heldTrees(context).map { it.toString() }.toSet()
        val current = roots(context)
        val keep = current.filter { it.uri in held || OeaStorage.hasAccess(context, it) }
        val dropped = current.filterNot { it in keep }
        if (dropped.isNotEmpty()) save(context, keep)
        return dropped
    }

    /** Column count for the file grid. */
    fun columns(context: Context): Int = prefs(context).getInt(KEY_COLUMNS, 1).coerceIn(1, 2)

    fun setColumns(context: Context, columns: Int) {
        prefs(context).edit().putInt(KEY_COLUMNS, columns.coerceIn(1, 2)).apply()
    }

    /** The remembered sort order, as an [OeaStorageSort] name. */
    fun sort(context: Context): String = prefs(context).getString(KEY_SORT, "name").orEmpty()

    fun setSort(context: Context, sort: String) {
        prefs(context).edit().putString(KEY_SORT, sort).apply()
    }

    /** Whether dotfiles and hidden documents are listed. */
    fun showHidden(context: Context): Boolean = prefs(context).getBoolean(KEY_SHOW_HIDDEN, false)

    fun setShowHidden(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHOW_HIDDEN, show).apply()
    }
}

/**
 * How a folder listing is ordered.
 *
 * Each case names what it sorts by, so the chip in the UI reads the same word the
 * comparator uses and the two cannot drift.
 */
enum class OeaStorageSort(val label: String) {
    NAME("Name"),
    SIZE("Size"),
    DATE("Newest"),
    KIND("Type");

    companion object {
        fun of(name: String?): OeaStorageSort = entries.firstOrNull { it.name.equals(name, true) } ?: NAME
    }
}

/**
 * Sorts a listing, folders always first.
 *
 * Folders-first is unconditional in every case. Size and date order on a folder
 * are meaningless (a folder reports -1 bytes and the time it was created), and a
 * browser that mixes them into the middle of a file list makes the user hunt for
 * the folder they can see.
 */
internal fun List<OeaStorage.Entry>.sortedFor(sort: OeaStorageSort, descending: Boolean = false): List<OeaStorage.Entry> {
    val byFolders = compareByDescending<OeaStorage.Entry> { it.isDirectory }
    val secondary: Comparator<OeaStorage.Entry> = when (sort) {
        OeaStorageSort.NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
        OeaStorageSort.SIZE -> compareBy { it.size }
        OeaStorageSort.DATE -> compareBy { it.lastModified }
        OeaStorageSort.KIND -> compareBy<OeaStorage.Entry> { it.mime }.thenBy { it.name.lowercase() }
    }
    return sortedWith(byFolders.then(if (descending) secondary.reversed() else secondary))
}
