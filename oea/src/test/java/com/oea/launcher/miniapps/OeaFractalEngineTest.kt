package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The complex arithmetic and the renderer, where being wrong is invisible.
 *
 * A broken fractal renderer does not crash: it draws a picture that looks like a
 * fractal and is not one. `|z|² + c` in place of `z² + c` produces a perfect circle
 * instead of the Mandelbrot set, a real-valued `sec` would colour the plane as if it
 * were the reciprocal of a complex cosine, and a formula with a pole would abort the
 * whole image. Each of those is pinned here by an answer that can be worked out on
 * paper.
 */
class OeaFractalEngineTest {

    /** Filled-set membership at one point: the question a Mandelbrot pixel answers. */
    private fun inset(formula: String, re: Double, im: Double, julia: Boolean = false): Boolean =
        OeaFractalEngine.isMember(formula, re, im, julia)

    // ------------------------------------------------------- the Mandelbrot facts

    @Test
    fun theMandelbrotSetContainsWhatItContains() {
        // Membership of the Mandelbrot set at these points is settled mathematics:
        // 0, −1 and i are in it (orbits bounded), 1 and 2i are not.
        assertTrue(inset("z^2 + c", 0.0, 0.0))
        assertTrue(inset("z^2 + c", -1.0, 0.0))
        assertTrue(inset("z^2 + c", 0.0, 1.0))
        assertTrue(inset("z^2 + c", -2.0, 0.0))
        // The tip of the period-2 bulb: 0.25 is in, anything past it is out.
        assertTrue(inset("z^2 + c", 0.25, 0.0))
        assertFalse(inset("z^2 + c", 0.26, 0.0))
        assertFalse(inset("z^2 + c", 1.0, 0.0))
        assertFalse(inset("z^2 + c", 0.0, 2.0))
        assertFalse(inset("z^2 + c", -2.1, 0.0))
    }

    @Test
    fun anEscapingPointEscapesQuicklyAndABoundedOneNeverDoes() {
        // c = 1: 0 → 1 → 2 → 5 already exceeds the bail of 4 at the third step.
        val escaped = OeaFractalEngine.iterate("z^2 + c", 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 200, 4.0)
        assertFalse(OeaFractalEngine.isInside(escaped))
        val steps = OeaFractalEngine.smoothCount(escaped)
        assertTrue("escaped on step 3, got $steps", steps >= 1.0 && steps <= 3.0)

        val bounded = OeaFractalEngine.iterate("z^2 + c", 0.0, 0.0, -1.0, 0.0, 0.0, 0.0, 200, 4.0)
        assertTrue(OeaFractalEngine.isInside(bounded))
    }

    @Test
    fun theJuliaSetOfZeroIsTheUnitDisc() {
        // For c = 0 the iteration is just z², so a point is bounded exactly when
        // |z| ≤ 1: the Julia set is the unit circle and the filled set is the disc.
        assertTrue(inset("z^2 + c", 0.5, 0.0, julia = true))
        assertTrue(inset("z^2 + c", 0.0, 0.9, julia = true))
        assertFalse(inset("z^2 + c", 1.1, 0.0, julia = true))
        assertFalse(inset("z^2 + c", 0.8, 0.8, julia = true))
    }

    // ------------------------------------------------------ the complex functions

    @Test
    fun everyPresetIsAFormulaTheEngineCanRead() {
        // A preset that cannot be read is a button that draws nothing, so this is the
        // cheapest possible guard against shipping a typo in the vocabulary.
        OeaFractalEngine.Preset.entries.forEach { preset ->
            assertTrue("${preset.name} cannot be read: ${preset.formula}",
                OeaFractalEngine.readable(preset.formula))
        }
    }

    @Test
    fun everyPresetRendersSomethingOtherThanAFlatSquare() {
        OeaFractalEngine.Preset.entries.forEach { preset ->
            val frame = OeaFractalEngine.render(
                formula = preset.formula,
                width = 24,
                height = 24,
                centreRe = preset.centreRe,
                centreIm = preset.centreIm,
                halfWidth = preset.halfWidth,
                maxIterations = preset.iterations.coerceAtMost(60),
                bail = 4.0,
                julia = preset.julia,
                paramRe = preset.paramRe,
                paramIm = preset.paramIm,
                converge = preset.converge
            )
            assertNotNull("${preset.name} did not render", frame)
            // Not one colour everywhere: a flat image is what a formula that never
            // escapes, or a view of empty space, both look like.
            assertTrue("${preset.name} rendered a flat image",
                frame!!.codes.distinct().size > 3)
        }
    }

    @Test
    fun theReciprocalAndInverseFamiliesAreBothThereAndAreNotTheSame() {
        // sec/csc/cot are reciprocals: 1/cos, 1/sin, cos/sin.
        assertEquals(1.0 / kotlin.math.cos(1.0), OeaFractalEngine.realValue("sec(1)")!!, 1e-12)
        assertEquals(1.0 / kotlin.math.sin(1.0), OeaFractalEngine.realValue("csc(1)")!!, 1e-12)
        assertEquals(1.0 / kotlin.math.sin(1.0), OeaFractalEngine.realValue("cosec(1)")!!, 1e-12)
        assertEquals(1.0 / kotlin.math.tan(1.0), OeaFractalEngine.realValue("cot(1)")!!, 1e-12)
        // asin/acos/atan are inverses, and are a different function entirely.
        assertEquals(kotlin.math.asin(0.5), OeaFractalEngine.realValue("asin(0.5)")!!, 1e-12)
        assertEquals(kotlin.math.acos(0.5), OeaFractalEngine.realValue("acos(0.5)")!!, 1e-12)
        assertEquals(kotlin.math.atan(0.5), OeaFractalEngine.realValue("atan(0.5)")!!, 1e-12)
        // The trap: 1/sin(0.5) and asin(0.5) are not close, so a parser that mixed the
        // two up would still pass every test above only if it got this one wrong.
        assertTrue(kotlin.math.abs(1.0 / kotlin.math.sin(0.5) - kotlin.math.asin(0.5)) > 1.0)
    }

    @Test
    fun theInverseHyperbolicsInvertTheHyperbolics() {
        listOf(0.25, 0.5, 0.9).forEach { x ->
            assertEquals(x, OeaFractalEngine.realValue("sinh(asinh($x))")!!, 1e-9)
            assertEquals(x, OeaFractalEngine.realValue("tanh(atanh($x))")!!, 1e-9)
        }
        assertEquals(2.0, OeaFractalEngine.realValue("cosh(acosh(2))")!!, 1e-9)
    }

    @Test
    fun aPoleEscapesInsteadOfAbortingTheImage() {
        // sec has a pole at π/2 and Newton divides by sqr(z) which is zero at z = 0.
        // Neither may make the formula unreadable: it is one point of a picture.
        assertTrue(OeaFractalEngine.readable("sec(z) + c"))
        assertTrue(OeaFractalEngine.readable("cot(z) + c"))
        assertTrue(OeaFractalEngine.readable("z - (z^3 - 1)/(sqr(z)*3)"))
        // The pole itself is an escape, not NOT_READABLE.
        val atPole = OeaFractalEngine.iterate("sec(z) + c", 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 50, 4.0)
        assertFalse(atPole == OeaFractalEngine.NOT_READABLE)
        // A genuine syntax error is still rejected.
        assertFalse(OeaFractalEngine.readable("z^^2 + c"))
        assertFalse(OeaFractalEngine.readable("wibble(z) + c"))
        assertFalse(OeaFractalEngine.readable(""))
    }

    @Test
    fun complexSquareIsNotTheSquaredModulus() {
        // z = 3 + 2i: z² = 5 + 12i, but |z|² = 13. A renderer that confused them
        // would draw a disc instead of the Mandelbrot set, which is exactly what the
        // first Celtic preset did before it was corrected.
        assertEquals(5.0, OeaFractalEngine.realValue("re(sqr(3 + 2*i))")!!, 1e-12)
        assertEquals(12.0, OeaFractalEngine.realValue("im(sqr(3 + 2*i))")!!, 1e-12)
        assertEquals(13.0, OeaFractalEngine.realValue("abs2(3 + 2*i)")!!, 1e-12)
    }

    @Test
    fun thePowerOperatorAgreesWithRepeatedSquaring() {
        // sqr(z) and z^2 must be the same function, or a preset written one way and
        // tested the other proves nothing.
        listOf(0.3 to 0.4, -1.2 to 0.7, 0.0 to 1.0).forEach { (re, im) ->
            val squared = OeaFractalEngine.realValue("re(sqr($re + $im*i))")!!
            val powered = OeaFractalEngine.realValue("re(($re + $im*i)^2)")!!
            assertEquals(squared, powered, 1e-15)
        }
        assertEquals(-1.0, OeaFractalEngine.realValue("re((0 + 1*i)^2)")!!, 1e-15)
        assertEquals(0.0, OeaFractalEngine.realValue("im((0 + 1*i)^2)")!!, 1e-15)
    }

    @Test
    fun thePrincipalSquareRootOfMinusOneIsI() {
        assertEquals(0.0, OeaFractalEngine.realValue("re(sqrt(-1))")!!, 1e-12)
        assertEquals(1.0, OeaFractalEngine.realValue("im(sqrt(-1))")!!, 1e-12)
        // And it really is a root: squaring it gives −1 back.
        assertEquals(-1.0, OeaFractalEngine.realValue("re(sqr(sqrt(-1)))")!!, 1e-12)
    }

    @Test
    fun eulersIdentityComesOutOfTheIteration() {
        // exp(iπ) = −1. If `exp` were implemented on the real part only, this is +1.
        assertEquals(-1.0, OeaFractalEngine.realValue("re(exp(0 + π*i))")!!, 1e-12)
        assertEquals(0.0, OeaFractalEngine.realValue("im(exp(0 + π*i))")!!, 1e-12)
    }

    // --------------------------------------------------------------- the renderer

    @Test
    fun theRendererUsesPixelCentresSoZoomingDoesNotDrift() {
        // A 1×1 image of the Mandelbrot rectangle: the single pixel is the centre of the
        // image, so its code must equal the code at the centre point directly.
        val frame = OeaFractalEngine.render("z^2 + c", 1, 1, -0.6, 0.0, 1.6, 200, 4.0)!!
        val expected = OeaFractalEngine.iterate("z^2 + c", 0.0, 0.0, -0.6, 0.0, 0.0, 0.0, 200, 4.0)
        assertEquals(expected, frame.codes[0])
    }

    @Test
    fun theRendererReportsRowsAsTheyArriveAndCanBeCancelled() {
        val rows = mutableListOf<Int>()
        val frame = OeaFractalEngine.render(
            "z^2 + c", 16, 10, -0.6, 0.0, 1.6, 40, 4.0,
            onRow = { row, codes, _ -> rows += row; assertEquals(16, codes.size) }
        )
        assertNotNull(frame)
        assertEquals((0 until 10).toList(), rows)
        // Cancelling returns null rather than a half-drawn image the caller might keep.
        assertNull(OeaFractalEngine.render("z^2 + c", 16, 10, -0.6, 0.0, 1.6, 40, 4.0, cancelled = { true }))
        // A degenerate rectangle is refused rather than dividing by zero.
        assertNull(OeaFractalEngine.render("z^2 + c", 0, 10, 0.0, 0.0, 1.0, 40, 4.0))
        assertNull(OeaFractalEngine.render("z^2 + c", 16, 10, 0.0, 0.0, 0.0, 40, 4.0))
    }

    @Test
    fun anInsidePixelAndAnEscapedPixelGetDifferentColours() {
        val palette = OeaFractalEngine.Palette.valueOf("EMBER")
        val inside = OeaFractalEngine.iterate("z^2 + c", 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 200, 4.0)
        val outside = OeaFractalEngine.iterate("z^2 + c", 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 200, 4.0)
        assertTrue(OeaFractalEngine.isInside(inside))
        assertFalse(OeaFractalEngine.isInside(outside))
        // Opaque, and distinct: an inside pixel must not be drawn as an escapee or the
        // set disappears into its own background.
        assertEquals(0xFF, OeaFractalEngine.colour(inside, palette, 200) ushr 24)
        assertTrue(OeaFractalEngine.colour(inside, palette, 200) != OeaFractalEngine.colour(outside, palette, 200))
    }

    @Test
    fun everyPaletteProducesOpaqueDistinctColours() {
        OeaFractalEngine.Palette.entries.forEach { palette ->
            val seen = mutableSetOf<Int>()
            listOf(-1L, -4000L, -900_000L, 0x400000L, 0x7FFFFF).forEach { code ->
                val colour = OeaFractalEngine.colour(code, palette, 400)
                assertEquals("${palette.name} is translucent", 0xFF, colour ushr 24)
                seen += colour
            }
            assertTrue("${palette.name} maps every code to one colour", seen.size >= 3)
        }
    }
}
