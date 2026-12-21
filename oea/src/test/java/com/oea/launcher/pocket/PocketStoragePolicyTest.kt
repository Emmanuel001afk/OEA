package com.oea.launcher.pocket

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketStoragePolicyTest {
    @Test
    fun databaseListExcludesEverySqliteSidecar() {
        assertTrue(PocketStoragePolicy.isDatabaseMainFile("session.db"))
        assertTrue(PocketStoragePolicy.isDatabaseMainFile("walnut"))
        assertFalse(PocketStoragePolicy.isDatabaseMainFile("session.db-journal"))
        assertFalse(PocketStoragePolicy.isDatabaseMainFile("session.db-wal"))
        assertFalse(PocketStoragePolicy.isDatabaseMainFile("session.db-shm"))
    }

    @Test
    fun childAllowsNestedFilesButRejectsTraversalAndSymlinkEscapes() {
        val base = Files.createTempDirectory("pocket-storage-").toFile()
        try {
            val root = File(base, "instance")
            val nested = PocketStoragePolicy.child(root, "auth/session.token")
            assertTrue(nested.path.startsWith(root.canonicalPath + File.separator))

            listOf("../outside", "a/../../outside", ".", "").forEach { hostile ->
                val rejected = runCatching { PocketStoragePolicy.child(root, hostile) }.isFailure
                assertTrue("expected rejection for '$hostile'", rejected)
            }

            // Absolute names are honoured the way a Pocket can honour them:
            // inside the root as they are, outside re-based onto the root —
            // never rejected, because real apps (Jumia, Gemini, SAI, Device
            // Info) pass them and a rejection kills the session.
            val inside = File(root, "databases/owned.db").apply { parentFile?.mkdirs() }
            assertEquals(
                inside.canonicalPath,
                PocketStoragePolicy.child(root, inside.absolutePath).path
            )
            val rebased = PocketStoragePolicy.child(root, "/data/data/com.example/databases/orders.db")
            assertTrue(rebased.path.startsWith(root.canonicalPath + File.separator))
            assertEquals("orders.db", rebased.name)
            // An absolute path whose final segment normalizes away leaves no
            // file name to re-base — still rejected, still inside the root.
            listOf("/..", "/").forEach { hostile ->
                val rejected = runCatching { PocketStoragePolicy.child(root, hostile) }.isFailure
                assertTrue("expected rejection for '$hostile'", rejected)
            }

            val outside = File(base, "outside").apply { mkdirs() }
            val link = File(root, "linked")
            val linked = runCatching {
                java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath())
            }.isSuccess
            if (linked) {
                assertTrue(runCatching { PocketStoragePolicy.child(root, "linked/token") }.isFailure)
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun filePreferencesKeepDirectoryIdentityAndDropOnlyXmlSuffix() {
        val data = File(Files.createTempDirectory("pocket-prefs-").toFile(), "data")
        try {
            val first = File(data, "shared_prefs/session.xml")
            val second = File(data, "backup/session.xml")
            val a = PocketStoragePolicy.preferenceKey(data, first)
            val b = PocketStoragePolicy.preferenceKey(data, second)
            assertEquals("shared_prefs/session", a)
            assertEquals("backup/session", b)
            assertTrue(a != b)
        } finally {
            data.parentFile?.deleteRecursively()
        }
    }
}
