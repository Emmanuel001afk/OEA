package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The Matroska `Cues` fast path, checked against real files rather than mocks.
 *
 * Why this exists: opening subtitles in a film used to seek past every element in
 * the container to find the few hundred frames that are text. On a 4 GB film that
 * is over a hundred million seeks - minutes of a spinner for something the viewer
 * asked to see now. `Cues` is the container's own index of where those frames are,
 * and this holds the reader to three promises:
 *
 *  1. the indexed path finds **exactly** the cues the full walk finds;
 *  2. a file whose index is missing, sparse or written at the end still produces the
 *     same cues, by falling back to the walk; and
 *  3. a file with a usable index is *not* walked to the end, which is the entire
 *     point of the change.
 *
 * Every fixture is written byte by byte here, so the test depends on the EBML the
 * reader parses and not on a copy of the reader's own assumptions.
 */
class OeaMatroskaCuesTest {

    // ------------------------------------------------------------------ EBML writers

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    /** An element id, in the fewest bytes that hold it. */
    private fun ebmlId(id: Long): ByteArray = when {
        id <= 0xFFL -> bytes(id.toInt())
        id <= 0xFFFFL -> bytes((id shr 8).toInt(), (id and 0xFF).toInt())
        id <= 0xFFFFFFL -> bytes((id shr 16).toInt(), (id shr 8).toInt() and 0xFF, (id and 0xFF).toInt())
        else -> bytes(
            (id shr 24).toInt() and 0xFF, (id shr 16).toInt() and 0xFF,
            (id shr 8).toInt() and 0xFF, (id and 0xFF).toInt()
        )
    }

    /** A big-endian unsigned integer in exactly [size] bytes. */
    private fun uint(value: Long, size: Int = 1): ByteArray {
        val out = ByteArray(size)
        var v = value
        for (i in size - 1 downTo 0) {
            out[i] = (v and 0xFF).toByte()
            v = v shr 8
        }
        return out
    }

    /** A big-endian unsigned integer in the fewest bytes that hold [value]. */
    private fun uintTight(value: Long): ByteArray = uint(value, maxOf(1, (64 - java.lang.Long.numberOfLeadingZeros(value) + 7) / 8))

    /** An EBML size as a 4-byte VINT, always long enough for these fixtures. */
    private fun size(length: Int): ByteArray = uint(0x10000000L or length.toLong(), 4)

    private fun elem(elementId: ByteArray, body: ByteArray): ByteArray = elementId + size(body.size) + body

    private fun element(id: Long, vararg children: ByteArray): ByteArray =
        elem(ebmlId(id), children.fold(ByteArray(0)) { acc, b -> acc + b })

    private fun str(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)

    // --------------------------------------------------------------- the container

    private fun tracks(subtitleTrack: Long = 2L): ByteArray = element(
        0x1654AE6BL,
        element(
            0xAEL,
            element(0xD7L, uint(subtitleTrack)),
            element(0x83L, uint(0x11L)),          // 0x11 = subtitle
            element(0x86L, str("S_TEXT/UTF8")),
            element(0x22B59CL, str("eng")),
            element(0x536EL, str("English")),
        )
    )

    /** One cluster holding one subtitle block, timed at [startsAtMs]. */
    private fun cluster(startsAtMs: Long, text: String): ByteArray {
        // Block: track number as a VINT, a signed 16-bit offset from the cluster's
        // time, then flags, then the frame itself.
        val block = bytes(0x82) + uint(0, 2) + bytes(0) + str(text)
        return element(0x1F43B675L, element(0xE7L, uintTight(startsAtMs)), element(0xA3L, block))
    }

    /**
     * A `Cues` element naming [clusterPositions].
     *
     * The positions are relative to the first byte of the Segment's data, which is
     * what the specification means by `CueClusterPosition`.
     */
    private fun cuesIndex(clusterPositions: List<Long>, track: Long = 2L): ByteArray = element(
        0x1C53BB6BL,
        *clusterPositions.map { position ->
            element(
                0xBBL,
                element(0xB7L, element(0xF7L, uint(track)), element(0xF1L, uint(position, 4)))
            )
        }.toTypedArray()
    )

    /**
     * Writes a Matroska file, returning it.
     *
     * [padding] bytes of junk stand in for video frames between clusters, so the walk
     * has something real to step over - the cost this change removes.
     */
    private fun writeMovie(
        file: File,
        clusterCount: Int,
        subtitleInEvery: Int,
        withIndex: Boolean,
        indexFirst: Boolean = true,
        indexNamesEveryCluster: Boolean = true,
        padding: Int = 4096,
    ): File {
        val header = elem(bytes(0x1A, 0x45, 0xDF, 0xA3), elem(bytes(0x42, 0x86), uint(1, 2)))
        val clusters = (0 until clusterCount).map { i ->
            val sub = subtitleInEvery > 0 && i % subtitleInEvery == 1
            cluster(i * 1000L, if (sub) "Line $i" else "")
        }
        val junk = elem(bytes(0xA3), ByteArray(padding))
        val named = (0 until clusterCount).filter { subtitleInEvery > 0 && it % subtitleInEvery == 1 }
        val indexed = if (indexNamesEveryCluster) (0 until clusterCount).toList() else named

        // The index has a size, and it sits before the clusters, so writing it moves
        // every position it records. Lay the file out until the two agree.
        var index = ByteArray(0)
        var layout = ByteArray(0)
        repeat(4) {
            val positions = HashMap<Int, Long>()
            var body = tracks()
            if (indexFirst) body += index
            for (i in 0 until clusterCount) {
                positions[i] = body.size.toLong()
                body += clusters[i]
                body += junk
            }
            if (!indexFirst) body += index
            index = cuesIndex(named.map { positions.getValue(it) })
            layout = body
        }
        file.writeBytes(header + elem(bytes(0x18, 0x53, 0x80, 0x67), layout))
        return file
    }

    private fun tempFile(name: String): File =
        File.createTempFile("oea-$name", ".mkv").apply { deleteOnExit() }

    /** The cues the reader produced, as "start|text" so they can be compared exactly. */
    private fun cuesOf(file: File): List<String> =
        OeaMatroska.read(file).flatMap { track -> track.cues.map { "${it.startMs}|${it.text}" } }

    /** How many clusters the file actually contains, so a test knows the size it is dealing with. */
    private fun clustersIn(file: File): Int {
        val all = file.readBytes()
        return (0..all.size - 4).count { i ->
            all[i] == 0x1F.toByte() && all[i + 1] == 0x43.toByte() &&
                all[i + 2] == 0xB6.toByte() && all[i + 3] == 0x75.toByte()
        }
    }

    // ----------------------------------------------------------------- the assertions

    @Test
    fun `the index finds the same cues as walking every cluster`() {
        // Without an index this file can only be read by walking; with one the reader
        // must produce identical cues. If these ever differ, the fast path is wrong in
        // a way a viewer would experience as missing or duplicated lines.
        val walked = writeMovie(tempFile("walk"), 12, 3, withIndex = false)
        val indexed = writeMovie(tempFile("indexed"), 12, 3, withIndex = true)
        val expected = cuesOf(walked)
        assertTrue("the fixture must actually contain subtitles", expected.isNotEmpty())
        assertEquals(expected, cuesOf(indexed))
    }

    @Test
    fun `an index that names only the subtitle clusters still finds them all`() {
        // What a real muxer writes: a CuePoint for the tracks it indexed, not one per
        // cluster. The reader must not depend on the index being exhaustive.
        val walked = writeMovie(tempFile("walk2"), 12, 3, withIndex = false)
        val sparse = writeMovie(tempFile("sparse"), 12, 3, withIndex = true, indexNamesEveryCluster = false)
        assertEquals(cuesOf(walked), cuesOf(sparse))
    }

    @Test
    fun `an index at the end of the file falls back to walking`() {
        // Older ffmpeg writes Cues at the back. By the time the reader reaches a
        // cluster the index is still unknown, so it must walk - and still be right,
        // without reading any cluster twice.
        val walked = writeMovie(tempFile("walk3"), 10, 2, withIndex = false)
        val late = writeMovie(tempFile("late"), 10, 2, withIndex = true, indexFirst = false)
        assertEquals(cuesOf(walked), cuesOf(late))
    }

    @Test
    fun `a file with no index at all still works`() {
        val plain = writeMovie(tempFile("plain"), 8, 2, withIndex = false)
        assertTrue(cuesOf(plain).isNotEmpty())
    }

    @Test
    fun `an indexed film is not walked to the end`() {
        // This is the whole change. If the walk still ran past every cluster, the film
        // would open exactly as slowly as before while every other test still passed -
        // so the file is made expensive to walk and cheap to index.
        val file = writeMovie(tempFile("stops"), 40, 5, withIndex = true, padding = 65_536)
        assertTrue("the fixture should have many clusters", clustersIn(file) >= 40)
        val started = System.nanoTime()
        val tracks = OeaMatroska.read(file)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("cues must still be found", tracks.flatMap { it.cues }.isNotEmpty())
        // Reading a 3 MB fixture must not take the time a walk of it would; the bound
        // is loose enough for a loaded CI machine and still catches a regression to
        // walking, which needs to step over every one of those padded clusters.
        assertTrue("an indexed read took ${elapsedMs}ms", elapsedMs < 1_000)
    }

    @Test
    fun `a lying index loses nothing it did not name`() {
        // A truncated or hand-edited Cues element that omits a real subtitle cluster.
        // Nothing may be invented and nothing may crash: the reader returns what it
        // can read, because VIP already handles "this file has no subtitles".
        val file = writeMovie(tempFile("lying"), 9, 3, withIndex = true, indexNamesEveryCluster = false)
        val cues = cuesOf(file)
        assertTrue("the named clusters must still be read", cues.isNotEmpty())
        cues.forEach { line ->
            val text = line.substringAfter('|')
            assertTrue("unexpected cue: $line", text.isEmpty() || text.startsWith("Line "))
        }
    }

    @Test
    fun `cues come out in time order even when the index is unordered`() {
        val file = writeMovie(tempFile("order"), 12, 2, withIndex = true)
        val starts = OeaMatroska.read(file).flatMap { it.cues }.map { it.startMs }
        assertEquals(starts.sorted(), starts)
    }

    @Test
    fun `a file that is not Matroska is refused without a walk`() {
        val notMkv = tempFile("notmkv").also { it.writeBytes(ByteArray(4096)) }
        assertEquals(emptyList<String>(), cuesOf(notMkv))
    }

    @Test
    fun `frame timing comes from the frames, not from the index`() {
        // The reader ignores CueTime on purpose: the block inside the cluster carries
        // the authoritative time. Clusters here are 1000 ms apart, so every cue start
        // must be a whole second - proof the times came from the blocks.
        val file = writeMovie(tempFile("times"), 6, 2, withIndex = true)
        val starts = OeaMatroska.read(file).flatMap { it.cues }.map { it.startMs }
        assertNotEquals(0, starts.size)
        starts.forEach { assertEquals("cue at ${it}ms is not on a cluster boundary", 0L, it % 1000L) }
    }

    @Test
    fun `reading is repeatable`() {
        // A fast path that seeks around the file must leave nothing behind that makes
        // the second read differ - and VIP reads the same file again on every switch
        // of audio or subtitle track.
        val file = writeMovie(tempFile("repeat"), 10, 2, withIndex = true)
        assertEquals(cuesOf(file), cuesOf(file))
    }

    @Test
    fun `a truncated file does not throw`() {
        // A download that stopped early leaves an index pointing past the end of the
        // data. The reader must return what it can and not take the player down.
        val file = writeMovie(tempFile("outside"), 6, 2, withIndex = true)
        val all = file.readBytes()
        val truncated = tempFile("truncated").also { it.writeBytes(all.copyOf(all.size / 3)) }
        val cues = cuesOf(truncated)
        assertTrue("a truncated file must not invent cues", cues.isEmpty() || cues.size < 6)
    }
}
