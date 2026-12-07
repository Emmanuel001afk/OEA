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
    FONT("Fonts", listOf("Download", "Fonts")),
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
                // Fonts used to fall into Other, which has no tile worth tapping and no
                // path to the row. A file a manager can classify but cannot reach is a
                // file it does not show, so they get their own category.
                OeaFileKinds.Kind.FONT -> FONT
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
            val trimmed = path.trim().trimEnd('/', '\\')
            val name = trimmed.substringAfterLast('/').substringAfterLast('\\')
            if (name.equals("Download", ignoreCase = true) ||
                name.equals("Downloads", ignoreCase = true)
            ) return true
            val lower = "/" + trimmed.lowercase().trim('/') + "/"
            return lower.contains("/download/") || lower.contains("/downloads/")
        }

        /** The order the grid is drawn in: the ones people open first come first. */
        /**
         * The order the grid is drawn in: the ones people open first come first.
         *
         * "Other" is deliberately absent. It was the catch-all bucket, and a tile that
         * mixes a `.db` file with a subtitle is not a category anyone can use — worse,
         * anything that landed in it appeared in no list at all. Everything that is not
         * a known kind is now reachable through the folder browser instead, which is
         * where a file with no kind belongs.
         */
        val grid: List<OeaFileCategory> =
            listOf(DOWNLOAD, IMAGE, VIDEO, AUDIO, DOCUMENT, APK, ARCHIVE, FONT)
    }
}
