package com.oea.launcher.camera

/**
 * The arithmetic a camera needs, kept away from the Android framework so it can
 * be tested on the JVM.
 *
 * Every value here answers a question the camera screen used to get wrong by
 * guessing: which way is up (the sensor is not mounted the way the screen is),
 * how much of the sensor is on screen (a preview buffer is not the shape of the
 * view), where the finger pointed (a tap is in view space, focus is in sensor
 * space) and how far the lens should move for a 0–100 slider.
 */
object OeaCameraOptics {

    /**
     * Degrees the camera buffer must be turned clockwise to appear upright in
     * the window, given the sensor's mounting [sensorOrientation] and the
     * display's current rotation in degrees.
     *
     * Rear cameras are mounted opposite to the screen; front cameras are mounted
     * the same way round, which is why they use a sum instead of a difference.
     * This is the same pair of formulas Android's own camera samples use.
     */
    fun rotationDegrees(sensorOrientation: Int, deviceRotationDegrees: Int, frontFacing: Boolean): Int {
        val sensor = normalize(sensorOrientation)
        val device = normalize(deviceRotationDegrees)
        val rotation = if (frontFacing) (sensor + device) % 360 else (sensor - device + 360) % 360
        return normalize(rotation)
    }

    /**
     * The window the camera should be: upright when the phone is upright, and turned
     * with the phone when it is tilted.
     *
     * This is answered from the *device's* rotation rather than the display's,
     * because the interesting case is exactly the one where they disagree — a
     * rotating window has not re-laid out the instant the phone is turned, and a
     * camera that waits for the window is a camera showing a sideways scene.
     *
     * [deviceRotationDegrees] is the accelerometer's coarse reading (0, 90, 180,
     * 270); anything in between is rounded to the nearest quarter turn, so a phone
     * held at 45 degrees is not asked to half-rotate.
     */
    fun quarterTurn(deviceRotationDegrees: Int): Int {
        // -1 is the sensor's own "orientation unknown"; it is not a rotation, and
        // normalising it would turn it into 359 degrees.
        if (deviceRotationDegrees < 0) return 0
        val degrees = normalize(deviceRotationDegrees)
        return ((degrees + 45) / 90) % 4
    }

    /** True when a handheld camera should be showing a landscape window. */
    fun windowShouldBeLandscape(quarterTurn: Int): Boolean = quarterTurn == 1 || quarterTurn == 3

    /**
     * The EXIF orientation tag (1, 3, 6 or 8) for a still whose pixels are stored
     * exactly as the sensor delivered them. 6 means "rotate 90° clockwise to
     * display", which is the common portrait phone case.
     */
    fun exifOrientation(sensorOrientation: Int, deviceRotationDegrees: Int, frontFacing: Boolean): Int =
        when (rotationDegrees(sensorOrientation, deviceRotationDegrees, frontFacing)) {
            90 -> 6
            180 -> 3
            270 -> 8
            else -> 1
        }

    /** Turns a display rotation constant's degrees into whole quarter turns. */
    fun quarterTurns(degrees: Int): Int = (normalize(degrees) / 90) % 4

    /**
     * Degrees to turn stored pixels clockwise so they read upright, from an EXIF
     * orientation tag.
     *
     * The camera only ever writes 1, 3, 6 and 8, but a picture edited in OEA can
     * arrive with any of the eight values; 5 and 7 are the transposed pair and are
     * treated as their rotation plus a mirror, which is what they are.
     */
    fun rotationForOrientationTag(tag: Int): Int = when (tag) {
        3, 4 -> 180
        5, 6 -> 90
        7, 8 -> 270
        else -> 0
    }

    /** True for the EXIF tags that mirror as well as rotate. */
    fun orientationTagMirrors(tag: Int): Boolean = tag == 2 || tag == 4 || tag == 5 || tag == 7

    /**
     * One still, described by where its pixels really are: which way up they are
     * stored, and what has to be done to them before anything else may touch them.
     *
     * ## The defect this exists to end
     *
     * A sensor's shape is not the window's shape, so the bytes a camera hands over are
     * routinely a picture lying on its side: 4:3 pixels that only read as 3:4 once a
     * viewer applies the EXIF tag. While nothing is done to a still that is harmless —
     * the tag travels with the file. But a still that is *developed* (a filter, a
     * portrait pass, an aspect crop, a mirrored selfie) is decoded, and at that moment
     * the pixels and the picture are turned relative to each other. Cropping in the
     * sensor's coordinates then keeps a wide slice of a scene the viewfinder showed as
     * a tall one, which is a photograph of a different part of the scene.
     *
     * The other half of the same defect: a HAL that writes *no* EXIF tag at all used
     * to be read as "already upright", so its sideways pixels were saved with an
     * orientation of 1 and every gallery showed them on their side. Absence is not a
     * statement of uprightness — [orientationTag] (OEA's own request) is what the
     * pixels are assumed to be, and the measured buffer then decides the rest.
     *
     * ## How the answer is reached
     *
     * [bufferAspect] — the delivered JPEG's own width over height — is the one fact
     * that cannot be assumed. A buffer stored taller than it is wide is stored upright
     * and needs no turn. A buffer stored wider than it is tall is stored on its side:
     * it must be turned a quarter turn before any pixel work, and the crop is then
     * taken in the shape the user actually chose. [orientationTag] decides *which*
     * quarter, because a HAL that tagged the frame 8 wants the other direction from
     * one that tagged it 6.
     *
     * [mirrored] is separate from the tag on purpose: OEA's selfie mirror is applied
     * to the pixels by OEA, so it is pixel work even when the tag says nothing about
     * mirroring.
     */
    data class StillGeometry(
        /** Degrees to turn the delivered pixels so they read upright (0/90/180/270). */
        val pixelRotation: Int,
        /** True when the delivered bytes are stored on their side. */
        val storedSideways: Boolean,
        /** True when any pixel work is needed before the still is upright. */
        val pixelMirror: Boolean,
    ) {
        val needsTurn: Boolean get() = pixelRotation != 0 || pixelMirror
    }

    fun stillGeometry(
        bufferAspect: Float,
        orientationTag: Int,
        mirrored: Boolean = false,
    ): StillGeometry {
        val sideways = bufferAspect > 0f && bufferAspect < 1f
        // A *landscape* buffer of a portrait picture is the ordinary case: the pixels
        // are the sensor's frame and the tag is what stands the picture on end, so any
        // pixel work needs that same quarter turn or the crop runs along the wrong
        // axis. A portrait-stored buffer is already upright — applying the tag's turn
        // to it would turn a correct picture sideways, which is the second half of the
        // defect this replaces.
        val tagTurn = rotationForOrientationTag(orientationTag)
        // Nothing measured is not a measurement of "landscape": an unmeasured buffer
        // invents no turn, and the caller falls back to the tag it asked the camera
        // for. Guessing here is how a still gets turned twice.
        val rotation = when {
            bufferAspect <= 0f -> 0
            !sideways -> tagTurn.takeIf { it == 90 || it == 270 } ?: 0
            else -> 0
        }
        return StillGeometry(
            pixelRotation = rotation,
            storedSideways = sideways,
            // Exclusive, not either: a tag that already mirrors and a selfie the user
            // asked to mirror cancel out, and mirroring twice is the same as not
            // mirroring at all only if it is done exactly once.
            pixelMirror = mirrored xor orientationTagMirrors(orientationTag),
        )
    }

    /**
     * The aspect a rotated frame needs so the finished picture reads as [aspect].
     *
     * The chips speak the sensor's language: "4:3" means the frame the lens sees,
     * and on a portrait phone that frame is displayed as 3:4. Once the pixels are
     * turned upright, the crop has to be turned with them or it eats the sides.
     */
    fun displayAspect(aspect: Float, rotationDegrees: Int): Float =
        if (aspect > 0f && (rotationDegrees == 90 || rotationDegrees == 270)) 1f / aspect else aspect

    /** Output shape follows the window, not the sensor mounting or EXIF encoding. */
    fun frameAspect(aspect: Float, portrait: Boolean): Float {
        if (aspect <= 0f) return aspect
        val wide = maxOf(aspect, 1f / aspect)
        return if (portrait) 1f / wide else wide
    }

    private fun normalize(degrees: Int): Int = ((degrees % 360) + 360) % 360

    /**
     * Focus distance in dioptres for a 0–100 slider, where 0 means "let the
     * camera focus itself" and 100 means "as close as this lens can focus".
     *
     * The old mapping was inverted: 100 became 0 dioptres, i.e. infinity, so
     * dragging the slider towards "close" pushed the lens to the horizon.
     */
    fun focusDioptres(nearDioptres: Float, percent: Int): Float {
        if (percent <= 0 || nearDioptres <= 0f) return 0f
        return nearDioptres * percent.coerceIn(0, 100) / 100f
    }

    /**
     * Whether a JPEG whose pixels are [bufferAspect] wide-to-tall already has the
     * shape the request asked for, once its own EXIF rotation is applied.
     *
     * A portrait 3:4 still is a 4:3 buffer turned 90 degrees. Comparing the request
     * with the upright shape *before* turning — which is what the camera used to do
     * — said "no" to every portrait photograph, and that is why every portrait
     * photograph was decoded, turned and re-encoded at the decoder's working size.
     *
     * [tolerance] is relative to the wanted shape, as in [matchesAspect].
     */
    fun bufferMatchesRequest(
        bufferAspect: Float,
        uprightAspect: Float,
        rotationDegrees: Int,
        tolerance: Float = 0.01f
    ): Boolean {
        if (bufferAspect <= 0f || uprightAspect <= 0f) return false
        val wanted = displayAspect(uprightAspect, rotationDegrees)
        return kotlin.math.abs(bufferAspect - wanted) <= tolerance * wanted
    }

    fun aspectOf(width: Int, height: Int): Float =
        if (width <= 0 || height <= 0) 1f else width.toFloat() / height.toFloat()

    fun matchesAspect(width: Int, height: Int, aspect: Float, tolerance: Float = 0.02f): Boolean {
        if (aspect <= 0f) return true
        return kotlin.math.abs(aspectOf(width, height) - aspect) <= tolerance * aspect
    }

    /**
     * The biggest offered size that matches [aspect] inside a pixel budget.
     *
     * When nothing matches exactly, the closest shape wins — a phone that only
     * offers 4:3 still gives a picture for a 16:9 request instead of returning
     * nothing — and among equally close shapes the biggest wins, because a crop
     * from a larger frame is still a better picture.
     */
    fun bestAspectSize(sizes: List<Pair<Int, Int>>, aspect: Float, maxPixels: Long = Long.MAX_VALUE): Pair<Int, Int>? {
        val usable = sizes.filter { it.first > 0 && it.second > 0 && it.first.toLong() * it.second <= maxPixels }
        if (usable.isEmpty()) return null
        if (aspect <= 0f) return usable.maxByOrNull { it.first.toLong() * it.second }
        val exact = usable.filter { matchesAspect(it.first, it.second, aspect) }
        if (exact.isNotEmpty()) return exact.maxByOrNull { it.first.toLong() * it.second }
        val closest = usable.minOfOrNull { kotlin.math.abs(aspectOf(it.first, it.second) - aspect) } ?: return null
        return usable
            .filter { kotlin.math.abs(aspectOf(it.first, it.second) - aspect) <= closest + 0.0001f }
            .maxByOrNull { it.first.toLong() * it.second }
    }

    /**
     * Scale that makes a buffer cover a view after being rotated by
     * [rotationDegrees] — a centre crop, never a stretch, so the preview keeps
     * the shape the lens sees.
     */
    fun coverScale(viewWidth: Float, viewHeight: Float, bufferWidth: Float, bufferHeight: Float, rotationDegrees: Int): Float {
        if (viewWidth <= 0f || viewHeight <= 0f || bufferWidth <= 0f || bufferHeight <= 0f) return 1f
        val quarterTurn = rotationDegrees == 90 || rotationDegrees == 270
        val rotatedWidth = if (quarterTurn) bufferHeight else bufferWidth
        val rotatedHeight = if (quarterTurn) bufferWidth else bufferHeight
        return maxOf(viewWidth / rotatedWidth, viewHeight / rotatedHeight)
    }

    /**
     * The shape the viewfinder should be, given the buffer the camera is
     * delivering and how far it must be turned to look upright.
     *
     * This is the correction for the defect behind a sideways preview. The
     * container used to be sized from the aspect *chip* alone, in the window's
     * orientation, while the matrix underneath turned a landscape buffer inside
     * that container — so a 4:3 buffer filling a 3:4 hole could only ever show the
     * middle ~56% of the frame, with a 4:3 chip lit and nothing saying so.
     *
     * Sized from the buffer instead, a cover-fit hides nothing: the container is
     * the upright shape of what the lens is actually sending.
     */
    fun previewContainerAspect(bufferAspect: Float, rotationDegrees: Int, portraitWindow: Boolean): Float {
        if (bufferAspect <= 0f) return 0f
        // The turn has already been decided by [previewRotation] from this same
        // buffer, so the only shape to settle here is whether the upright frame is
        // portrait or landscape — then frame it in the window's orientation.
        return frameAspect(displayAspect(bufferAspect, rotationDegrees), portraitWindow)
    }

    /**
     * How far the preview buffer must be turned to look upright in the window.
     *
     * The sensor-derived rotation assumes the camera delivers frames in sensor
     * orientation, which is what the Camera2 contract says. Some devices do not:
     * they hand over frames already turned to the display. Applying the sensor
     * rotation to one of those turns the picture 90 degrees for no reason, which
     * is a sideways viewfinder on a phone held the right way up.
     *
     * The buffer's own shape settles it, because it is measured rather than
     * assumed: a landscape sensor frame in a portrait window needs a quarter turn,
     * while a frame that already matches the window's orientation needs none.
     * [sensorRotation] is used only when a turn is genuinely required.
     */
    fun previewRotation(bufferAspect: Float, sensorRotation: Int, portraitWindow: Boolean): Int {
        if (bufferAspect <= 0f) return sensorRotation
        val bufferPortrait = bufferAspect < 1f
        // Already the same way round as the window: no turn, whatever the sensor says.
        if (bufferPortrait == portraitWindow) return 0
        // Needs turning. A quarter turn is the only thing that can fix an
        // orientation mismatch; a 180 degree sensor rotation is not an answer to
        // "this is the wrong way round", it is the same wrongness upside down.
        return if (sensorRotation == 270) 270 else 90
    }

    /**
     * The preview matrix, as the nine values `android.graphics.Matrix.getValues`
     * uses. It maps **view** coordinates into **buffer** coordinates, which is the
     * direction `TextureView.setTransform` applies.
     *
     * It is defined as the exact inverse of placing the buffer into the view:
     * centre the buffer, scale it to cover, turn it upright, move it to the view's
     * centre. The previous version listed those steps in the placing order but in
     * the mapping direction, which is not an inverse — the buffer's centre landed
     * 1/8 of the width and 1/6 of the height away from the view's centre, and the
     * cover-fit then showed a corner of the frame instead of the middle.
     *
     * Computed with plain arithmetic rather than `android.graphics.Matrix` so the
     * mapping can be asserted on the JVM.
     */
    fun previewMatrix(
        viewWidth: Float,
        viewHeight: Float,
        bufferWidth: Float,
        bufferHeight: Float,
        rotationDegrees: Int,
        frontFacing: Boolean
    ): FloatArray {
        val scale = coverScale(viewWidth, viewHeight, bufferWidth, bufferHeight, rotationDegrees)
        // buffer -> view
        var place = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)
        fun post(n: FloatArray) { place = concat(place, n) }
        post(floatArrayOf(1f, 0f, -bufferWidth / 2f, 0f, 1f, -bufferHeight / 2f))
        val radians = Math.toRadians(rotationDegrees.toDouble())
        val cos = kotlin.math.cos(radians).toFloat()
        val sin = kotlin.math.sin(radians).toFloat()
        post(floatArrayOf(cos, -sin, 0f, sin, cos, 0f))
        post(floatArrayOf(scale, 0f, 0f, 0f, scale, 0f))
        post(floatArrayOf(1f, 0f, viewWidth / 2f, 0f, 1f, viewHeight / 2f))
        if (frontFacing) post(floatArrayOf(-1f, 0f, viewWidth, 0f, 1f, 0f))
        val inverse = invert(place)
        return floatArrayOf(inverse[0], inverse[1], inverse[2], inverse[3], inverse[4], inverse[5], 0f, 0f, 1f)
    }

    /** [first] then [second], as `Matrix.post` composes them. */
    private fun concat(first: FloatArray, second: FloatArray): FloatArray {
        // A FloatArray only destructures to five, so the six affine values are read
        // by index.
        val a = first[0]; val b = first[1]; val c = first[2]
        val d = first[3]; val e = first[4]; val f = first[5]
        val na = second[0]; val nb = second[1]; val nc = second[2]
        val nd = second[3]; val ne = second[4]; val nf = second[5]
        return floatArrayOf(
            na * a + nb * d,
            na * b + nb * e,
            na * c + nb * f + nc,
            nd * a + ne * d,
            nd * b + ne * e,
            nd * c + ne * f + nf
        )
    }

    /** The inverse of an affine `x' = a*x + b*y + c, y' = d*x + e*y + f`. */
    private fun invert(m: FloatArray): FloatArray {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val det = a * e - b * d
        if (kotlin.math.abs(det) < 1e-6f) return floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)
        return floatArrayOf(
            e / det,
            -b / det,
            (b * f - c * e) / det,
            -d / det,
            a / det,
            (c * d - a * f) / det
        )
    }

    /** Where [previewMatrix] sends a view point, for checking the mapping itself. */
    fun applyMatrix(matrix: FloatArray, x: Float, y: Float): Pair<Float, Float> =
        (matrix[0] * x + matrix[1] * y + matrix[2]) to (matrix[3] * x + matrix[4] * y + matrix[5])

    /**
     * A score for "is this the main rear lens", higher is better.
     *
     * Picking the first camera id the service lists is how a "1x" viewfinder ends
     * up on an ultra-wide: camera ids are not ordered by focal length, and phones
     * with several rear lenses list them in whatever order the HAL feels like.
     * The main lens is the one with the widest *aperture* per unit of sensor — a
     * moderate focal length on the physically largest sensor. An ultra-wide has a
     * shorter focal length but a much smaller sensor; a telephoto or macro has a
     * long focal length and a small one. Ranking on focal/sensor-width puts the
     * main lens first in both comparisons.
     *
     * [focalMillimetres] is the first available focal length, [sensorWidthMm] the
     * physical sensor width and [pixels] the array size used only to break ties;
     * a lens that reports nothing scores 0 and never wins over one that does.
     */
    fun mainLensRank(focalMillimetres: Float, sensorWidthMm: Float, pixels: Long): Double {
        if (sensorWidthMm <= 0f || focalMillimetres <= 0f) return 0.0
        // The ratio itself: larger means a wider field of view per millimetre of
        // glass, which is the main lens. Clamped so one absurd value cannot swamp
        // the tie-break.
        val ratio = (focalMillimetres / sensorWidthMm).toDouble().coerceIn(0.0, 10.0)
        // A tie on ratio is almost always two reports of the same lens; prefer the
        // one that resolves more pixels.
        return ratio * 1_000_000.0 + pixels.toDouble()
    }

    /**
     * How much of the buffer's area actually reaches the screen, 0.5–1.
     *
     * 1 means the viewfinder is telling the whole truth. Anything less means a
     * cover-fit is throwing part of the frame away, and the screen says so rather
     * than letting the user compose a picture with edges they cannot see.
     */
    fun visibleFraction(
        viewWidth: Float,
        viewHeight: Float,
        bufferWidth: Float,
        bufferHeight: Float,
        rotationDegrees: Int
    ): Float {
        if (viewWidth <= 0f || viewHeight <= 0f || bufferWidth <= 0f || bufferHeight <= 0f) return 1f
        val quarterTurn = rotationDegrees == 90 || rotationDegrees == 270
        val rotatedWidth = if (quarterTurn) bufferHeight else bufferWidth
        val rotatedHeight = if (quarterTurn) bufferWidth else bufferHeight
        val scale = coverScale(viewWidth, viewHeight, bufferWidth, bufferHeight, rotationDegrees)
        val shown = (viewWidth / scale) * (viewHeight / scale)
        return (shown / (rotatedWidth * rotatedHeight)).coerceIn(0.01f, 1f)
    }

    /**
     * Which part of a still's shape a view already *is*: `[left, top, right, bottom]`
     * as fractions of the panel, top-left origin, or null when the panel is already
     * the shape of the whole frame.
     *
     * This is [cropRect] for a guide drawn *over* the preview instead of a bitmap
     * read from it, and it differs from it in one way that matters: no clamp to one.
     * The test is whether a fraction of the frame the user is composing lands
     * outside the picture that will be saved, and a fraction of 1.5 is a real answer
     * where a crop of 1.5 pixels is not.
     *
     * [panelAspect] must be the aspect of the panel the guide is laid over — the
     * viewfinder after its rotation, not the window it sits in.
     */
    fun keptArea(panelAspect: Float, frameAspect: Float, tolerance: Float = 0.01f): FloatArray? {
        if (panelAspect <= 0f || frameAspect <= 0f) return null
        if (kotlin.math.abs(panelAspect - frameAspect) <= tolerance * frameAspect) return null
        return if (panelAspect > frameAspect) {
            // The panel is the wider shape: the still keeps a full-height slice, so
            // the left and right of what is on screen are the parts that go.
            val half = frameAspect / panelAspect / 2f
            floatArrayOf(0.5f - half, 0f, 0.5f + half, 1f)
        } else {
            val half = panelAspect / frameAspect / 2f
            floatArrayOf(0f, 0.5f - half, 1f, 0.5f + half)
        }
    }

    /**
     * The shape of the photograph the current chip will actually save: width over
     * height as the user will see it.
     *
     * The guide over the viewfinder needs this, because the guide is a statement
     * about the *file*. A 4:3 still is `3f/4f` on a portrait phone-held window, a
     * 16:9 still is `9f/16f`, and Full keeps whatever the viewfinder is showing —
     * which is the panel's own shape, so Full shades nothing.
     */
    fun stillAspect(chipRatio: Float, portraitWindow: Boolean): Float =
        if (chipRatio <= 0f) 0f else frameAspect(chipRatio, portraitWindow)

    /**
     * The same area in pixels of [width] by [height], for drawing.
     *
     * Null when the whole panel is kept, so the caller draws nothing rather than a
     * rectangle on the frame's own border.
     */
    fun keptAreaPixels(width: Float, height: Float, panelAspect: Float, frameAspect: Float): FloatArray? {
        if (width <= 0f || height <= 0f) return null
        val area = keptArea(panelAspect, frameAspect) ?: return null
        return floatArrayOf(area[0] * width, area[1] * height, area[2] * width, area[3] * height)
    }

    /**
     * Where to write the guide's label: `[x, y]` for the text baseline, top-left
     * origin, or null when there is no room for it at all.
     *
     * The label names the part of the viewfinder that becomes the photograph, so it
     * must not be written on top of that part. Above the kept area when the band
     * there is tall enough, below it when it is not, and never past the panel's own
     * edges.
     */
    fun guideLabelPosition(
        width: Float,
        height: Float,
        keptTop: Float,
        keptBottom: Float,
        textSize: Float,
        margin: Float = 10f
    ): FloatArray? {
        if (width <= 0f || height <= 0f || textSize <= 0f) return null
        val x = margin.coerceAtMost(width / 2f)
        // A baseline [textSize] below the panel's top edge is the lowest one whose
        // glyphs still fit above the kept area.
        val above = keptTop - margin
        if (above - textSize >= 0f) return floatArrayOf(x, above)
        val below = keptBottom + margin + textSize
        if (below <= height - margin) return floatArrayOf(x, below)
        return null
    }

    /** The one-line truth under the viewfinder, or null when there is nothing to admit. */
    fun coverageNote(visibleFraction: Float): String? {
        if (visibleFraction >= 0.995f) return null
        return "Showing ${kotlin.math.round(visibleFraction * 100).toInt()}% of the frame"
    }

    /**
     * Which part of a still survives an aspect crop: `[left, top, right, bottom]`.
     * A picture that already has the wanted shape is returned untouched.
     */
    fun cropRect(width: Int, height: Int, aspect: Float): IntArray {
        if (aspect <= 0f || width <= 0 || height <= 0) return intArrayOf(0, 0, width, height)
        val current = aspectOf(width, height)
        if (kotlin.math.abs(width - height * aspect) < 1f) return intArrayOf(0, 0, width, height)
        return if (current > aspect) {
            val croppedWidth = (height * aspect).toInt().coerceIn(1, width)
            val left = (width - croppedWidth) / 2
            intArrayOf(left, 0, left + croppedWidth, height)
        } else {
            val croppedHeight = (width / aspect).toInt().coerceIn(1, height)
            val top = (height - croppedHeight) / 2
            intArrayOf(0, top, width, top + croppedHeight)
        }
    }
}
