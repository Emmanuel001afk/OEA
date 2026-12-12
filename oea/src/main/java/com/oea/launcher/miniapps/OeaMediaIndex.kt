package com.oea.launcher.miniapps

import android.content.Context

/**
 * Turns the phone's media database into rows for the file index.
 *
 * ## Why the index cannot rely on folder grants alone
 *
 * A grant is something the user has to go and find. Until they do, the index knew
 * nothing: on a phone with thousands of photos and no granted folder, every category
 * read "0 files" and the Files tab looked like it did not work — which is exactly what
 * was reported. The media database needs no grant, because the launcher already holds
 * the read permission for the gallery, and it knows where each file really is.
 *
 * So the walk is **seeded** with what the media database knows before it descends into
 * any granted folder. The result describes the phone; the grants only add what media
 * cannot see — documents, zips, installers.
 *
 * ## What this cannot cover, stated rather than hidden
 *
 * The media database indexes pictures, video and audio. A PDF, a zip or an APK outside
 * a granted folder is invisible to every app on Android without a grant, so the
 * Documents, Zips and Installers tiles genuinely need one — and they say so instead of
 * reporting zero. That distinction is why this function returns only three categories.
 */
internal object OeaMediaIndex {

    /**
     * One row per media item, ready for [OeaFileIndex.scan].
     *
     * Reads the cached snapshot: the gallery has already scanned these, so this is a
     * lookup and not a second walk. Returns empty when there is no permission yet,
     * which leaves the walk exactly as it was.
     */
    fun seed(context: Context): List<OeaFileIndex.Item> {
        val snapshot = OeaMediaLibrary.cached() ?: return emptyList()
        if (snapshot.permissionMissing) return emptyList()
        val out = ArrayList<OeaFileIndex.Item>(
            snapshot.images.size + snapshot.videos.size + snapshot.audio.size
        )
        snapshot.images.forEach { item ->
            out.add(toItem(item, OeaFileCategory.IMAGE))
        }
        snapshot.videos.forEach { item ->
            out.add(toItem(item, OeaFileCategory.VIDEO))
        }
        snapshot.audio.forEach { item ->
            out.add(toItem(item, OeaFileCategory.AUDIO))
        }
        return out
    }

    /**
     * The folder a media item sits in.
     *
     * `relativePath` is a real path such as `DCIM/Camera/`, which is what a person
     * means by "where is it"; the album name is the fallback because it is what the
     * gallery shows and is never blank.
     */
    private fun toItem(item: OeaMediaLibrary.Item, category: OeaFileCategory): OeaFileIndex.Item {
        val folder = item.relativePath
            .trimEnd('/')
            .substringAfterLast('/')
            .ifBlank { item.album }
            .ifBlank { category.label }
        return OeaFileIndex.Item(
            name = item.name,
            uri = item.uri.toString(),
            size = item.size,
            modified = item.takenAt,
            category = category,
            folder = folder,
            // The media database reports the full relative path (`Download/Books/`),
            // which is what says a file was downloaded even when its own folder is
            // called something else.
            path = item.relativePath.trimEnd('/')
        )
    }
}
