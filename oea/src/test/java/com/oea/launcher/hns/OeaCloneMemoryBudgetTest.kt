package com.oea.launcher.hns

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the clone builder against the failure AEM Store hit: a resources.arsc
 * large enough that ARSCLib's graph filled the whole 128 MiB process heap, and
 * the build died on a 56-byte allocation only after the phone was already out of
 * room. The budget has to refuse that request in a sentence, before the memory
 * is gone.
 */
class OeaCloneMemoryBudgetTest {

    @Test
    fun theBudgetIsAFractionOfTheProcessHeapNotTheWholeOfIt() {
        val plan = OeaCloneMemoryBudget.plan(128L * 1024L * 1024L)
        assertEquals(64L * 1024L * 1024L, plan.budgetBytes)
        assertEquals(16L * 1024L * 1024L, plan.maxRewriteBytes)
        // A largeHeap device plans against the heap it was actually given.
        val large = OeaCloneMemoryBudget.plan(512L * 1024L * 1024L)
        assertTrue(large.maxRewriteBytes > plan.maxRewriteBytes)
    }

    @Test
    fun anEntryThatCannotFitIsRefusedBeforeTheHeapIsGone() {
        val plan = OeaCloneMemoryBudget.plan(128L * 1024L * 1024L)
        val refused = OeaCloneMemoryBudget.refuseIfTooLarge(
            "AEM Store (base.apk)", 90L * 1024L * 1024L, plan
        )
        assertNotNull(refused)
        // The sentence a person reads must say what happened, that the original
        // app is safe, and that retrying is pointless -- the old message invited
        // "Try again" for a build that fails identically every time.
        assertTrue(refused!!.contains("AEM Store"))
        assertTrue(refused.contains("untouched"))
        assertTrue(refused.contains("fail the same way"))
    }

    @Test
    fun anEntryInsideTheBudgetIsNotRefused() {
        val plan = OeaCloneMemoryBudget.plan(128L * 1024L * 1024L)
        assertNull(OeaCloneMemoryBudget.refuseIfTooLarge("resources.arsc", 8L * 1024L * 1024L, plan))
        // Unknown size (a malformed ZIP) is not a size refusal; the reader's own
        // bounds check owns that case.
        assertNull(OeaCloneMemoryBudget.refuseIfTooLarge("resources.arsc", 0L, plan))
    }

    @Test
    fun aTinyHeapRefusesEverythingRatherThanPretendingItCanBuild() {
        val plan = OeaCloneMemoryBudget.plan(16L * 1024L * 1024L)
        assertTrue(plan.maxRewriteBytes < OeaCloneMemoryBudget.MIN_BUDGET_BYTES)
        assertNotNull(OeaCloneMemoryBudget.refuseIfTooLarge("resources.arsc", 8L * 1024L * 1024L, plan))
    }

    @Test
    fun theLargestEntryComesFromTheCentralDirectoryOnly() {
        val apk = Files.createTempFile("oea-budget", ".apk").toFile().apply { deleteOnExit() }
        ZipOutputStream(apk.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("small.txt").apply { time = 0L })
            zip.write(ByteArray(10))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("resources.arsc").apply { time = 0L })
            zip.write(ByteArray(5_000))
            zip.closeEntry()
        }
        assertEquals(5_000L, OeaCloneMemoryBudget.largestEntryBytes(apk))
        // A file that is not a ZIP must not throw at the caller.
        val broken = File(apk.parentFile, "not-a-zip.apk").apply {
            writeText("not a zip"); deleteOnExit()
        }
        assertEquals(0L, OeaCloneMemoryBudget.largestEntryBytes(broken))
    }

    @Test
    fun anOutOfMemoryStillReadsAsASentenceWithACause() {
        val plan = OeaCloneMemoryBudget.plan(128L * 1024L * 1024L)
        val said = OeaCloneMemoryBudget.explainOutOfMemory(OutOfMemoryError("Failed to allocate"), plan)
        assertTrue(said.contains("ran out of"))
        assertTrue(said.contains("fail the same way"))
        assertTrue(said.contains("nothing was installed"))
    }
}
