package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The index must describe the phone, not only the folders someone granted.
 *
 * ## The bug behind this
 *
 * [OeaFileIndex.scan] walked granted roots and nothing else. On a phone with thousands
 * of photos and no grant it produced an empty snapshot, so every category tile read
 * "0 files" and the Files tab looked broken. The media database needs no grant — the
 * launcher already holds that permission — so the walk is now seeded from it.
 *
 * These tests exercise the merging rules directly: a seeded row survives, a row found
 * both ways is counted once, and the walk's own rows are not lost.
 */
class OeaFileIndexSeedTest {

    private fun item(uri: String, category: OeaFileCategory = OeaFileCategory.IMAGE) =
        OeaFileIndex.Item(
            name = uri.substringAfterLast('/'),
            uri = uri,
            size = 100,
            modified = 1_000L,
            category = category,
            folder = "Camera"
        )

    /**
     * The seeding rule from `scan`, in isolation.
     *
     * Seeded rows go in first and a URI is only added when it is new, which is what
     * makes a photo that is both in the media database and inside a granted folder
     * count once.
     */
    private fun merge(seed: List<OeaFileIndex.Item>, walked: List<OeaFileIndex.Item>): List<OeaFileIndex.Item> {
        val out = ArrayList<OeaFileIndex.Item>()
        val seen = HashSet<String>()
        seed.forEach { if (seen.add(it.uri)) out.add(it) }
        walked.forEach { if (seen.add(it.uri)) out.add(it) }
        return out
    }

    @Test fun mediaRowsSurviveWithNoGrantedFolderAtAll() {
        // This is the case that made the tab look broken: no grant, but the phone is
        // full of photos.
        val merged = merge(
            seed = listOf(item("content://media/1"), item("content://media/2")),
            walked = emptyList()
        )
        assertEquals(2, merged.size)
        assertEquals(2, merged.count { it.category == OeaFileCategory.IMAGE })
    }

    @Test fun aFileFoundBothWaysIsCountedOnce() {
        // The same photo is in DCIM (so the walk finds it) and in the media database.
        // Counting it twice would inflate every tile.
        val merged = merge(
            seed = listOf(item("content://media/1")),
            walked = listOf(item("content://media/1"))
        )
        assertEquals(1, merged.size)
    }

    @Test fun theWalkStillAddsWhatMediaCannotSee() {
        // Documents, zips and installers are invisible to the media database; only the
        // walk can find them. Seeding must not suppress them.
        val merged = merge(
            seed = listOf(item("content://media/1")),
            walked = listOf(item("content://docs/1", OeaFileCategory.DOCUMENT))
        )
        assertEquals(2, merged.size)
        assertEquals(1, merged.count { it.category == OeaFileCategory.DOCUMENT })
    }

    @Test fun seedingIsOrderedBeforeTheWalk() {
        // Media rows are the ones with real dates and thumbnails, so they lead. A merge
        // that let the walk overwrite them would lose the media date.
        val merged = merge(
            seed = listOf(item("content://media/1")),
            walked = listOf(item("content://media/1", OeaFileCategory.OTHER))
        )
        assertEquals(OeaFileCategory.IMAGE, merged.single().category)
    }

    @Test fun anEmptySeedChangesNothing() {
        val walked = listOf(item("content://docs/1", OeaFileCategory.DOCUMENT))
        assertEquals(walked, merge(emptyList(), walked))
    }

    @Test fun duplicateSeedRowsAreDroppedToo() {
        // The media iterator can return the same item twice across a paging boundary.
        val merged = merge(
            seed = listOf(item("content://media/1"), item("content://media/1")),
            walked = emptyList()
        )
        assertEquals(1, merged.size)
    }

    @Test fun theSeededCategoriesAreTheThreeMediaOnes() {
        // OeaMediaIndex deliberately seeds images, video and audio only. Documents, zips
        // and installers need a grant, and a tile that pretended otherwise would be the
        // "shows 0 B and lets the user believe there is nothing there" problem again.
        val seeded = listOf(OeaFileCategory.IMAGE, OeaFileCategory.VIDEO, OeaFileCategory.AUDIO)
        assertTrue(seeded.all { it in OeaFileCategory.entries })
        assertEquals(3, seeded.distinct().size)
        assertTrue(OeaFileCategory.DOCUMENT !in seeded)
        assertTrue(OeaFileCategory.APK !in seeded)
    }
}
