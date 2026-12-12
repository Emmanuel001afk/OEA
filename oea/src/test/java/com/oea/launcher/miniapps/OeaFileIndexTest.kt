package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The totals the categories grid is made of.
 *
 * A size on that grid is a claim about the user's storage, so the arithmetic and the
 * search behind it are checked here rather than trusted. Nothing in this test touches
 * Android: [OeaFileIndex.Snapshot] is a plain value precisely so that it can be.
 */
class OeaFileIndexTest {

    private fun item(
        name: String,
        size: Long,
        category: OeaFileCategory,
        folder: String = "Download",
        modified: Long = 1_000L
    ) = OeaFileIndex.Item(name, "content://x/$name", size, modified, category, folder)

    private val snapshot = OeaFileIndex.Snapshot(
        at = 5_000L,
        items = listOf(
            item("a.jpg", 1000, OeaFileCategory.IMAGE),
            item("b.jpg", 2000, OeaFileCategory.IMAGE),
            item("c.mp4", 5000, OeaFileCategory.VIDEO),
        ),
        truncated = false,
        unreadable = 0,
        rootsWalked = 1,
    )

    @Test
    fun aCategoryTotalIsTheSumOfItsFiles() {
        assertEquals(3000L, snapshot.totalBytes(OeaFileCategory.IMAGE))
        assertEquals(5000L, snapshot.totalBytes(OeaFileCategory.VIDEO))
        assertEquals(2, snapshot.count(OeaFileCategory.IMAGE))
        assertEquals(1, snapshot.count(OeaFileCategory.VIDEO))
    }

    @Test
    fun aCategoryWithNothingInItIsZeroAndNotAMissingEntry() {
        assertEquals(0L, snapshot.totalBytes(OeaFileCategory.AUDIO))
        assertEquals(0, snapshot.count(OeaFileCategory.AUDIO))
        assertTrue(snapshot.of(OeaFileCategory.AUDIO).isEmpty())
    }

    @Test
    fun anUnknownSizeIsNotCountedAsZeroInTheWrongDirection() {
        // A provider that hides the size reports -1. Adding that to a total would
        // silently shrink it, so a negative is skipped rather than summed.
        val withUnknown = OeaFileIndex.Snapshot(
            at = 1L,
            items = listOf(
                item("known.jpg", 1000, OeaFileCategory.IMAGE),
                item("hidden.jpg", -1, OeaFileCategory.IMAGE),
            ),
            truncated = false, unreadable = 0, rootsWalked = 1
        )
        assertEquals(1000L, withUnknown.totalBytes(OeaFileCategory.IMAGE))
        // It still counts as a file, because it exists.
        assertEquals(2, withUnknown.count(OeaFileCategory.IMAGE))
    }

    @Test
    fun searchFindsAFileByName() {
        assertEquals(listOf("a.jpg"), snapshot.matches("a.jp").map { it.name })
    }

    @Test
    fun searchFindsAFileByTheFolderItIsIn() {
        val mixed = OeaFileIndex.Snapshot(
            at = 1L,
            items = listOf(
                item("receipt.pdf", 10, OeaFileCategory.DOCUMENT, folder = "Taxes2026"),
                item("photo.jpg", 10, OeaFileCategory.IMAGE, folder = "DCIM"),
            ),
            truncated = false, unreadable = 0, rootsWalked = 1
        )
        assertEquals(listOf("receipt.pdf"), mixed.matches("taxes").map { it.name })
    }

    @Test
    fun searchIsCaseInsensitiveAndIgnoresPadding() {
        assertEquals(listOf("a.jpg"), snapshot.matches("  A.JPG  ").map { it.name })
    }

    @Test
    fun anEmptySearchMatchesNothingRatherThanEverything() {
        // Typing then deleting must not turn the page into a dump of every file.
        assertTrue(snapshot.matches("").isEmpty())
        assertTrue(snapshot.matches("   ").isEmpty())
    }

    /**
     * The Downloads tile, which read "Empty" over a full Download folder.
     *
     * Downloads is the one tile that is about a place rather than a kind of file, so
     * it cannot be a filter on `category`: a screenshot in `Download` is an image and
     * was counted only under Images. The folder it landed in is the evidence, and
     * this pins that the tile now shows it.
     */
    @Test
    fun downloadsCountsWhatIsInTheDownloadFolderWhateverItIs() {
        val downloaded = OeaFileIndex.Snapshot(
            at = 1L,
            items = listOf(
                OeaFileIndex.Item("shot.png", "content://d/1", 100, 1L, OeaFileCategory.IMAGE, "Download"),
                OeaFileIndex.Item("clip.mp4", "content://d/2", 200, 1L, OeaFileCategory.VIDEO, "Download"),
                OeaFileIndex.Item("book.zip", "content://d/3", 300, 1L, OeaFileCategory.ARCHIVE, "Download"),
                // Nested one level deeper: the folder name alone says "Books".
                OeaFileIndex.Item("far.pdf", "content://d/4", 400, 1L, OeaFileCategory.DOCUMENT, "Books", "Download/Books"),
                // Somewhere else entirely.
                OeaFileIndex.Item("dcim.jpg", "content://d/5", 999, 1L, OeaFileCategory.IMAGE, "Camera"),
            ),
            truncated = false, unreadable = 0, rootsWalked = 1
        )
        assertEquals(4, downloaded.count(OeaFileCategory.DOWNLOAD))
        assertEquals(1000L, downloaded.totalBytes(OeaFileCategory.DOWNLOAD))
        // And the types are still counted where they belong: the grid must not lose
        // a picture from Images just because it was downloaded.
        assertEquals(2, downloaded.count(OeaFileCategory.IMAGE))
        assertEquals(1, downloaded.count(OeaFileCategory.VIDEO))
        assertTrue(downloaded.of(OeaFileCategory.DOWNLOAD).any { it.name == "far.pdf" })
    }

    @Test
    fun aFileOutsideAHandsetDownloadFolderIsNotADownload() {
        // "MyDownloads" is a folder a person made and named.
        val named = OeaFileIndex.Snapshot(
            at = 1L,
            items = listOf(
                OeaFileIndex.Item("x.jpg", "content://x/1", 10, 1L, OeaFileCategory.IMAGE, "MyDownloads", "primary:MyDownloads")
            ),
            truncated = false, unreadable = 0, rootsWalked = 1
        )
        assertEquals(0, named.count(OeaFileCategory.DOWNLOAD))
    }

    @Test
    fun anIndexWrittenBeforePathsExistedStillLoads() {
        // `path` is optional so an index saved by an older build keeps working, and
        // the folder name is still enough on its own.
        val legacy = OeaFileIndex.Item("old.apk", "content://l/1", 5, 1L, OeaFileCategory.APK, "Download")
        assertEquals("", legacy.path)
        val snapshot = OeaFileIndex.Snapshot(1L, listOf(legacy), false, 0, 1)
        assertEquals(1, snapshot.count(OeaFileCategory.DOWNLOAD))
    }

    @Test
    fun aSnapshotWithNoIndexIsEmptyAndSaysSo() {
        val empty = OeaFileIndex.Snapshot.EMPTY
        assertEquals(0L, empty.at)
        assertTrue(empty.items.isEmpty())
        assertEquals(0L, empty.totalBytes(OeaFileCategory.IMAGE))
    }

    @Test
    fun anIndexOfNothingIsDistinguishableFromAnIndexNotYetBuilt() {
        // The grid shows "add a folder" for one and "empty" for the other, so the two
        // states must not collapse into the same value.
        val builtButEmpty = OeaFileIndex.Snapshot(1234L, emptyList(), false, 0, 1)
        assertTrue(builtButEmpty.at > 0)
        assertEquals(0L, OeaFileIndex.Snapshot.EMPTY.at)
    }
}
