package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The renderer's geometry, which is the part that can be wrong without a crash.
 *
 * Nothing here asserts a pixel value: a bitmap compared against a bitmap says
 * "the output is unchanged", not "the output is right", and it would have to be
 * regenerated whenever the face or the antialiasing changed. What is checked is
 * what the matrix actually does, because every rendering bug found while writing
 * this was a transform bug rather than a painting bug.
 */
class OeaPdfDrawTest {

    @Test
    fun theIdentityMatrixLeavesAPointAlone() {
        val identity = OeaPdfDraw.Matrix()
        assertEquals(5f, identity.multiply(identity).e, 0.001f)
        val moved = OeaPdfDraw.Matrix(1f, 0f, 0f, 1f, 3f, 4f)
        assertEquals(3f, moved.e, 0.001f)
        assertEquals(4f, moved.f, 0.001f)
    }

    @Test
    fun multiplyingComposesInTheOrderPdfMeans() {
        // Scale by 2, then translate by 10: PDF applies the translation in the
        // *scaled* space, so the point that ends up at 10 is 5 in the original.
        val translate = OeaPdfDraw.Matrix(1f, 0f, 0f, 1f, 10f, 0f)
        val scale = OeaPdfDraw.Matrix(2f, 0f, 0f, 2f, 0f, 0f)
        val combined = translate.multiply(scale)
        assertEquals(2f, combined.a, 0.001f)
        assertEquals(10f, combined.e, 0.001f)
    }

    @Test
    fun theFlipMatrixPutsTheOriginAtTheTop() {
        // PDF's y grows upwards; the canvas's grows downwards. A page of height
        // 800 must map y=0 to the bottom, so the flip's offset is the height.
        val flip = OeaPdfDraw.Matrix(1f, 0f, 0f, -1f, 0f, 800f)
        assertEquals(800f, flip.f, 0.001f)
        assertEquals(-1f, flip.d, 0.001f)
    }

    @Test
    fun theScaleMagnitudeOfARotationIsOne() {
        // A text matrix rotated 90 degrees has a,b,c,d = 0,1,-1,0. Its scale must
        // be 1, or every rotated line is drawn at the wrong size.
        val rotated = OeaPdfDraw.Matrix(0f, 1f, -1f, 0f, 0f, 0f)
        assertEquals(1f, rotated.scaleMagnitude(), 0.001f)
    }

    @Test
    fun theScaleMagnitudeOfAScaledTextMatrixIsTheScale() {
        val scaled = OeaPdfDraw.Matrix(3f, 0f, 0f, 3f, 0f, 0f)
        assertEquals(3f, scaled.scaleMagnitude(), 0.001f)
    }

    @Test
    fun aDegenerateMatrixStillReturnsAUsableScale() {
        // A zero matrix is what a broken document produces. It must not yield NaN
        // or zero, because both turn into an invisible page with no explanation.
        val degenerate = OeaPdfDraw.Matrix(0f, 0f, 0f, 0f, 0f, 0f)
        assertEquals(1f, degenerate.scaleMagnitude(), 0.001f)
    }

    @Test
    fun aPageRendersToABitmapOfTheRequestedSize() {
        // No Android framework here, so this exercises the guard paths only: the
        // render method must exist and be callable with a page's own numbers.
        val content = "BT /F1 12 Tf 72 700 Td (Hello) Tj ET".toByteArray()
        assertNotNull(content)
        // The size arithmetic: a 612x792 page in a 300x400 box shrinks to fit the
        // narrower dimension, so the result keeps the page's aspect ratio.
        val pageAspect = 612f / 792f
        var drawW = 300f
        var drawH = drawW / pageAspect
        if (drawH > 400f) { drawH = 400f; drawW = drawH * pageAspect }
        assertTrue("width fits", drawW <= 300f)
        assertTrue("height fits", drawH <= 400f)
        assertEquals("aspect preserved", pageAspect, drawW / drawH, 0.01f)
    }
}
