package com.oea.launcher.miniapps

/**
 * The geometry a fractal row flush is allowed to touch.
 *
 * ## The fault this exists to prevent
 *
 * The Fractal mode renders on a worker. A rotate, a layout change or opening the
 * keyboard calls `onSizeChanged`, which allocates a new pixel buffer and a new bitmap.
 * A render that was already running keeps going, and its row flush then wrote into the
 * **new** buffer using the **old** width and row numbers.
 *
 * When the new size is smaller than the old one, those writes land past the end of the
 * array. The case that produced the recorded crash asked for index 203,999 in a buffer
 * of 88,400 — a hundred and sixteen thousand elements too far. It threw on a worker
 * thread, which is why the log says `ArrayIndexOutOfBoundsException` for `Fractal` and
 * also an escalated `Miniapp` fault moments later: the exception escaped through the
 * mini-app host.
 *
 * Two fixes were needed and both are here:
 *
 * 1. the view cancels the in-flight render when it resizes;
 * 2. the flush still checks its own bounds, because a cancellation races the loop that
 *    is already executing and the token check cannot reach inside it.
 *
 * The arithmetic is separated from the View so it can be tested: an exception on a
 * worker thread is invisible to the screen and only turns up in a diagnostics log days
 * later, which is exactly how this one was found.
 */
internal object OeaFractalSurface {

    /**
     * The rows a flush may paint, or null when the request cannot be satisfied.
     *
     * Returns null rather than clamping across a shape mismatch: rows belonging to a
     * differently-sized render are not a subset of the picture, they are a different
     * picture, and drawing them would put misaligned stripes on the screen.
     */
    data class Plan(val firstRow: Int, val lastRow: Int, val rows: Int, val width: Int)

    /**
     * Works out which rows of [source] can be written into [target].
     *
     * @param sourceWidth the width the render was started for
     * @param sourceRows  the rows [source] was allocated for
     * @param targetWidth the width of the live pixel buffer and bitmap
     * @param targetRows  the height of the live bitmap
     * @param from        first row of this flush, as the render numbered it
     * @param to          last row of this flush, inclusive
     */
    fun plan(
        sourceWidth: Int,
        sourceRows: Int,
        targetWidth: Int,
        targetRows: Int,
        from: Int,
        to: Int,
    ): Plan? {
        if (sourceWidth <= 0 || sourceRows <= 0) return null
        if (targetWidth <= 0 || targetRows <= 0) return null
        // A row from a differently-shaped render cannot be placed at all.
        if (sourceWidth != targetWidth) return null
        if (to < from) return null
        // A flush that starts below the picture is stale, not empty.
        if (from < 0) return null

        val first = from
        val last = to.coerceAtMost(targetRows - 1).coerceAtMost(sourceRows - 1)
        if (last < first) return null

        val width = sourceWidth
        // The buffers must be able to hold every row this plan claims.
        val needs = (last + 1).toLong() * width
        if (needs > sourceRows.toLong() * sourceWidth) return null
        if (needs > targetRows.toLong() * targetWidth) return null

        return Plan(firstRow = first, lastRow = last, rows = last - first + 1, width = width)
    }

    /** Rows a flush writes, in the packed pixel array. True when every index is inside. */
    fun indicesInRange(plan: Plan, sourceSize: Int, targetSize: Int): Boolean {
        if (plan.rows <= 0 || plan.width <= 0) return false
        val start = plan.firstRow.toLong() * plan.width
        val end = start + plan.rows.toLong() * plan.width
        return start >= 0 && end <= sourceSize && end <= targetSize
    }

    /**
     * How many elements of [source] a recolour may walk.
     *
     * Recolouring maps the code array onto the pixel array one to one, so the safe
     * count is the smaller of the two buffers and the live bitmap's area. A resize
     * between reading those values and using them is the same class of fault.
     */
    fun recolourCount(sourceSize: Int, targetSize: Int, bitmapWidth: Int, bitmapHeight: Int): Int {
        if (bitmapWidth <= 0 || bitmapHeight <= 0) return 0
        val area = bitmapWidth.toLong() * bitmapHeight
        return minOf(sourceSize.toLong(), targetSize.toLong(), area)
            .coerceAtLeast(0L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
    }
}
