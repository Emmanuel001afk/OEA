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

            listOf("../outside", "a/../../outside", "/absolute", ".", "").forEach { hostile ->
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
