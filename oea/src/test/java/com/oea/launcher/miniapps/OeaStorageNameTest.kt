package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rule that decides whether a typed name is allowed to become a file.
 *
 * Everything else in [OeaStorage] needs a real provider and a live `ContentResolver`,
 * so it cannot be exercised here. This can, and it is the part where being wrong is
 * not a bug but a way to write outside the folder the user granted: a provider that
 * accepted `../../dcim/x` would put a file wherever that resolved to, and providers
 * disagree about whether they accept it.
 */
class OeaStorageNameTest {

    @Test
    fun anOrdinaryNameIsFine() {
        assertEquals("Holiday", OeaStorage.safeName("Holiday"))
        assertEquals("report 2026.pdf", OeaStorage.safeName("  report 2026.pdf  "))
        assertEquals("a.b.c", OeaStorage.safeName("a.b.c"))
        assertEquals("naïve", OeaStorage.safeName("naïve"))
    }

    @Test
    fun aNameThatClimbsOutIsRefused() {
        // The traversal names. A provider may or may not resolve them, and the app
        // must not be the thing that passes them along.
        assertNull(OeaStorage.safeName("../outside"))
        assertNull(OeaStorage.safeName("..\\outside"))
        assertNull(OeaStorage.safeName("a/b"))
        assertNull(OeaStorage.safeName("a\\b"))
        assertNull(OeaStorage.safeName("/etc/passwd"))
    }

    @Test
    fun theDirectoryItselfIsNotAName() {
        assertNull(OeaStorage.safeName(".."))
        assertNull(OeaStorage.safeName("."))
        assertNull(OeaStorage.safeName("..."))
    }

    @Test
    fun aBlankNameIsRefused() {
        assertNull(OeaStorage.safeName(""))
        assertNull(OeaStorage.safeName("   "))
        assertNull(OeaStorage.safeName("\t\n "))
    }

    @Test
    fun aNulByteIsRefused() {
        assertNull(OeaStorage.safeName("name\u0000"))
        assertNull(OeaStorage.safeName("\u0000"))
    }

    @Test
    fun anAbsurdlyLongNameIsRefused() {
        // 255 is the limit on most filesystems; a longer name is a provider error at
        // best and a truncated name at worst.
        assertEquals(255, OeaStorage.safeName("a".repeat(255))?.length)
        assertNull(OeaStorage.safeName("a".repeat(256)))
    }

    @Test
    fun leadingAndTrailingSpaceIsTrimmedRatherThanRefused() {
        // Typing " Photos " is what a person does; refusing it would be a puzzle.
        assertEquals("Photos", OeaStorage.safeName(" Photos "))
    }

    @Test
    fun theResultNeverCarriesAPathSeparator() {
        val attempts = listOf("a/b", "a\\b", "../x", "x/../y", "..", ".", "", "  ", "ok")
        attempts.forEach { raw ->
            val name = OeaStorage.safeName(raw)
            if (name != null) {
                assertTrue("separator survived in: $raw", !name.contains('/') && !name.contains('\\'))
                assertTrue("nothing survived in: $raw", name.isNotBlank())
                assertNotNull(name)
            }
        }
    }
}
