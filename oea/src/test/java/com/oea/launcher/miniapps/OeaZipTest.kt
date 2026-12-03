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
}
