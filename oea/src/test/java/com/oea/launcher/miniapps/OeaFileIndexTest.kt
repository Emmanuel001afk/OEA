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
