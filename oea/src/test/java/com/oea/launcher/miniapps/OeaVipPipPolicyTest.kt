package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OeaVipPipPolicyTest {

    @Test
    fun unsupportedOrRefusedSystemPipFallsBackToOeaWindow() {
        var attempted = false
        assertTrue(
            shouldUseOeaVipPipFallback(platformPipAvailable = false) {
                attempted = true
                true
            }
        )
        assertFalse(attempted)

        assertTrue(shouldUseOeaVipPipFallback(platformPipAvailable = true) { false })
        assertTrue(shouldUseOeaVipPipFallback(platformPipAvailable = true) { error("OEM refusal") })
        assertFalse(shouldUseOeaVipPipFallback(platformPipAvailable = true) { true })
    }

    @Test
    fun nativeQueueActionsRespectBothEndsAndClampBadIndexes() {
        val off = OeaVipStore.Loop.OFF
        val all = OeaVipStore.Loop.ALL
        assertEquals(OeaVipPipQueueActions(false, false), oeaVipPipQueueActions(0, 0, off))
        assertEquals(OeaVipPipQueueActions(false, false), oeaVipPipQueueActions(0, 1, all))
        assertEquals(OeaVipPipQueueActions(false, true), oeaVipPipQueueActions(0, 3, off))
        assertEquals(OeaVipPipQueueActions(true, true), oeaVipPipQueueActions(1, 3, off))
        assertEquals(OeaVipPipQueueActions(true, false), oeaVipPipQueueActions(2, 3, off))
        assertEquals(
            OeaVipPipQueueActions(false, true),
            oeaVipPipQueueActions(0, 3, OeaVipStore.Loop.ONE)
        )
        assertEquals(OeaVipPipQueueActions(false, true), oeaVipPipQueueActions(-1, 3, off))
        assertEquals(OeaVipPipQueueActions(true, false), oeaVipPipQueueActions(99, 3, off))
        assertEquals(OeaVipPipQueueActions(true, true), oeaVipPipQueueActions(0, 3, all))
    }

    @Test
    fun overlayHandoffPreservesNearEndAndUnknownDurationPositions() {
        assertNull(oeaVipPipSeekTarget(0, 100_000))
        assertNull(oeaVipPipSeekTarget(-1, 100_000))
        assertEquals(99_000L, oeaVipPipSeekTarget(99_000, 100_000) ?: -1L)
        assertEquals(99_999L, oeaVipPipSeekTarget(120_000, 100_000) ?: -1L)
        assertEquals(120_000L, oeaVipPipSeekTarget(120_000, 0) ?: -1L)
        assertNull(oeaVipPipSeekTarget(10_000, 1))
    }

    @Test
    fun onlyAnExactPipHandoffResumesInsideTheLastFifteenSeconds() {
        assertEquals(99_000L, oeaVipResumeTarget(99_000, 100_000, exactHandoff = true) ?: -1L)
        assertNull(oeaVipResumeTarget(99_000, 100_000, exactHandoff = false))
        assertEquals(40_000L, oeaVipResumeTarget(40_000, 100_000, exactHandoff = false) ?: -1L)
        assertEquals(3_000L, oeaVipResumeTarget(3_000, 100_000, exactHandoff = true) ?: -1L)
    }

    @Test
    fun overlayCompletionMatchesVipRepeatAndAutoNextSettings() {
        assertEquals(1, oeaVipPipCompletionIndex(OeaVipStore.Loop.OFF, true, 0, 3) ?: -1)
        assertNull(oeaVipPipCompletionIndex(OeaVipStore.Loop.OFF, false, 0, 3))
        assertNull(oeaVipPipCompletionIndex(OeaVipStore.Loop.OFF, true, 2, 3))
        assertEquals(1, oeaVipPipCompletionIndex(OeaVipStore.Loop.ONE, false, 1, 3) ?: -1)
        assertEquals(0, oeaVipPipCompletionIndex(OeaVipStore.Loop.ALL, false, 2, 3) ?: -1)
        assertEquals(0, oeaVipPipCompletionIndex(OeaVipStore.Loop.ALL, false, 0, 1) ?: -1)
        assertNull(oeaVipPipCompletionIndex(OeaVipStore.Loop.ALL, false, 0, 0))
    }
}
