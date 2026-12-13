package com.oea.launcher.camera

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.oea.launcher.ui.OeaThumbnails
import com.oea.launcher.widgets.OeaWidgetStudio
import java.io.File

/**
 * Telling the rest of the phone that a file exists.
 *
 * A photo written to OEA's private folder is invisible: the gallery, EMAGE's index and
 * the home-screen camera widget all look at the device's own collections. Publishing is
 * the insert-then-publish dance Android 10+ requires (a row, the bytes, then
 * `IS_PENDING = 0`) plus the pre-10 scanner.
 *
 * This is its own object because it was the thing that quietly went wrong twice — a
 * clip that existed only inside OEA, and a photo whose published copy still held the
 * pixels from *before* a touch-up pass — and neither could be seen from the camera file
 * that called it.
 */
object OeaCameraPublisher {

    /** The collection a still belongs in. */
    private const val STILL_RELATIVE = "Pictures/OEA"
    private const val VIDEO_RELATIVE = "Movies/OEA"

    /** Makes a still visible to EMAGE, the system gallery and other apps, once. */
    fun publishStill(context: Context, file: File) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, STILL_RELATIVE)
                    put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                writePending(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values, file)
            }
        }
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
        runCatching { OeaThumbnails.invalidateAll() }
        // The home-screen camera widget shows the newest photo, so it has to be told
        // that there is a new one.
        runCatching { OeaWidgetStudio.refreshWidgets(context, "camera") }
    }

    /**
     * Makes a finished clip visible the way stills are.
     *
     * Recordings used to be handed to MediaScanner from OEA's app-private
     * `Android/data/…/Movies/OEA`, which Android 10+ does not index: the clip existed
     * inside OEA and in no other gallery, while a photo taken a second later appeared
     * everywhere.
     */
    fun publishVideo(context: Context, file: File) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, VIDEO_RELATIVE)
                    put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                writePending(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values, file)
            }
        }
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("video/mp4"), null)
    }

    /**
     * The published row for a name, if one exists.
     *
     * OEA writes every file twice on purpose — once where it develops it, once where
     * the phone can see it — and this is the join between them, by name. It is a
     * lookup, not a copy: it answers which `content://` row a finished file became.
     */
    fun publishedCopy(context: Context, name: String): Uri? = runCatching {
        val collection = if (name.endsWith(".mp4", ignoreCase = true)) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val projection = arrayOf(if (name.endsWith(".mp4", ignoreCase = true)) MediaStore.Video.Media._ID else MediaStore.Images.Media._ID)
        context.contentResolver.query(collection, projection, "${MediaStore.MediaColumns.DISPLAY_NAME} = ?", arrayOf(name), null)
            ?.use { cursor -> if (cursor.moveToFirst()) Uri.withAppendedPath(collection, cursor.getLong(0).toString()) else null }
    }.getOrNull()

    /** Rewrites the published copy in place, after a touch-up pass changed the file. */
    fun syncPublishedCopy(context: Context, file: File) {
        val published = publishedCopy(context, file.name) ?: return
        runCatching {
            context.contentResolver.openOutputStream(published, "wt")?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            }
        }
    }

    /** Removes the published row, so a deleted photo does not come back on the next scan. */
    fun unpublish(context: Context, file: File) {
        val published = publishedCopy(context, file.name)
        if (published != null) runCatching { context.contentResolver.delete(published, null, null) }
    }

    private fun writePending(context: Context, collection: Uri, values: ContentValues, file: File) {
        val resolver = context.contentResolver
        resolver.insert(collection, values)?.let { uri ->
            runCatching { resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } }
            runCatching {
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null
                )
            }
        }
    }
}
