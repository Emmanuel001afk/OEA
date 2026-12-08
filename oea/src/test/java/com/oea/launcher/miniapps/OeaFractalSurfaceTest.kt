package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bounds a fractal flush is allowed to touch.
 *
 * This pins the crash from the diagnostics log: `Fractal · ArrayIndexOutOfBoundsException`
 * repeating at the same seconds as an escalated `Miniapp` fault. The cause was a render
 * that started at one size writing its rows into the buffer of a smaller one after a
 * resize — index 203,999 into an 88,400-element array in the case recorded.
 */
class OeaFractalSurfaceTest {

    // ------------------------------------------------------------ the real crash

    @Test fun aRenderFromABiggerSizeCannotWriteIntoASmallerOne() {
        // 340x600 rendered, then the view shrank to 340x260. The old render's last
        // flush asked for rows the new buffer does not have.
        val plan = OeaFractalSurface.plan(
            sourceWidth = 340, sourceRows = 600,
            targetWidth = 340, targetRows = 260,
            from = 0, to = 599
        )
        // Rows past the new picture are dropped rather than written out of bounds.
        assertNotNull(plan)
        assertEquals(0, plan!!.firstRow)
        assertEquals(259, plan.lastRow)
        assertEquals(260, plan.rows)
    }

    @Test fun theRecordedOverrunWouldHaveBeenCaught() {
        // The failing write: source row 599 at width 340 into a buffer of 88,400.
        val source = IntArray(340 * 600)
        val target = IntArray(340 * 260)
        val plan = OeaFractalSurface.plan(340, 600, 340, 260, from = 599, to = 599)
        // A single row beyond the picture has nowhere to go.
        assertNull(plan)
        // And if a wider plan had been built, the index check rejects it outright.
        val overrun = OeaFractalSurface.Plan(firstRow = 599, lastRow = 599, rows = 1, width = 340)
        assertFalse(OeaFractalSurface.indicesInRange(overrun, source.size, target.size))
    }

    @Test fun aWidthMismatchIsRefusedRatherThanClamped() {
        // Different shapes are different pictures. Clamping rows would draw stripes.
        assertNull(OeaFractalSurface.plan(340, 600, 600, 340, from = 0, to = 10))
    }

    @Test fun writingIntoABiggerBufferIsAllowed() {
        // Growing must still work, or the view would stop painting after a rotate.
        val plan = OeaFractalSurface.plan(340, 600, 340, 900, from = 0, to = 599)
        assertNotNull(plan)
        assertEquals(600, plan!!.rows)
        assertTrue(
            OeaFractalSurface.indicesInRange(plan, 340 * 600, 340 * 900)
        )
    }

    // ------------------------------------------------------------------ refusals

    @Test fun aZeroSizePictureIsRefused() {
        assertNull(OeaFractalSurface.plan(0, 0, 340, 600, 0, 10))
        assertNull(OeaFractalSurface.plan(340, 600, 0, 0, 0, 10))
    }

    @Test fun anInvertedRangeIsRefused() {
        assertNull(OeaFractalSurface.plan(340, 600, 340, 600, from = 10, to = 9))
    }

    @Test fun aNegativeStartIsRefused() {
        // A flush that begins below the picture belongs to a stale render.
        assertNull(OeaFractalSurface.plan(340, 600, 340, 600, from = -1, to = 5))
    }

    @Test fun aFlushWhollyAboveThePictureIsRefused() {
        assertNull(OeaFractalSurface.plan(340, 260, 340, 260, from = 300, to = 320))
    }

    @Test fun theLastRowIsInclusiveAndExact() {
        val plan = OeaFractalSurface.plan(10, 100, 10, 100, from = 98, to = 99)
        assertNotNull(plan)
        assertEquals(98, plan!!.firstRow)
        assertEquals(99, plan.lastRow)
        assertEquals(2, plan.rows)
    }

    // ------------------------------------------------------- index verification

    @Test fun aPlanInsideBothBuffersIsAccepted() {
        val plan = OeaFractalSurface.Plan(firstRow = 0, lastRow = 9, rows = 10, width = 10)
        assertTrue(OeaFractalSurface.indicesInRange(plan, 100, 100))
    }

    @Test fun aPlanPastTheSourceIsRejected() {
        val plan = OeaFractalSurface.Plan(firstRow = 0, lastRow = 9, rows = 10, width = 10)
        assertFalse(OeaFractalSurface.indicesInRange(plan, 50, 100))
    }

    @Test fun aPlanPastTheTargetIsRejected() {
        val plan = OeaFractalSurface.Plan(firstRow = 0, lastRow = 9, rows = 10, width = 10)
        assertFalse(OeaFractalSurface.indicesInRange(plan, 100, 50))
    }

    @Test fun anEmptyPlanIsRejected() {
        val empty = OeaFractalSurface.Plan(0, -1, 0, 10)
        assertFalse(OeaFractalSurface.indicesInRange(empty, 100, 100))
    }

    @Test fun theBoundaryCaseIsExactlyInside() {
        // Row 9 of 10 at width 10 ends at index 99, which is the last valid index.
        val plan = OeaFractalSurface.Plan(firstRow = 9, lastRow = 9, rows = 1, width = 10)
        assertTrue(OeaFractalSurface.indicesInRange(plan, 100, 100))
        // One element shorter and it is out.
        assertFalse(OeaFractalSurface.indicesInRange(plan, 99, 100))
    }

    // ----------------------------------------------------------------- recolour

    @Test fun aRecolourIsLimitedByTheSmallestBuffer() {
        assertEquals(50, OeaFractalSurface.recolourCount(sourceSize = 50, targetSize = 100, bitmapWidth = 10, bitmapHeight = 20))
        assertEquals(50, OeaFractalSurface.recolourCount(sourceSize = 100, targetSize = 50, bitmapWidth = 10, bitmapHeight = 20))
    }

    @Test fun aRecolourIsLimitedByTheLiveBitmapArea() {
        // Buffers larger than the picture: the bitmap is the truth.
        assertEquals(30, OeaFractalSurface.recolourCount(sourceSize = 100, targetSize = 100, bitmapWidth = 10, bitmapHeight = 3))
    }

    @Test fun aRecolourOfNothingIsZero() {
        assertEquals(0, OeaFractalSurface.recolourCount(0, 0, 10, 10))
        assertEquals(0, OeaFractalSurface.recolourCount(10, 10, 0, 10))
        assertEquals(0, OeaFractalSurface.recolourCount(10, 10, 10, 0))
    }

    @Test fun aHugeAreaCannotOverflowTheCount() {
        // 40,000 x 40,000 would overflow an Int multiply; the count must stay sane.
        val count = OeaFractalSurface.recolourCount(
            sourceSize = Int.MAX_VALUE,
            targetSize = Int.MAX_VALUE,
            bitmapWidth = 40_000,
            bitmapHeight = 40_000
        )
        assertTrue(count in 0..Int.MAX_VALUE)
    }
}
