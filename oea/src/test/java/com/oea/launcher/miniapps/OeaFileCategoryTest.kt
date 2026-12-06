package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How a file is sorted into the categories grid.
 *
 * The grid is the first thing the Files tab shows, and every number on it is a sum
 * over these decisions. A file in the wrong category moves bytes from one tile to
 * another, so the rules are pinned rather than assumed.
 */
class OeaFileCategoryTest {

    private fun category(name: String, mime: String? = null, path: String = "") =
        OeaFileCategory.of(name, mime, path)

    @Test
    fun picturesArePicturesWhereverTheySit() {
        assertEquals(OeaFileCategory.IMAGE, category("IMG_20260101.jpg"))
        assertEquals(OeaFileCategory.IMAGE, category("screenshot.png", path = "Download"))
        assertEquals(OeaFileCategory.IMAGE, category("noextension", mime = "image/webp"))
    }

    @Test
    fun aPhotoInDownloadsIsStillAPhoto() {
        // The whole reason the type is checked before the folder: a downloaded picture
        // is a picture, and counting it as a download would leave Images short.
        assertEquals(OeaFileCategory.IMAGE, category("cat.jpg", path = "Download"))
        assertEquals(OeaFileCategory.VIDEO, category("clip.mp4", path = "Download"))
    }

    @Test
    fun mediaKindsComeFromTheExtensionFirst() {
        assertEquals(OeaFileCategory.VIDEO, category("movie.mkv"))
        assertEquals(OeaFileCategory.AUDIO, category("track.flac"))
        assertEquals(OeaFileCategory.DOCUMENT, category("letter.pdf"))
        assertEquals(OeaFileCategory.ARCHIVE, category("backup.7z"))
    }

    @Test
    fun anInstallerIsAnInstallerWhereverItWasDownloaded() {
        assertEquals(OeaFileCategory.APK, category("app.apk", path = "Download"))
        assertEquals(OeaFileCategory.APK, category("app.apk", path = "Documents"))
    }

    @Test
    fun somethingWithNoTypeIsADownloadOnlyInADownloadFolder() {
        assertEquals(OeaFileCategory.DOWNLOAD, category("mystery", path = "Download"))
        assertEquals(OeaFileCategory.DOWNLOAD, category("mystery", path = "Downloads"))
        assertEquals(OeaFileCategory.OTHER, category("mystery", path = "Documents"))
        assertEquals(OeaFileCategory.OTHER, category("mystery"))
    }

    @Test
    fun aMimeTypeIsUsedWhenTheNameSaysNothing() {
        assertEquals(OeaFileCategory.VIDEO, category("stream", mime = "video/mp4"))
        assertEquals(OeaFileCategory.AUDIO, category("voice", mime = "audio/ogg"))
        // A provider's generic type must not turn a document into an "other".
        assertEquals(OeaFileCategory.DOCUMENT, category("notes.txt", mime = "application/octet-stream"))
    }

    @Test
    fun aFontIsNotADocument() {
        // Fonts have no tile of their own; they belong in Other rather than being
        // counted as documents the user might want to open.
        assertEquals(OeaFileCategory.OTHER, category("face.otf"))
    }

    @Test
    fun theDownloadFolderTestIsNotFooledByALookalikeName() {
        assertTrue(OeaFileCategory.looksLikeDownloadFolder("/storage/emulated/0/Download"))
        assertTrue(OeaFileCategory.looksLikeDownloadFolder("Downloads"))
        // "MyDownloads" is a folder a user made and named; it is not Android's.
        assertTrue(!OeaFileCategory.looksLikeDownloadFolder("/storage/emulated/0/MyDownloads"))
        assertTrue(!OeaFileCategory.looksLikeDownloadFolder(""))
    }

    @Test
    fun everyCategoryHasATileAndTheGridCoversAllOfThem() {
        // A category with no tile is a category whose files vanish from the screen.
        assertEquals(OeaFileCategory.entries.size, OeaFileCategory.grid.size)
        OeaFileCategory.entries.forEach { assertTrue(it.label.isNotBlank()) }
    }

    @Test
    fun aCategoryKnowsWhereItUsuallyLives() {
        // Used for the first look before any folder has been granted.
        assertTrue("Download" in OeaFileCategory.DOWNLOAD.folders)
        assertTrue("DCIM" in OeaFileCategory.IMAGE.folders)
        assertTrue("Music" in OeaFileCategory.AUDIO.folders)
    }
}
