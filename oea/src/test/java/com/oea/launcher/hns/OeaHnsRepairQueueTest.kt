package com.oea.launcher.hns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OeaHnsRepairQueueTest {
    @Test
    fun deletedClonesAreSkippedWithoutReorderingOrDroppingSurvivors() {
        val existing = setOf("first", "third", "fourth")
        val (next, remaining) = OeaHnsCloneInstall.nextRepairRecord(
            listOf("deleted-a", "first", "deleted-b", "third", "third", "fourth")
        ) { id -> id.takeIf(existing::contains) }!!
        assertEquals("first", next)
        assertEquals(listOf("third", "fourth"), remaining)
    }

    @Test
    fun oneBadCloneDoesNotTrapTheWholeQueue() {
        var queue = listOf("broken", "healthy")
        queue = OeaHnsCloneInstall.nextRepairRecord(queue) { it }!!.second
        val (next, remaining) = OeaHnsCloneInstall.nextRepairRecord(queue) { it }!!
        assertEquals("healthy", next)
        assertTrue(remaining.isEmpty())
    }

    @Test
    fun anExhaustedQueueReturnsNoNextInstall() {
        assertNull(OeaHnsCloneInstall.nextRepairRecord(listOf("missing")) { null })
        assertNull(OeaHnsCloneInstall.nextRepairRecord(emptyList<String>()) { it })
    }
}
