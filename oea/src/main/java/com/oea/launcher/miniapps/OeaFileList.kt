package com.oea.launcher.miniapps

import java.util.Locale

/**
 * What the file list says about a file, and what it refuses to leave out.
 *
 * ## The complaints this answers
 *
 * "The way files are represented and named isn't proper or clear" and "it doesn't
 * show all the files as it should". Both were true, and they had separate causes:
 *
 * * a row said `12 Aug · 4.2 MB · DCIM` and never said *what* the file is, so a
 *   `.zip` and a `.docx` looked identical in the list;
 * * the size came out as `0 B` whenever the walking provider would not report it,
 *   which reads as an empty file rather than an unknown size;
 * * only the first 300 rows of a category were ever reachable, and anything the
 *   category grid had no tile for — fonts above all — could not be reached at all;
 * * files the media database knows about were missing from their category when a
 *   folder grant was absent, even though OEA had already read them for the gallery.
 *
 * This object holds the decisions, separated from the drawing, so they can be tested
 * without an Activity.
 */
internal object OeaFileList {

    /** How many rows are drawn before the list offers to continue. */
    const val PAGE = 300

    /**
     * What kind of file this is, in a word.
     *
     * Taken from [OeaFileKinds] rather than re-derived, so the label and the action
     * cannot disagree: a row that says "Picture" opens in the gallery.
     */
    fun kindLabel(name: String, mime: String? = null): String =
        OeaFileKinds.kindOfName(name)
            .takeIf { it != OeaFileKinds.Kind.OTHER }
            ?.label
            ?: OeaFileKinds.kindOfMime(mime).label

    /** The extension in capitals, or "" when the name has none. */
    fun extension(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return ""
        val ext = name.substring(dot + 1)
        // A "dot" inside a long tail is not an extension: "notes.final.v2 archive" has
        // nothing after the last dot worth showing.
        if (ext.length > 6 || ext.any { it.isWhitespace() }) return ""
        return ext.uppercase(Locale.US)
    }

    /**
     * A size that never lies about a missing one.
     *
     * A document provider is allowed to return `-1` for a file's size, and the old
     * formatting turned that into "0 B" — the one answer that is certainly wrong.
     */
    fun size(bytes: Long): String = when {
        bytes < 0 -> "size not reported"
        bytes == 0L -> "0 B"
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        bytes < 1024L * 1024 * 1024 ->
            String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    }

    /** When, in the words the rest of the launcher uses. */
    fun ago(at: Long): String {
        if (at <= 0) return "date not reported"
        val seconds = ((System.currentTimeMillis() - at) / 1000).coerceAtLeast(0)
        return when {
            seconds < 60 -> "just now"
            seconds < 3600 -> "${seconds / 60} min ago"
            seconds < 86_400 -> "${seconds / 3600} h ago"
            seconds < 172_800 -> "yesterday"
            seconds < 30L * 86_400 -> "${seconds / 86_400} days ago"
            seconds < 365L * 86_400 -> "${seconds / (30L * 86_400)} months ago"
            else -> "${seconds / (365L * 86_400)} years ago"
        }
    }

    /**
     * The second line of a row: when, how big, what kind.
     *
     * Every clause is omitted rather than faked when its value is unknown, so a row
     * can never read `0 B` because the provider stayed quiet.
     */
    fun details(
        modified: Long,
        size: Long,
        kindLabel: String,
        folder: String? = null,
        extra: String? = null,
    ): String {
        val parts = ArrayList<String>(4)
        parts.add(ago(modified))
        if (size >= 0) parts.add(size(size))
        parts.add(kindLabel)
        if (!extra.isNullOrBlank()) parts.add(extra)
        if (!folder.isNullOrBlank()) parts.add("in " + folder)
        return parts.joinToString(" · ")
    }

    /**
     * How many of [items] to draw now, and what to say about the rest.
     *
     * "Showing the first 300" was a dead end: the other rows were unreachable and the
     * count was the only sign they existed. Now the answer is a page to continue from.
     */
    data class Page<T>(val shown: List<T>, val total: Int, val from: Int = 0) {
        /**
         * How many rows are left *after the ones shown*.
         *
         * This was `total - shown.size`, which is wrong whenever paging starts anywhere
         * but the beginning: requesting rows past the end returned an empty page that
         * still claimed `total` rows remaining. Two tests caught it — the arithmetic
         * that looked obvious was wrong.
         */
        val more: Int get() = (total - (from + shown.size)).coerceAtLeast(0)
        val hasMore: Boolean get() = more > 0
    }

    /** One page of [items], starting at [from]. */
    fun <T> page(items: List<T>, from: Int = 0, size: Int = PAGE): Page<T> {
        val start = from.coerceIn(0, items.size)
        val end = (start + size).coerceAtMost(items.size)
        return Page(items.subList(start, end), items.size, start)
    }

    /**
     * What the button under a paged list says.
     *
     * It names the rows this page holds, not the whole category, so a second page reads
     * "301–600 of 1000" instead of claiming to be the first 300.
     */
    fun moreLabel(page: Page<*>): String {
        if (page.shown.isEmpty()) return "Nothing more to show"
        val first = page.from + 1
        val last = page.from + page.shown.size
        return when {
            page.more <= 0 -> "Showing $first–$last of ${page.total}"
            else -> "Showing $first–$last of ${page.total} — show ${page.more} more"
        }
    }

    // ------------------------------------------------------------- representation

    /** One row's worth of text, ready to draw. */
    data class Row(
        val name: String,
        /** "PDF" or "ZIP"; empty when the name carries no extension. */
        val extension: String,
        /** "Picture", "Installer", … */
        val kind: String,
        /** The line under the name. */
        val details: String,
    )

    /**
     * Turns a file into a row.
     *
     * The extension is shown separately from the name because the name is often long
     * and truncated, and the truncated part is exactly where the extension lives — so
     * an unlabelled row of two `.jpg`s looked like two identical files.
     */
    fun row(
        name: String,
        modified: Long,
        size: Long,
        folder: String? = null,
        mime: String? = null,
        extra: String? = null,
    ): Row {
        val kind = kindLabel(name, mime)
        return Row(
            name = name,
            extension = extension(name),
            kind = kind,
            details = details(modified, size, kind, folder, extra)
        )
    }
}
