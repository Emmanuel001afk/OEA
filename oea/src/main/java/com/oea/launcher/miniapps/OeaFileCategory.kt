package com.oea.launcher.miniapps

/**
 * The categories a phone's files are actually sorted into.
 *
 * ## Why this exists
 *
 * Both of the file managers people compare OEA against open on the same screen:
 * a search box, a storage bar, and a grid of categories **with the size of each
 * one**. Not a list of folders — the folders are one tap further in. OEA's Files tab
 * opened on a list of grants and offered nothing until the user had found and granted
 * a folder, which reads as "this does not work" and is the single biggest reason it
 * did not look like a file manager.
 *
 * A category is not a folder. `Downloads` is a folder, but the thing a person means by
 * "Downloads" is *the files I downloaded*, wherever they landed. This maps a file to
 * the category it belongs in using the same classifier the browser already trusts
 * ([OeaFileKinds]), so the grid and the rows cannot disagree about what a file is.
 */
internal enum class OeaFileCategory(
    val label: String,
    /** The storage locations this category is usually found in, for the first look. */
    val folders: List<String>
) {
    IMAGE("Images", listOf("DCIM", "Pictures", "Screenshots")),
    VIDEO("Videos", listOf("DCIM", "Movies", "Videos")),
    AUDIO("Audio", listOf("Music", "Podcasts", "Ringtones", "Recordings")),
    DOCUMENT("Documents", listOf("Documents", "Download")),
    DOWNLOAD("Downloads", listOf("Download", "Downloads")),
    ARCHIVE("Zips", listOf("Download")),
    APK("Installers", listOf("Download")),
    OTHER("Other", listOf(""));

    companion object {

        /**
         * The category of one file.
         *
         * [OeaFileKinds.Kind.DOWNLOAD] does not exist as a *kind* — an APK is an
         * installer whether it sits in `Download` or on a memory card — so the
         * download category is decided by where the file is, and everything else by
         * what it is. That ordering is deliberate: a photo in `Download` is a photo,
         * and calling it a download would mean the Images tile undercounts.
         */
        fun of(name: String, mime: String?, path: String = ""): OeaFileCategory =
            when (OeaFileKinds.kindOfName(name).takeIf { it != OeaFileKinds.Kind.OTHER }
                ?: OeaFileKinds.kindOfMime(mime)) {
                OeaFileKinds.Kind.IMAGE -> IMAGE
                OeaFileKinds.Kind.VIDEO -> VIDEO
                OeaFileKinds.Kind.AUDIO -> AUDIO
                OeaFileKinds.Kind.DOCUMENT -> DOCUMENT
                OeaFileKinds.Kind.ARCHIVE -> ARCHIVE
                OeaFileKinds.Kind.APK -> APK
                // Fonts stay in Other on purpose, and this was got wrong once already.
                // Adding a Fonts tile broke the invariant below and a test that spells
                // out why: every category must have a tile, so a new category without
                // one is a set of files with no way to reach it. Fonts are not worth a
                // tile, so the fix belongs in what Other can do, not in a new category.
                OeaFileKinds.Kind.FONT -> OTHER
                OeaFileKinds.Kind.OTHER ->
                    if (looksLikeDownloadFolder(path)) DOWNLOAD else OTHER
            }

        /**
         * True when [path] names a download folder.
         *
         * [path] may be a bare folder name ("Download"), a display name, or a real
         * relative path — the browser has a folder *name*, not a path, when it builds
         * an item. So the separators are optional: `Download` and
         * `/storage/emulated/0/Download` must both answer yes, and `MyDownloads`, which
         * is a folder a user made and named, must answer no.
         */
        fun looksLikeDownloadFolder(path: String): Boolean {
            if (path.isBlank()) return false
            // A Storage Access Framework provider answers with a *document id*, not a
            // filesystem path: `primary:Download`, `primary:Download/Books`,
            // `1A2B-3C4D:Download`. The volume is separated by a colon and the segments
            // by slashes or backslashes, and a single-segment id has no separator inside
            // it at all - which is why `primary:Download` used to come back false and the
            // Downloads tile counted nothing.
            val trimmed = path.trim().trimEnd('/', '\\')
            // The volume prefix carries no folder information; drop it.
            val insideVolume = trimmed.substringAfter(':', trimmed)
            val segments = insideVolume.split('/', '\\')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (segments.isEmpty()) return false
            // The last segment names the folder the file is in. This is the exact test
            // for `Download` and `Downloads`, and it is deliberately not a "contains"
            // test: `MyDownloads` is a folder a user made and named, not this one.
            val name = segments.last()
            if (name.equals("Download", ignoreCase = true) ||
                name.equals("Downloads", ignoreCase = true)
            ) return true
            // Any segment that *is* a download folder also counts, so a file one level
            // deeper (`Download/2026/January`) is still a download.
            return segments.any {
                it.equals("Download", ignoreCase = true) || it.equals("Downloads", ignoreCase = true)
            }
        }

        /** The order the grid is drawn in: the ones people open first come first. */
        /**
         * The order the grid is drawn in: the ones people open first come first.
         *
         * Every category is here, including "Other". That is deliberate and tested: a
         * category with no tile is a set of files the user cannot reach, so an empty
         * bucket is worse than a mixed one. Anything that lands in Other is listed.
         */
        val grid: List<OeaFileCategory> =
            listOf(DOWNLOAD, IMAGE, VIDEO, AUDIO, DOCUMENT, APK, ARCHIVE, OTHER)
    }
}
