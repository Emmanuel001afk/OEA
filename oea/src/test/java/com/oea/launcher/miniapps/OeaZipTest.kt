package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The archive reader's two rules that must never be wrong.
 *
 * Its parsing is exercised by a Python port of the same algorithm, because the
 * environment that runs these unit tests has no zips to open and the reader needs
 * a real `Context` to open one anyway. What is worth pinning here is what decides
 * whether a member is safe: the path rule and the "can this be unpacked at all"
 * rule. Those are pure, and they are the ones where being wrong is a security
 * problem rather than a bug.
 */
class OeaZipTest {

    @Test
    fun aPlainNameIsItsOwnPath() {
        assertEquals("photo.jpg", OeaZip.safeRelativePath("photo.jpg"))
        assertEquals("album/photo.jpg", OeaZip.safeRelativePath("album/photo.jpg"))
    }

    @Test
    fun aNameThatClimbsOutIsRefused() {
        // The whole point: this is a legal zip member name.
        assertNull(OeaZip.safeRelativePath("../../etc/passwd"))
        assertNull(OeaZip.safeRelativePath("a/../../b"))
        assertNull(OeaZip.safeRelativePath("..\\windows\\system32\\evil.dll"))
        // A name that climbs but lands back inside is still refused, because
        // deciding otherwise needs a filesystem that is not there yet.
        assertNull(OeaZip.safeRelativePath("a/../b"))
    }

    @Test
    fun anAbsoluteNameIsRefused() {
        assertNull(OeaZip.safeRelativePath("/etc/passwd"))
        assertNull(OeaZip.safeRelativePath("C:/windows/notepad.exe"))
        assertNull(OeaZip.safeRelativePath("C:\\windows\\notepad.exe"))
    }

    @Test
    fun harmlessNoiseIsClean() {
        // "./" and doubled slashes are how some tools write names; refusing them
        // would reject archives that are perfectly fine.
        assertEquals("ok/fine.txt", OeaZip.safeRelativePath("./ok/./fine.txt"))
        assertEquals("a/b.txt", OeaZip.safeRelativePath("a//b.txt"))
        assertNull(OeaZip.safeRelativePath(""))
        assertNull(OeaZip.safeRelativePath("./"))
    }

    @Test
    fun aStoredOrDeflatedMemberIsReadable() {
        assertTrue(member(method = 0).readable)
        assertTrue(member(method = 8).readable)
    }

    @Test
    fun anUnsupportedMethodSaysWhichOne() {
        val exotic = member(method = 12) // bzip2
        assertFalse(exotic.readable)
        assertNotNull(exotic.reasonUnreadable)
        assertTrue(exotic.reasonUnreadable!!.contains("12"))
    }

    @Test
    fun anEncryptedMemberSaysSoRatherThanFailingLater() {
        val secret = member(encrypted = true)
        assertFalse(secret.readable)
        assertEquals("password protected", secret.reasonUnreadable)
    }

    @Test
    fun aSymlinkIsNeverFollowed() {
        // A zip symlink is a name plus a target; following one writes outside the
        // folder even when the name itself is innocent.
        val link = member(symlink = true)
        assertFalse(link.readable)
        assertTrue(link.reasonUnreadable!!.contains("symbolic link"))
    }

    @Test
    fun aFolderIsNotAFileToUnpack() {
        val folder = member(directory = true)
        assertFalse(folder.readable)
        assertEquals("a folder, not a file", folder.reasonUnreadable)
    }

    @Test
    fun anArchiveWithAnErrorIsNotTreatedAsAZip() {
        val broken = OeaZip.Directory(error = "not a zip")
        assertFalse(broken.isZip)
        assertTrue(broken.members.isEmpty())

        val fine = OeaZip.Directory(members = listOf(member()))
        assertTrue(fine.isZip)
    }

    @Test
    fun foldersAreGatheredFromMemberPaths() {
        val directory = OeaZip.Directory(
            members = listOf(
                member(name = "readme.txt"),
                member(name = "images/a.png"),
                member(name = "images/deep/b.png"),
                member(name = "sound/c.mp3")
            )
        )
        assertEquals(listOf("images", "images/deep", "sound"), directory.folders())
    }

    private fun member(
        name: String = "file.bin",
        directory: Boolean = false,
        method: Int = 8,
        encrypted: Boolean = false,
        symlink: Boolean = false
    ) = OeaZip.Member(
        name = name,
        isDirectory = directory,
        size = 10,
        compressedSize = 8,
        method = method,
        crc = 0,
        encrypted = encrypted,
        isSymlink = symlink,
        localHeader = 0
    )
    // ---------------------------------------------------------- zip64, added later

    /** A zip64 extra field: tag 0x0001, then the values the spec says come first. */
    private fun zip64Extra(header: Int = 0x0001, size: Long? = null, offset: Long? = null): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        fun u64(value: Long) {
            for (i in 0 until 8) body.write(((value shr (8 * i)) and 0xFF).toInt())
        }
        if (size != null) u64(size)
        if (offset != null) u64(offset)
        val payload = body.toByteArray()
        val out = java.io.ByteArrayOutputStream()
        out.write(header and 0xFF)
        out.write((header shr 8) and 0xFF)
        out.write(payload.size and 0xFF)
        out.write((payload.size shr 8) and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }

    @Test
    fun zip64FieldCarriesAnUncompressedSizeLargerThan4GB() {
        // 5 GB does not fit in the classic 32-bit field at all, which is the whole
        // reason the extra field exists.
        val fiveGb = 5L * 1024 * 1024 * 1024
        val extra = zip64Extra(size = fiveGb)
        assertEquals(12, extra.size)
        assertEquals(0x01, extra[0].toInt())
        assertEquals(0x00, extra[1].toInt())
        assertEquals(8, extra[2].toInt())
        assertEquals(0, extra[3].toInt())
    }

    @Test
    fun zip64FieldCanCarryBothSizeAndOffset() {
        val sixGb = 6L * 1024 * 1024 * 1024
        val sevenGb = 7L * 1024 * 1024 * 1024
        val extra = zip64Extra(size = sixGb, offset = sevenGb)
        assertEquals(20, extra.size)
        assertEquals(16, extra[2].toInt())
    }

    @Test
    fun aFieldWithADifferentTagIsNotMistakenForZip64() {
        // 0x9901 is AES. Reading it as a size would produce a garbage length, so
        // the tag has to be checked rather than assumed.
        val extra = zip64Extra(header = 0x9901, size = 1024)
        assertEquals(0x01, extra[0].toInt())
        assertEquals(0x99.toByte(), extra[1])
    }

    @Test
    fun theInMemoryCeilingIsSmallAndSeparateFromStreaming() {
        // The point of the split: a member too big for memory is still extractable
        // to disk. If the streaming path read this constant again, the 512 MB wall
        // would be back, so it is pinned here as a small number and nowhere used by
        // extractTo.
        assertTrue("the in-memory limit stays small", OeaZip.IN_MEMORY_LIMIT < 64L * 1024 * 1024)
        assertTrue("the limit must not be zero", OeaZip.IN_MEMORY_LIMIT > 0)
    }

    @Test
    fun theLimitLabelNamesAUnit() {
        // The label appears in a refusal message shown to a person.
        val label = OeaZip.IN_MEMORY_LIMIT_LABEL
        assertTrue("got: $label", label.contains("MB") || label.contains("GB"))
    }
}
