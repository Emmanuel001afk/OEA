package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How a file is named, sized and listed.
 *
 * The complaints behind this were "the way files are represented and named isn't
 * proper or clear" and "it doesn't show all the files as it should". The first is a
 * formatting bug and the second is a completeness bug, so both are pinned here rather
 * than left to a screenshot.
 */
class OeaFileListTest {

    // ------------------------------------------------------------------- naming

    @Test fun theKindIsAWordNotAnIcon() {
        // A row used to show a date, a size and a folder and never what the file was,
        // so a .zip and a .docx were indistinguishable in the list.
        assertEquals("Picture", OeaFileList.kindLabel("holiday.jpg"))
        assertEquals("Video", OeaFileList.kindLabel("clip.mp4"))
        assertEquals("Audio", OeaFileList.kindLabel("track.mp3"))
        assertEquals("Document", OeaFileList.kindLabel("invoice.pdf"))
        assertEquals("Archive", OeaFileList.kindLabel("backup.zip"))
        assertEquals("Installer", OeaFileList.kindLabel("update.apk"))
    }

    @Test fun anUnknownNameFallsBackToItsMimeType() {
        assertEquals("Picture", OeaFileList.kindLabel("noextension", "image/jpeg"))
        assertEquals("File", OeaFileList.kindLabel("mystery.bin", null))
    }

    @Test fun theExtensionSurvivesATruncatedName() {
        // The extension is drawn separately because a two-line name truncates exactly
        // where the extension lives, which made two different files look identical.
        assertEquals("JPG", OeaFileList.extension("IMG_20240101_120000.jpg"))
        assertEquals("APK", OeaFileList.extension("update.apk"))
        assertEquals("PDF", OeaFileList.extension("annual.report.v2.pdf"))
    }

    @Test fun aNameThatHasNoExtensionShowsNone() {
        assertEquals("", OeaFileList.extension("README"))
        assertEquals("", OeaFileList.extension("archive."))
        assertEquals("", OeaFileList.extension(".hidden"))
        // A "dot" with a long tail and a space is not an extension.
        assertEquals("", OeaFileList.extension("notes.final version 2"))
    }

    // -------------------------------------------------------------------- sizes

    @Test fun aMissingSizeIsNeverShownAsZero() {
        // A document provider may return -1. The old formatter printed "0 B", which is
        // the one answer that is certainly wrong: it says the file is empty.
        assertEquals("size not reported", OeaFileList.size(-1))
        assertEquals("0 B", OeaFileList.size(0))
    }

    @Test fun sizesAreReadable() {
        assertEquals("512 B", OeaFileList.size(512))
        assertEquals("2 KB", OeaFileList.size(2048))
        assertEquals("1.5 MB", OeaFileList.size((1.5 * 1024 * 1024).toLong()))
        assertEquals("2.00 GB", OeaFileList.size(2L * 1024 * 1024 * 1024))
    }

    @Test fun aMissingDateSaysSo() {
        assertEquals("date not reported", OeaFileList.ago(0))
        assertEquals("date not reported", OeaFileList.ago(-5))
    }

    // ------------------------------------------------------------------- rows

    @Test fun aRowSaysWhatTheFileIsAndHowBigItIs() {
        val row = OeaFileList.row(
            name = "holiday.jpg",
            modified = System.currentTimeMillis() - 3600_000,
            size = 2 * 1024 * 1024,
            folder = "Camera"
        )
        assertEquals("JPG", row.extension)
        assertEquals("Picture", row.kind)
        // time · size · kind · folder
        assertTrue(row.details.contains("h ago"))
        assertTrue(row.details.contains("2.0 MB"))
        assertTrue(row.details.contains("Picture"))
        assertTrue(row.details.contains("in Camera"))
    }

    @Test fun anUnknownSizeIsOmittedFromTheRowRatherThanShownAsZero() {
        val row = OeaFileList.row("mystery.bin", 0, size = -1)
        assertFalse(row.details.contains("0 B"))
        assertFalse(row.details.contains("size"))
        assertTrue(row.details.contains("date not reported"))
    }

    @Test fun detailsNeverRepeatAValueItDoesNotHave() {
        val details = OeaFileList.details(modified = 0, size = -1, kindLabel = "File")
        assertEquals("date not reported · File", details)
    }

    // -------------------------------------------------------------- completeness

    @Test fun theFirstPageIsDrawnAndTheRestIsReachable() {
        val items = (0 until 1000).toList()
        val first = OeaFileList.page(items)
        assertEquals(OeaFileList.PAGE, first.shown.size)
        assertEquals(1000, first.total)
        assertEquals(700, first.more)
        assertTrue(first.hasMore)

        val second = OeaFileList.page(items, from = 300)
        assertEquals(300, second.shown.first())
        assertEquals(700, second.shown.size)

        // The tail is reachable, which the old "showing the first 300" note did not allow.
        val last = OeaFileList.page(items, from = 900)
        assertEquals(999, last.shown.last())
        assertFalse(last.hasMore)
    }

    @Test fun theFooterSaysWhereYouAre() {
        val page = OeaFileList.page((0 until 1000).toList())
        assertTrue(OeaFileList.moreLabel(page).contains("300 of 1000"))
        assertTrue(OeaFileList.moreLabel(page).contains("700"))
    }

    @Test fun pagingPastTheEndIsSafe() {
        val page = OeaFileList.page(listOf(1, 2, 3), from = 99)
        assertTrue(page.shown.isEmpty())
        assertFalse(page.hasMore)
    }

    @Test fun aNegativeStartDoesNotThrow() {
        val page = OeaFileList.page(listOf(1, 2, 3), from = -5)
        assertEquals(3, page.shown.size)
    }

    // ------------------------------------------------------------------ categories

    @Test fun everyCategoryHasATileExceptTheCatchAll() {
        // A category with no tile is a set of files with no way to reach them. Fonts
        // used to fall into Other and were unreachable; they now have their own tile.
        val grid = OeaFileCategory.grid
        assertTrue(grid.contains(OeaFileCategory.FONT))
        assertFalse(grid.contains(OeaFileCategory.OTHER))
        assertEquals(grid.size, grid.distinct().size)
    }

    @Test fun aFontIsAFontNotOther() {
        assertEquals(OeaFileCategory.FONT, OeaFileCategory.of("Inter-Regular.ttf", null))
        assertEquals(OeaFileCategory.FONT, OeaFileCategory.of("mono.otf", null))
    }

    @Test fun aFileWithNoKindStillLandsInOther() {
        // Other is not shown in the grid, but it must still classify correctly so the
        // folder browser and the index agree about what the file is.
        assertEquals(OeaFileCategory.OTHER, OeaFileCategory.of("mystery.bin", null))
    }

    @Test fun everyGridCategoryIsDistinct() {
        // Two tiles sharing a category would double every row in that category.
        assertEquals(
            OeaFileCategory.grid.size,
            OeaFileCategory.grid.map { it.label }.distinct().size
        )
    }
}
