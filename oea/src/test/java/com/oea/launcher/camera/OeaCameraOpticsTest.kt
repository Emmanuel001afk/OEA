package com.oea.launcher.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The camera maths, which used to be guessed in the middle of a 1,300-line view.
 *
 * These are the numbers that were wrong before: the preview was drawn raw (no
 * rotation, stretched to the window), the crop ignored the requested shape, and
 * the Pro focus slider pushed the lens to infinity when the user asked for close.
 */
class OeaCameraOpticsTest {
    @Test fun outputShapeDoesNotDependOnSensorMounting() {
        assertEquals(3f / 4f, OeaCameraOptics.frameAspect(4f / 3f, true), 0.0001f)
        assertEquals(9f / 16f, OeaCameraOptics.frameAspect(16f / 9f, true), 0.0001f)
        assertEquals(4f / 3f, OeaCameraOptics.frameAspect(4f / 3f, false), 0.0001f)
        assertEquals(1f, OeaCameraOptics.frameAspect(1f, true), 0.0001f)
        assertEquals(0f, OeaCameraOptics.frameAspect(0f, true), 0.0001f)
    }


    @Test fun rearCameraIsTurnedAgainstTheDisplay() {
        // A typical phone: sensor mounted at 90°, portrait window.
        assertEquals(90, OeaCameraOptics.rotationDegrees(sensorOrientation = 90, deviceRotationDegrees = 0, frontFacing = false))
        // Landscape, turned the other way: the buffer needs no rotation at all.
        assertEquals(0, OeaCameraOptics.rotationDegrees(90, 90, frontFacing = false))
        assertEquals(270, OeaCameraOptics.rotationDegrees(90, 180, frontFacing = false))
        assertEquals(180, OeaCameraOptics.rotationDegrees(90, 270, frontFacing = false))
    }

    @Test fun frontCameraAddsInsteadOfSubtracting() {
        assertEquals(90, OeaCameraOptics.rotationDegrees(270, 180, frontFacing = true))
        assertEquals(0, OeaCameraOptics.rotationDegrees(270, 90, frontFacing = true))
    }

    @Test fun rotationIsAlwaysAQuarterTurn() {
        val all = listOf(0, 90, 180, 270)
        for (sensor in all) {
            for (device in all) {
                for (front in listOf(true, false)) {
                    val rotation = OeaCameraOptics.rotationDegrees(sensor, device, front)
                    assertTrue("$rotation is not a quarter turn", rotation % 90 == 0)
                    assertTrue("$rotation is out of range", rotation in 0..270)
                }
            }
        }
    }

    @Test fun exifTagMatchesTheRotationItDescribes() {
        // 6 = "turn 90° clockwise", 8 = "turn 270° clockwise", 3 = "turn 180°".
        assertEquals(6, OeaCameraOptics.exifOrientation(90, 0, frontFacing = false))
        assertEquals(8, OeaCameraOptics.exifOrientation(90, 180, frontFacing = false))
        assertEquals(3, OeaCameraOptics.exifOrientation(90, 270, frontFacing = false))
        assertEquals(1, OeaCameraOptics.exifOrientation(90, 90, frontFacing = false))
    }

    @Test fun aspectSizePrefersTheBiggestMatchingShape() {
        val sizes = listOf(
            640 to 480,
            1280 to 720,
            1920 to 1080,
            4032 to 3024,
            1600 to 1200
        )
        assertEquals(4032 to 3024, OeaCameraOptics.bestAspectSize(sizes, 4f / 3f))
        assertEquals(1920 to 1080, OeaCameraOptics.bestAspectSize(sizes, 16f / 9f))
        // A square request has no exact answer here, so the closest shape wins
        // (4:3), and among equally close shapes the largest is chosen.
        assertEquals(4032 to 3024, OeaCameraOptics.bestAspectSize(sizes, 1f))
    }

    @Test fun aspectSizeRespectsThePixelBudget() {
        val sizes = listOf(1920 to 1080, 3840 to 2160, 1280 to 720)
        // The budget is inclusive: a 1080p buffer exactly fits, 4K does not.
        assertEquals(1920 to 1080, OeaCameraOptics.bestAspectSize(sizes, 16f / 9f, maxPixels = 1920L * 1080L))
        assertEquals(1280 to 720, OeaCameraOptics.bestAspectSize(sizes, 16f / 9f, maxPixels = 1920L * 1080L - 1))
        // "Full" means "the biggest the budget allows", not "no picture".
        assertEquals(1920 to 1080, OeaCameraOptics.bestAspectSize(sizes, 0f, maxPixels = 1920L * 1080L))
        assertNull(OeaCameraOptics.bestAspectSize(emptyList(), 4f / 3f))
    }

    @Test fun coverScaleCropsInsteadOfStretching() {
        // A 16:9 buffer in a tall window must be scaled until its short side fills
        // the window's width — the window never gets a squashed picture.
        val scale = OeaCameraOptics.coverScale(
            viewWidth = 1080f,
            viewHeight = 1920f,
            bufferWidth = 1280f,
            bufferHeight = 720f,
            rotationDegrees = 90
        )
        // Rotated, the buffer is 720 wide by 1280 tall; width needs 1.5.
        assertEquals(1.5f, scale, 0.0001f)
    }

    @Test fun coverScaleHandlesMissingMeasurements() {
        assertEquals(1f, OeaCameraOptics.coverScale(0f, 0f, 1280f, 720f, 90))
        assertEquals(1f, OeaCameraOptics.coverScale(1080f, 1920f, 0f, 0f, 90))
    }

    @Test fun cropTakesTheWantedShapeFromTheMiddle() {
        // 4:3 sensor frame asked for 16:9: trim top and bottom, keep full width.
        val wide = OeaCameraOptics.cropRect(4000, 3000, 16f / 9f)
        assertArrayEquals(intArrayOf(0, 375, 4000, 2625), wide)

        // 4:3 frame asked for 1:1: trim the sides, keep full height.
        val square = OeaCameraOptics.cropRect(4000, 3000, 1f)
        assertArrayEquals(intArrayOf(500, 0, 3500, 3000), square)

        // Already the right shape: untouched.
        val same = OeaCameraOptics.cropRect(4000, 3000, 4f / 3f)
        assertArrayEquals(intArrayOf(0, 0, 4000, 3000), same)
    }

    @Test fun nearSquareStillGetsAnAccurateCrop() {
        val rect = OeaCameraOptics.cropRect(4000, 3980, 1f)
        assertEquals(3980, rect[2] - rect[0])
        assertEquals(3980, rect[3] - rect[1])
    }

    @Test fun portraitCropsHaveRequestedShapeAndStayCentered() {
        for (aspect in listOf(4f / 3f, 16f / 9f, 1f)) {
            val wanted = OeaCameraOptics.frameAspect(aspect, true)
            val rect = OeaCameraOptics.cropRect(3024, 4032, wanted)
            assertEquals(wanted, (rect[2] - rect[0]).toFloat() / (rect[3] - rect[1]), 0.001f)
            assertTrue(kotlin.math.abs(rect[0] - (3024 - rect[2])) <= 1)
            assertTrue(kotlin.math.abs(rect[1] - (4032 - rect[3])) <= 1)
        }
    }

    @Test fun cropNeverExceedsTheFrame() {
        val rect = OeaCameraOptics.cropRect(1000, 1000, 21f / 9f)
        assertTrue(rect[0] >= 0)
        assertTrue(rect[1] >= 0)
        assertTrue(rect[2] <= 1000)
        assertTrue(rect[3] <= 1000)
        assertTrue(rect[2] > rect[0])
        assertTrue(rect[3] > rect[1])
    }

    @Test fun focusSliderMeansCloserNotFurther() {
        val near = 10f // dioptres, i.e. 10 cm
        assertEquals(0f, OeaCameraOptics.focusDioptres(near, 0), 0.0001f)
        assertEquals(2.5f, OeaCameraOptics.focusDioptres(near, 25), 0.0001f)
        assertEquals(near, OeaCameraOptics.focusDioptres(near, 100), 0.0001f)
        // A lens that cannot focus manually must not be handed a fabricated value.
        assertEquals(0f, OeaCameraOptics.focusDioptres(0f, 100), 0.0001f)
    }

    @Test fun exifTagsBecomeTheRotationTheyDescribe() {
        assertEquals(0, OeaCameraOptics.rotationForOrientationTag(1))
        assertEquals(180, OeaCameraOptics.rotationForOrientationTag(3))
        assertEquals(90, OeaCameraOptics.rotationForOrientationTag(6))
        assertEquals(270, OeaCameraOptics.rotationForOrientationTag(8))
        // The transposed pair still needs a real rotation.
        assertEquals(90, OeaCameraOptics.rotationForOrientationTag(5))
        assertEquals(270, OeaCameraOptics.rotationForOrientationTag(7))
        assertTrue(OeaCameraOptics.orientationTagMirrors(2))
        assertTrue(OeaCameraOptics.orientationTagMirrors(7))
        assertFalse(OeaCameraOptics.orientationTagMirrors(6))
    }

    @Test fun croppingTurnsWithUprightPixels() {
        // A 4:3 sensor frame shown upright at 90 degrees is a 3:4 picture, so a
        // "4:3" request must crop the turned frame to 3:4 — not to 4:3, which
        // would slice the top and bottom off every portrait photo.
        assertEquals(3f / 4f, OeaCameraOptics.displayAspect(4f / 3f, 90), 0.0001f)
        assertEquals(3f / 4f, OeaCameraOptics.displayAspect(4f / 3f, 270), 0.0001f)
        assertEquals(4f / 3f, OeaCameraOptics.displayAspect(4f / 3f, 0), 0.0001f)
        assertEquals(4f / 3f, OeaCameraOptics.displayAspect(4f / 3f, 180), 0.0001f)
        // "Full" stays full whatever the rotation.
        assertEquals(0f, OeaCameraOptics.displayAspect(0f, 90), 0.0001f)
    }

    @Test fun aTurnedJpegThatAlreadyHasTheShapeNeedsNoPixelWork() {
        // This is the regression that made every portrait photograph ~5 MP: the
        // request was compared with the buffer's sideways shape, so a 4:3 sensor
        // frame could never answer a 3:4 portrait request and every still went
        // through a decode, a turn and a re-encode.
        assertTrue(OeaCameraOptics.bufferMatchesRequest(4f / 3f, 3f / 4f, 90))
        assertTrue(OeaCameraOptics.bufferMatchesRequest(16f / 9f, 9f / 16f, 270))
        // A square request is a real crop whatever the rotation.
        assertFalse(OeaCameraOptics.bufferMatchesRequest(4f / 3f, 1f, 90))
        // Upright already: buffer and request are compared directly.
        assertTrue(OeaCameraOptics.bufferMatchesRequest(1.5f, 1.5f, 0))
        assertFalse(OeaCameraOptics.bufferMatchesRequest(4f / 3f, 3f / 4f, 0))
        // Rubbish in, "needs work" out — never "already right".
        assertFalse(OeaCameraOptics.bufferMatchesRequest(0f, 3f / 4f, 90))
        assertFalse(OeaCameraOptics.bufferMatchesRequest(4f / 3f, 0f, 90))
    }

    /**
     * The sideways viewfinder.
     *
     * Reported from two screenshots of the same scene taken on the same phone in
     * the same portrait hold: the reference camera showed the supply strip running
     * across the frame, OEA showed it running up the screen with the bottom of the
     * frame moved to the left edge. Content cannot move from one edge to another
     * by cropping, so the buffer was being turned and drawn as delivered.
     *
     * Two things had to be true at once for that. `deviceRotationDegrees()`
     * returned a hard 0 whenever the activity was locked to portrait — the window
     * does not rotate, but the *correction* is about how the phone is held, and a
     * constant 0 is only right when it is held upright. And the container was sized
     * from the aspect chip in the window's orientation, so a 4:3 buffer was turned
     * inside a 3:4 hole and most of the frame was cropped away.
     */
    @Test fun theContainerIsTheUprightShapeOfTheBufferNotOfTheChip() {
        // A 4:3 landscape buffer on a portrait phone: the container must be 3:4,
        // which a 4:3 chip already gives — the disagreement was the *rotation*.
        assertEquals(3f / 4f, OeaCameraOptics.previewContainerAspect(4f / 3f, 90, true), 0.001f)
        // A 16:9 buffer on a portrait phone: 9:16, not the 3:4 a 4:3 chip would ask
        // for. Sized from the buffer, the cover-fit hides nothing.
        assertEquals(9f / 16f, OeaCameraOptics.previewContainerAspect(16f / 9f, 90, true), 0.001f)
        // Landscape window, same buffer: 16:9, untouched by a 90° turn.
        assertEquals(16f / 9f, OeaCameraOptics.previewContainerAspect(16f / 9f, 90, false), 0.001f)
        // A buffer already upright needs no translation of shape.
        assertEquals(3f / 4f, OeaCameraOptics.previewContainerAspect(3f / 4f, 0, true), 0.001f)
        assertEquals(0f, OeaCameraOptics.previewContainerAspect(0f, 90, true), 0.001f)
    }

    /**
     * The turn the preview needs, decided by measuring the buffer.
     *
     * This is the fix for the sideways viewfinder that was reported from two
     * screenshots of the same scene on the same phone. The turn was derived from
     * the sensor's mounting and the window's config, both of which are assumptions
     * about how frames are delivered. The buffer's own shape is a measurement: a
     * landscape frame in a portrait window needs a quarter turn, and a frame that
     * already matches the window needs none — whatever the sensor says.
     */
    @Test fun thePreviewTurnIsDecidedByTheBufferThatArrived() {
        // The assumed case: landscape sensor frame, portrait window.
        assertEquals(90, OeaCameraOptics.previewRotation(4f / 3f, 90, portraitWindow = true))
        assertEquals(270, OeaCameraOptics.previewRotation(4f / 3f, 270, portraitWindow = true))
        // A device that delivered frames already turned: the sensor rotation must
        // not be applied a second time. This is the sideways picture.
        assertEquals(0, OeaCameraOptics.previewRotation(3f / 4f, 90, portraitWindow = true))
        assertEquals(0, OeaCameraOptics.previewRotation(9f / 16f, 270, portraitWindow = true))
        // Landscape window: a landscape frame needs no turn at all.
        assertEquals(0, OeaCameraOptics.previewRotation(4f / 3f, 90, portraitWindow = false))
        assertEquals(90, OeaCameraOptics.previewRotation(3f / 4f, 90, portraitWindow = false))
        // No buffer size yet: fall back to the sensor, never to a hard zero.
        assertEquals(270, OeaCameraOptics.previewRotation(0f, 270, portraitWindow = true))
    }

    /**
     * The coverage figure, which is what the viewfinder now says out loud.
     *
     * A cover-fit crops the edges to fill the panel. When the panel was a 3:4 hole
     * and the buffer a 4:3 frame, barely half the width could be seen and nothing
     * on screen said so — the user composed a picture against edges that were not
     * in it.
     */
    @Test fun coverageReportsHowMuchOfTheFrameIsActuallyVisible() {
        // A 4:3 buffer turned 90 degrees *is* 3:4, so it fills a 3:4 panel exactly.
        // Rotation happens before the fit; getting that order wrong is what made
        // this figure look like a crop when it was really a mismatch.
        assertEquals(1f, OeaCameraOptics.visibleFraction(1080f, 1440f, 1440f, 1080f, 90), 0.001f)
        assertEquals(1f, OeaCameraOptics.visibleFraction(1080f, 1440f, 1080f, 1440f, 0), 0.001f)
        assertEquals(1f, OeaCameraOptics.visibleFraction(1080f, 1920f, 1920f, 1080f, 90), 0.001f)
        // The real mismatch, and the one the old container created: a 16:9 buffer
        // (upright 9:16) shown in the 3:4 panel a 4:3 chip asked for. A quarter of
        // the frame's area is thrown away by the cover-fit and was never mentioned.
        val aQuarterHidden = OeaCameraOptics.visibleFraction(1080f, 1440f, 1920f, 1080f, 90)
        assertEquals(0.75f, aQuarterHidden, 0.01f)
        // Rubbish in, "everything visible" out — never a scary number from no data.
        assertEquals(1f, OeaCameraOptics.visibleFraction(0f, 0f, 0f, 0f, 90), 0.001f)
        // And the note is silent when there is nothing to admit.
        assertNull(OeaCameraOptics.coverageNote(1f))
        assertEquals("Showing 75% of the frame", OeaCameraOptics.coverageNote(0.75f))
    }

    /**
     * The preview matrix maps buffer corners into the view.
     *
     * This is the mapping that was wrong: with a 90° turn the buffer's left edge
     * must land on the view's *top*, which is how a sideways frame becomes upright.
     */
    @Test fun thePreviewMatrixTurnsTheBufferUpright() {
        val matrix = OeaCameraOptics.previewMatrix(
            viewWidth = 1080f, viewHeight = 1440f,
            bufferWidth = 1440f, bufferHeight = 1080f,
            rotationDegrees = 90, frontFacing = false
        )
        // The view's centre must map to the buffer's centre. This is the assertion
        // the old matrix failed: it listed the placing steps in the mapping
        // direction, so the centre landed 1/8 of the width and 1/6 of the height
        // away and the cover-fit showed a corner of the frame, not the middle.
        val (centreX, centreY) = OeaCameraOptics.applyMatrix(matrix, 540f, 720f)
        assertEquals(720f, centreX, 1f)
        assertEquals(540f, centreY, 1f)
        // A 90 degree turn is really a turn: the view's top-left reads the buffer's
        // bottom-left edge, which is why a sideways frame becomes upright.
        val (x0, y0) = OeaCameraOptics.applyMatrix(matrix, 0f, 0f)
        assertEquals(0f, x0, 1f)
        assertEquals(1080f, y0, 1f)
        // No rotation, no turn: the view's top-left is the buffer's top-left.
        val straight = OeaCameraOptics.previewMatrix(1080f, 1440f, 1080f, 1440f, 0, false)
        val (sx, sy) = OeaCameraOptics.applyMatrix(straight, 0f, 0f)
        assertEquals(0f, sx, 1f)
        assertEquals(0f, sy, 1f)
    }

    /**
     * A front camera's preview is mirrored, and the mirror is about the view's own
     * centre line so the mapping stays inside the view.
     */
    @Test fun aSelfiePreviewIsMirroredInsideTheView() {
        // Mapping buffer into view, a mirrored preview puts the buffer's top-left at
        // the view's right edge. Here the matrix runs the other way, so the check is
        // that the view's left edge reads the buffer's right-hand side.
        val front = OeaCameraOptics.previewMatrix(1080f, 1440f, 1080f, 1440f, 0, frontFacing = true)
        val (frontX, frontY) = OeaCameraOptics.applyMatrix(front, 0f, 0f)
        assertEquals(1080f, frontX, 1f)
        assertEquals(0f, frontY, 1f)
        // Without the mirror the same corner reads the buffer's left.
        val back = OeaCameraOptics.previewMatrix(1080f, 1440f, 1080f, 1440f, 0, frontFacing = false)
        assertEquals(0f, OeaCameraOptics.applyMatrix(back, 0f, 0f).first, 1f)
        // Mirrored or not, the centre is the centre.
        assertEquals(540f, OeaCameraOptics.applyMatrix(front, 540f, 720f).first, 1f)
    }

    /**
     * Which rear lens to open. Taking the first id the service lists is how a "1x"
     * viewfinder ends up on an ultra-wide, which is one of the differences seen
     * against the reference camera on the same phone.
     */
    @Test fun theMainRearLensBeatsTheUltraWideAndTheTelephoto() {
        // focal length (mm), physical sensor width (mm), pixels
        val main = OeaCameraOptics.mainLensRank(4.8f, 5.6f, 12_000_000L)
        // An ultra-wide: shorter glass but a much smaller sensor.
        val ultraWide = OeaCameraOptics.mainLensRank(2.2f, 3.6f, 8_000_000L)
        // A telephoto: long glass, small sensor.
        val telephoto = OeaCameraOptics.mainLensRank(12f, 4.0f, 8_000_000L)
        // A macro that reports almost nothing.
        val macro = OeaCameraOptics.mainLensRank(3.5f, 1.2f, 2_000_000L)
        assertTrue(main > ultraWide)
        assertTrue(main > telephoto)
        assertTrue(main > macro)
        // A lens that reports nothing never beats one that does.
        assertEquals(0.0, OeaCameraOptics.mainLensRank(0f, 0f, 0L), 0.0001)
        assertTrue(main > 0.0)
    }

    /**
     * What the guide over the viewfinder shades, which is the complement of what is
     * kept.
     *
     * The old guide was drawn on the panel the chip's *shape* asked for, so the two
     * agreed by construction and the existing check stayed silent. What the guide
     * was actually laid over is the panel the *buffer* asks for, and for two of the
     * four chips those are different shapes: on a 9:16 phone panel a 1:1 still keeps
     * only the middle 56% of the height, and a guide that shaded nothing told the
     * user the whole viewfinder was the photograph. Every case below is that
     * question asked in numbers.
     */
    @Test fun theGuideShadesWhatTheStillWillNotKeep() {
        val portraitPanel = 9f / 16f
        // A 4:3 still on a 9:16 panel: all of the width, the middle 75% of the height.
        OeaCameraOptics.keptArea(portraitPanel, 3f / 4f)!!.let { area ->
            assertEquals(0f, area[0], 0.001f)
            assertEquals(0.125f, area[1], 0.001f)
            assertEquals(1f, area[2], 0.001f)
            assertEquals(0.875f, area[3], 0.001f)
        }
        // A 1:1 still: the middle 56% of the height.
        OeaCameraOptics.keptArea(portraitPanel, 1f)!!.let { area ->
            assertEquals(0.21875f, area[1], 0.001f)
            assertEquals(0.78125f, area[3], 0.001f)
        }
        // The same shape: nothing to shade, so nothing is returned.
        assertNull(OeaCameraOptics.keptArea(3f / 4f, 3f / 4f))
        // A shape within a percent (float noise from a resolved buffer) is the same
        // shape, not a one-pixel sliver everywhere.
        assertNull(OeaCameraOptics.keptArea(0.7501f, 0.75f))

        // In pixels, for the drawing call: a 1080x1920 panel and a 1:1 still keep the
        // middle 1080x1080, top at 420.
        OeaCameraOptics.keptAreaPixels(1080f, 1920f, portraitPanel, 1f)!!.let { rect ->
            assertEquals(0f, rect[0], 0.5f)
            assertEquals(420f, rect[1], 0.5f)
            assertEquals(1080f, rect[2], 0.5f)
            assertEquals(1500f, rect[3], 0.5f)
        }
        assertNull(OeaCameraOptics.keptAreaPixels(1080f, 1920f, 3f / 4f, 3f / 4f))
        // No measurements: no rectangle, never a full-panel shade.
        assertNull(OeaCameraOptics.keptAreaPixels(0f, 0f, portraitPanel, 1f))
        assertNull(OeaCameraOptics.keptArea(0f, 1f))
    }

    /**
     * The still's own shape, which is what a guide has to be told.
     *
     * Handing the guide the panel's shape instead made every comparison a
     * tautology; this is the value that actually goes in.
     */
    @Test fun aStillHasItsChipsShapeInTheWindowsOrientation() {
        assertEquals(3f / 4f, OeaCameraOptics.stillAspect(4f / 3f, portraitWindow = true), 0.001f)
        assertEquals(9f / 16f, OeaCameraOptics.stillAspect(16f / 9f, portraitWindow = true), 0.001f)
        assertEquals(1f, OeaCameraOptics.stillAspect(1f, portraitWindow = true), 0.001f)
        assertEquals(4f / 3f, OeaCameraOptics.stillAspect(4f / 3f, portraitWindow = false), 0.001f)
        // Full keeps whatever is on screen, so it has no shape of its own to compare.
        assertEquals(0f, OeaCameraOptics.stillAspect(0f, portraitWindow = true), 0.001f)
    }

    /**
     * The label goes in the shaded band, never over the photograph.
     *
     * "Saved area" is written above the kept rectangle when the top band is tall
     * enough (the usual case — the viewfinder's top strip is empty), below it when
     * it is not, and nowhere at all when neither band can hold it.
     */
    @Test fun theGuideLabelNeverCoversThePhotograph() {
        // A tall top band: label above the kept area, inside the panel.
        val above = OeaCameraOptics.guideLabelPosition(1080f, 1920f, keptTop = 420f, keptBottom = 1500f, textSize = 33f)!!
        // Written above the kept area, with its glyphs entirely in the band.
        assertTrue(above[1] <= 420f)
        assertTrue(above[1] - 33f >= 0f)
        // No top band (a 1:1 still that starts at the top): label below instead.
        val below = OeaCameraOptics.guideLabelPosition(1080f, 1920f, keptTop = 0f, keptBottom = 1080f, textSize = 33f)!!
        assertTrue(below[1] > 1080f)
        assertTrue(below[1] <= 1920f)
        // No room either side: no label. Drawing it over the picture would be worse
        // than not drawing it.
        assertNull(OeaCameraOptics.guideLabelPosition(1080f, 400f, keptTop = 10f, keptBottom = 390f, textSize = 33f))
        // Rubbish in, no label out.
        assertNull(OeaCameraOptics.guideLabelPosition(0f, 0f, 0f, 0f, 33f))
    }

    /**
     * Straight unless the phone is actually turned.
     *
     * The camera was locked to a portrait window, so holding the phone level showed
     * a portrait letterbox of a landscape scene — and no amount of correct maths
     * underneath could fix a window that refused to rotate. The window now follows
     * the device, and this is the rule it follows: upright stays upright, and a tilt
     * past a quarter turn becomes landscape.
     */
    @Test fun theWindowFollowsThePhoneOnlyWhenItIsTurned() {
        // Held upright: upright window. Anything within half a quarter turn of
        // upright (the natural wobble of a hand) must not flip the screen.
        assertEquals(0, OeaCameraOptics.quarterTurn(0))
        assertEquals(0, OeaCameraOptics.quarterTurn(20))
        assertEquals(0, OeaCameraOptics.quarterTurn(340))
        assertFalse(OeaCameraOptics.windowShouldBeLandscape(OeaCameraOptics.quarterTurn(0)))
        // Turned on its side: landscape window, in both directions.
        assertEquals(1, OeaCameraOptics.quarterTurn(90))
        assertTrue(OeaCameraOptics.windowShouldBeLandscape(OeaCameraOptics.quarterTurn(90)))
        assertEquals(3, OeaCameraOptics.quarterTurn(270))
        assertTrue(OeaCameraOptics.windowShouldBeLandscape(OeaCameraOptics.quarterTurn(270)))
        // A tilt of 45 degrees is the boundary: past it the window follows.
        assertEquals(1, OeaCameraOptics.quarterTurn(46))
        assertEquals(0, OeaCameraOptics.quarterTurn(44))
        // Upside down is still a landscape-shaped window.
        assertEquals(2, OeaCameraOptics.quarterTurn(180))
        assertFalse(OeaCameraOptics.windowShouldBeLandscape(OeaCameraOptics.quarterTurn(180)))
        // The sensor reports -1 for "unknown" and the listener is told to ignore
        // it; a negative value must not normalise into "nearly a full turn".
        assertEquals(0, OeaCameraOptics.quarterTurn(-1))
        assertEquals(0, OeaCameraOptics.quarterTurn(-90))
    }

    /**
     * A still that has to be developed, and the turn its pixels need first.
     *
     * Reported from a phone: a viewfinder showing a tall scene, and a saved
     * photograph of a different part of it. A sensor hands over its landscape frame
     * and a portrait photograph is that frame plus an EXIF tag. While nothing is done
     * to the still the tag is enough; as soon as the still is decoded — a filter, a
     * portrait pass, an aspect crop — the pixels are sideways relative to the
     * picture, and every later step has to know it.
     */
    @Test fun aLandscapeBufferOfAPortraitPictureNeedsTheTagsTurn() {
        // The ordinary case: 4:3 pixels, tag 6, a 3:4 picture.
        val landscape = OeaCameraOptics.stillGeometry(bufferAspect = 4f / 3f, orientationTag = 6)
        assertFalse(landscape.storedSideways)
        assertEquals(90, landscape.pixelRotation)
        assertTrue(landscape.needsTurn)

        // The other direction, from the other common tag.
        assertEquals(270, OeaCameraOptics.stillGeometry(4f / 3f, 8).pixelRotation)

        // A landscape still that is already upright (tag 1) is not turned at all.
        assertEquals(0, OeaCameraOptics.stillGeometry(4f / 3f, 1).pixelRotation)
    }

    @Test fun aPortraitStoredBufferIsAlreadyUpright() {
        // Applying the tag's turn to pixels that are already the right way up is what
        // turned a correct photograph on its side.
        val portrait = OeaCameraOptics.stillGeometry(bufferAspect = 3f / 4f, orientationTag = 6)
        assertTrue(portrait.storedSideways)
        assertEquals(0, portrait.pixelRotation)
        assertFalse(portrait.needsTurn)
    }

    @Test fun aHalfTurnIsNotAQuarterTurn() {
        // Tag 3 is 180°: it can never stand a landscape frame on end, so it is not
        // treated as an upright-making turn.
        assertEquals(0, OeaCameraOptics.stillGeometry(4f / 3f, 3).pixelRotation)
    }

    @Test fun anUnmeasuredBufferIsNotGuessedAt() {
        // Nothing measured (the snapshot fallback): no turn is invented. The caller
        // falls back to the tag it asked the camera for.
        val unknown = OeaCameraOptics.stillGeometry(bufferAspect = 0f, orientationTag = 6)
        assertFalse(unknown.storedSideways)
        assertEquals(0, unknown.pixelRotation)
        assertFalse(unknown.needsTurn)
    }

    @Test fun aMirroredSelfieIsPixelWorkEvenWithAnUprightTag() {
        assertFalse(OeaCameraOptics.stillGeometry(4f / 3f, 6).pixelMirror)
        // The mirror tag mirrors; a rotation tag cannot express a mirror, so the
        // pixels must be touched.
        assertTrue(OeaCameraOptics.stillGeometry(4f / 3f, 5).pixelMirror)
        // OEA's own selfie mirror is pixel work whatever the tag says.
        assertTrue(OeaCameraOptics.stillGeometry(4f / 3f, 6, mirrored = true).pixelMirror)
        // A tag that already mirrors and a selfie asked to mirror cancel out; doing
        // both would put the picture back the way it was.
        assertFalse(OeaCameraOptics.stillGeometry(4f / 3f, 5, mirrored = true).pixelMirror)
    }

    @Test fun theTagWrittenDescribesThePixelsNotTheRequest() {
        // A still written exactly as the sensor delivered it keeps a tag that turns
        // it: a 4000x3000 buffer saved with tag 6 displays as 3000x4000.
        assertEquals(6, OeaCameraOptics.exifOrientation(90, 0, frontFacing = false))
        // A still whose pixels OEA has already turned is written as orientation 1 —
        // that is what `saveProcessed` is handed, and it is why a turned file is not
        // rotated a second time by every viewer that reads the tag.
        val sideways = OeaCameraOptics.stillGeometry(bufferAspect = 4f / 3f, orientationTag = 6)
        assertTrue(sideways.needsTurn)
    }

    @Test fun aspectHelpersSurviveRubbish() {
        assertTrue(OeaCameraOptics.matchesAspect(1280, 720, 0f))
        assertEquals(1f, OeaCameraOptics.aspectOf(0, 0), 0.0001f)
        assertTrue(OeaCameraOptics.matchesAspect(1280, 720, 16f / 9f))
    }
}
