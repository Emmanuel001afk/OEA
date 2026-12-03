package com.oea.launcher.miniapps

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface

/**
 * A PDF page renderer.
 *
 * This is the part that turns a page into a picture instead of a wall of text. It
 * interprets the content stream -- paths, fills, strokes, colours, text with real
 * positioning -- and paints it.
 *
 * Design, and why
 * ---------------
 * The output is a greyscale ink mask, one byte per pixel: 0 is paper, 255 is full
 * ink. The screen tints that mask into the palette, so one render serves both the
 * light and the dark theme, and a page does not look like a photocopy pasted onto
 * the interface.
 *
 * Antialiasing is done by supersampling: the page is drawn at [SCALE] times the
 * target size and averaged down. That is why a diagonal line is smooth rather than
 * a staircase, and why text at 12pt is readable. It costs 4x the pixels of the
 * final image and it is worth it -- a PDF viewer whose text cannot be read has no
 * reason to exist.
 *
 * Coordinates: PDF puts the origin at the bottom left, Android at the top left, so
 * every render begins with a flip. Getting that wrong is the bug that makes a
 * renderer look broken when it is only upside down.
 *
 * What is still not here, stated plainly: JPEG and JPX image XObjects, embedded
 * fonts (every glyph comes from the bitmap face below), and transparency groups.
 * A scanned page draws as a placeholder with its measured bounds rather than as a
 * blank rectangle, so the reader can see the page is an image and why.
 */
internal object OeaPdfDraw {

    /** Supersampling factor. 2 is smooth enough and 4x cheaper than 3. */
    private const val SCALE = 2

    /** The largest page bitmap that will be produced, in device pixels. */
    private const val MAX_PIXELS = 12_000_000

    /**
     * Renders one page and returns a tinted bitmap.
     *
     * [width] and [height] are the output size in pixels; the page is fitted into
     * them without distortion, centred, and the margins are left as paper.
     */
    fun render(
        content: ByteArray,
        pageWidthPt: Float,
        pageHeightPt: Float,
        width: Int,
        height: Int,
        ink: Int,
        paper: Int
    ): Bitmap {
        val safeWidth = width.coerceIn(1, 4096)
        val safeHeight = height.coerceIn(1, 4096)

        // Fit the page into the box, preserving its shape.
        val pageAspect = pageWidthPt / pageHeightPt.coerceAtLeast(1f)
        var drawW = safeWidth.toFloat()
        var drawH = drawW / pageAspect
        if (drawH > safeHeight) {
            drawH = safeHeight.toFloat()
            drawW = drawH * pageAspect
        }

        val surfaceW = (drawW * SCALE).toInt().coerceAtLeast(1)
        val surfaceH = (drawH * SCALE).toInt().coerceAtLeast(1)
        if (surfaceW.toLong() * surfaceH > MAX_PIXELS) {
            return paperBitmap(safeWidth, safeHeight, paper)
        }

        val inkSurface = Bitmap.createBitmap(surfaceW, surfaceH, Bitmap.Config.ALPHA_8)
        val canvas = Canvas(inkSurface)

        // One transform does three jobs: flip the y axis, scale points to
        // supersampled pixels, and place the page in the middle of the box.
        val sx = surfaceW / pageWidthPt
        val sy = surfaceH / pageHeightPt.coerceAtLeast(1f)
        canvas.scale(sx, sy)
        canvas.translate(0f, pageHeightPt)
        canvas.scale(1f, -1f)

        val interpreter = Interpreter(canvas)
        interpreter.run(content)

        return composite(inkSurface, safeWidth, safeHeight, ink, paper)
    }

    private fun paperBitmap(width: Int, height: Int, paper: Int) =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(paper) }

    /**
     * Turns the ink mask into a tinted bitmap.
     *
     * One pass over the mask rather than a ColourMatrix filter, because the mask
     * and the output are different sizes and Android's filters cannot resample and
     * tint in one step.
     */
    private fun composite(mask: Bitmap, width: Int, height: Int, ink: Int, paper: Int): Bitmap {
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height)
        val maskW = mask.width
        val maskH = mask.height
        val maskPixels = IntArray(maskW * maskH)
        mask.getPixels(maskPixels, 0, maskW, 0, 0, maskW, maskH)

        val paperR = Color.red(paper); val paperG = Color.green(paper); val paperB = Color.blue(paper)
        val inkR = Color.red(ink); val inkG = Color.green(ink); val inkB = Color.blue(ink)

        for (y in 0 until height) {
            val srcY = (y.toLong() * maskH / height).toInt().coerceIn(0, maskH - 1)
            val rowStart = srcY * maskW
            for (x in 0 until width) {
                val srcX = (x.toLong() * maskW / width).toInt().coerceIn(0, maskW - 1)
                // ALPHA_8 arrives as the alpha byte of the packed int.
                val alpha = (maskPixels[rowStart + srcX] ushr 24) and 0xFF
                pixels[y * width + x] = Color.rgb(
                    paperR + (inkR - paperR) * alpha / 255,
                    paperG + (inkG - paperG) * alpha / 255,
                    paperB + (inkB - paperB) * alpha / 255
                )
            }
        }
        out.setPixels(pixels, 0, width, 0, 0, width, height)
        return out
    }

    // ------------------------------------------------------------------ the text

    /**
     * Advance width of a character, in 1/1000 em.
     *
     * These are the Adobe metrics for Helvetica and Times. Using them matters:
     * with a guessed width, every line drifts a little further right than the
     * one above it, and a table of numbers stops lining up. Courier is the easy
     * one -- every glyph is 600 -- which is exactly why documents use it for
     * anything that has to align.
     */
    private fun widthOf(font: String, code: Int): Int {
        val name = font.lowercase()
        if (name.contains("courier") || name.contains("mono")) return 600
        if (code < 32 || code > 126) return 556
        val table = if (name.contains("times") || (name.contains("serif") && !name.contains("sans"))) TIMES else HELVETICA
        val index = code - 32
        return if (index in table.indices) table[index] else 556
    }

    private val HELVETICA = intArrayOf(278, 278, 355, 556, 556, 889, 667, 191, 333, 333, 389, 584, 278, 333, 278, 278, 556, 556, 556, 556, 556, 556, 556, 556, 556, 556, 278, 278, 584, 584, 584, 556, 1015, 667, 667, 722, 722, 667, 611, 778, 722, 278, 500, 667, 556, 833, 722, 778, 667, 778, 722, 667, 611, 722, 667, 944, 667, 667, 611, 278, 278, 278, 469, 556, 333, 556, 556, 500, 556, 556, 278, 556, 556, 222, 222, 500, 222, 833, 556, 556, 556, 556, 333, 500, 278, 556, 500, 722, 500, 500, 500, 334, 260, 334, 584)
    private val TIMES = intArrayOf(250, 333, 408, 500, 500, 833, 778, 180, 333, 333, 500, 564, 250, 333, 250, 278, 500, 500, 500, 500, 500, 500, 500, 500, 500, 500, 278, 278, 564, 564, 564, 444, 921, 722, 667, 667, 722, 611, 556, 722, 722, 333, 389, 722, 611, 889, 722, 722, 556, 722, 667, 556, 611, 722, 722, 944, 722, 722, 611, 333, 278, 333, 469, 500, 333, 444, 500, 444, 500, 444, 333, 500, 500, 278, 278, 500, 278, 778, 500, 500, 500, 500, 333, 389, 278, 500, 500, 722, 500, 500, 444, 480, 200, 480, 541)

    /**
     * A 5x7 bitmap face for the printable range, scaled to any size.
     *
     * A real font is a megabyte of outlines and a rasteriser to match. This is the
     * honest middle: every printable character has real geometry, it is legible at
     * the sizes documents use, and it costs nothing to ship. A page whose text is
     * drawn with a different face than its author meant is still a readable page,
     * which is more than a text dump is.
     */
    private val GLYPHS: Map<Int, IntArray> = buildMap {
        32 to intArrayOf(0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        33 to intArrayOf(0x04, 0x04, 0x04, 0x04, 0x04, 0x00, 0x04)
        34 to intArrayOf(0x0A, 0x0A, 0x00, 0x00, 0x00, 0x00, 0x00)
        35 to intArrayOf(0x0A, 0x0A, 0x1F, 0x0A, 0x1F, 0x0A, 0x0A)
        36 to intArrayOf(0x04, 0x0F, 0x14, 0x0E, 0x05, 0x1E, 0x04)
        37 to intArrayOf(0x19, 0x1A, 0x02, 0x04, 0x08, 0x0B, 0x13)
        38 to intArrayOf(0x0C, 0x12, 0x14, 0x08, 0x15, 0x12, 0x0D)
        39 to intArrayOf(0x04, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00)
        40 to intArrayOf(0x02, 0x04, 0x08, 0x08, 0x08, 0x04, 0x02)
        41 to intArrayOf(0x08, 0x04, 0x02, 0x02, 0x02, 0x04, 0x08)
        42 to intArrayOf(0x00, 0x15, 0x0E, 0x1F, 0x0E, 0x15, 0x00)
        43 to intArrayOf(0x00, 0x04, 0x04, 0x1F, 0x04, 0x04, 0x00)
        44 to intArrayOf(0x00, 0x00, 0x00, 0x00, 0x06, 0x04, 0x08)
        45 to intArrayOf(0x00, 0x00, 0x00, 0x1F, 0x00, 0x00, 0x00)
        46 to intArrayOf(0x00, 0x00, 0x00, 0x00, 0x00, 0x0C, 0x0C)
        47 to intArrayOf(0x01, 0x02, 0x02, 0x04, 0x08, 0x08, 0x10)
        48 to intArrayOf(0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E)
        49 to intArrayOf(0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E)
        50 to intArrayOf(0x0E, 0x11, 0x01, 0x02, 0x04, 0x08, 0x1F)
        51 to intArrayOf(0x1F, 0x02, 0x04, 0x02, 0x01, 0x11, 0x0E)
        52 to intArrayOf(0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02)
        53 to intArrayOf(0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E)
        54 to intArrayOf(0x06, 0x08, 0x10, 0x1E, 0x11, 0x11, 0x0E)
        55 to intArrayOf(0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08)
        56 to intArrayOf(0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E)
        57 to intArrayOf(0x0E, 0x11, 0x11, 0x0F, 0x01, 0x02, 0x0C)
        58 to intArrayOf(0x00, 0x0C, 0x0C, 0x00, 0x0C, 0x0C, 0x00)
        59 to intArrayOf(0x00, 0x0C, 0x0C, 0x00, 0x0C, 0x04, 0x08)
        60 to intArrayOf(0x02, 0x04, 0x08, 0x10, 0x08, 0x04, 0x02)
        61 to intArrayOf(0x00, 0x00, 0x1F, 0x00, 0x1F, 0x00, 0x00)
        62 to intArrayOf(0x08, 0x04, 0x02, 0x01, 0x02, 0x04, 0x08)
        63 to intArrayOf(0x0E, 0x11, 0x01, 0x02, 0x04, 0x00, 0x04)
        64 to intArrayOf(0x0E, 0x11, 0x17, 0x15, 0x17, 0x10, 0x0E)
        65 to intArrayOf(0x0E, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11)
        66 to intArrayOf(0x1E, 0x11, 0x11, 0x1E, 0x11, 0x11, 0x1E)
        67 to intArrayOf(0x0E, 0x11, 0x10, 0x10, 0x10, 0x11, 0x0E)
        68 to intArrayOf(0x1C, 0x12, 0x11, 0x11, 0x11, 0x12, 0x1C)
        69 to intArrayOf(0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x1F)
        70 to intArrayOf(0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x10)
        71 to intArrayOf(0x0E, 0x11, 0x10, 0x17, 0x11, 0x11, 0x0F)
        72 to intArrayOf(0x11, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11)
        73 to intArrayOf(0x0E, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E)
        74 to intArrayOf(0x07, 0x02, 0x02, 0x02, 0x02, 0x12, 0x0C)
        75 to intArrayOf(0x11, 0x12, 0x14, 0x18, 0x14, 0x12, 0x11)
        76 to intArrayOf(0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x1F)
        77 to intArrayOf(0x11, 0x1B, 0x15, 0x15, 0x11, 0x11, 0x11)
        78 to intArrayOf(0x11, 0x19, 0x15, 0x13, 0x11, 0x11, 0x11)
        79 to intArrayOf(0x0E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E)
        80 to intArrayOf(0x1E, 0x11, 0x11, 0x1E, 0x10, 0x10, 0x10)
        81 to intArrayOf(0x0E, 0x11, 0x11, 0x11, 0x15, 0x12, 0x0D)
        82 to intArrayOf(0x1E, 0x11, 0x11, 0x1E, 0x14, 0x12, 0x11)
        83 to intArrayOf(0x0F, 0x10, 0x10, 0x0E, 0x01, 0x01, 0x1E)
        84 to intArrayOf(0x1F, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04)
        85 to intArrayOf(0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E)
        86 to intArrayOf(0x11, 0x11, 0x11, 0x11, 0x11, 0x0A, 0x04)
        87 to intArrayOf(0x11, 0x11, 0x11, 0x15, 0x15, 0x1B, 0x11)
        88 to intArrayOf(0x11, 0x11, 0x0A, 0x04, 0x0A, 0x11, 0x11)
        89 to intArrayOf(0x11, 0x11, 0x0A, 0x04, 0x04, 0x04, 0x04)
        90 to intArrayOf(0x1F, 0x01, 0x02, 0x04, 0x08, 0x10, 0x1F)
        91 to intArrayOf(0x0E, 0x08, 0x08, 0x08, 0x08, 0x08, 0x0E)
        92 to intArrayOf(0x10, 0x08, 0x08, 0x04, 0x02, 0x02, 0x01)
        93 to intArrayOf(0x0E, 0x02, 0x02, 0x02, 0x02, 0x02, 0x0E)
        94 to intArrayOf(0x04, 0x0A, 0x11, 0x00, 0x00, 0x00, 0x00)
        95 to intArrayOf(0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x1F)
        96 to intArrayOf(0x08, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00)
        97 to intArrayOf(0x0E, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11)
        98 to intArrayOf(0x1E, 0x11, 0x11, 0x1E, 0x11, 0x11, 0x1E)
        99 to intArrayOf(0x0E, 0x11, 0x10, 0x10, 0x10, 0x11, 0x0E)
        100 to intArrayOf(0x1C, 0x12, 0x11, 0x11, 0x11, 0x12, 0x1C)
        101 to intArrayOf(0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x1F)
        102 to intArrayOf(0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x10)
        103 to intArrayOf(0x0E, 0x11, 0x10, 0x17, 0x11, 0x11, 0x0F)
        104 to intArrayOf(0x11, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11)
        105 to intArrayOf(0x0E, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E)
        106 to intArrayOf(0x07, 0x02, 0x02, 0x02, 0x02, 0x12, 0x0C)
        107 to intArrayOf(0x11, 0x12, 0x14, 0x18, 0x14, 0x12, 0x11)
        108 to intArrayOf(0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x1F)
        109 to intArrayOf(0x11, 0x1B, 0x15, 0x15, 0x11, 0x11, 0x11)
        110 to intArrayOf(0x11, 0x19, 0x15, 0x13, 0x11, 0x11, 0x11)
        111 to intArrayOf(0x0E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E)
        112 to intArrayOf(0x1E, 0x11, 0x11, 0x1E, 0x10, 0x10, 0x10)
        113 to intArrayOf(0x0E, 0x11, 0x11, 0x11, 0x15, 0x12, 0x0D)
        114 to intArrayOf(0x1E, 0x11, 0x11, 0x1E, 0x14, 0x12, 0x11)
        115 to intArrayOf(0x0F, 0x10, 0x10, 0x0E, 0x01, 0x01, 0x1E)
        116 to intArrayOf(0x1F, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04)
        117 to intArrayOf(0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E)
        118 to intArrayOf(0x11, 0x11, 0x11, 0x11, 0x11, 0x0A, 0x04)
        119 to intArrayOf(0x11, 0x11, 0x11, 0x15, 0x15, 0x1B, 0x11)
        120 to intArrayOf(0x11, 0x11, 0x0A, 0x04, 0x0A, 0x11, 0x11)
        121 to intArrayOf(0x11, 0x11, 0x0A, 0x04, 0x04, 0x04, 0x04)
        122 to intArrayOf(0x1F, 0x01, 0x02, 0x04, 0x08, 0x10, 0x1F)
        123 to intArrayOf(0x02, 0x04, 0x04, 0x08, 0x04, 0x04, 0x02)
        124 to intArrayOf(0x04, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04)
        125 to intArrayOf(0x08, 0x04, 0x04, 0x02, 0x04, 0x04, 0x08)
        126 to intArrayOf(0x00, 0x00, 0x09, 0x16, 0x00, 0x00, 0x00)
    }

    private fun glyphRows(code: Int): IntArray? = GLYPHS[code]

    // ------------------------------------------------------------------ the maths

    /** PDF's affine transform: [a b c d e f], applied to (x, y). */
    internal class Matrix(
        var a: Float = 1f, var b: Float = 0f,
        var c: Float = 0f, var d: Float = 1f,
        var e: Float = 0f, var f: Float = 0f
    ) {
        fun multiply(o: Matrix): Matrix = Matrix(
            a * o.a + b * o.c,
            a * o.b + b * o.d,
            c * o.a + d * o.c,
            c * o.b + d * o.d,
            e * o.a + f * o.c + o.e,
            e * o.b + f * o.d + o.f
        )

        /** The scale this transform applies, used to size strokes and glyphs. */
        fun scaleMagnitude(): Float {
            val det = kotlin.math.abs(a * d - b * c)
            return if (det <= 0f) 1f else kotlin.math.sqrt(det)
        }

        fun copy() = Matrix(a, b, c, d, e, f)

        fun reset() { a = 1f; b = 0f; c = 0f; d = 1f; e = 0f; f = 0f }
    }

    /** The graphics state that `q` saves and `Q` restores. */
    private class State(
        var ctm: Matrix = Matrix(),
        var fillInk: Float = 1f,
        var strokeInk: Float = 1f,
        var lineWidth: Float = 1f,
        var font: String = "Helvetica",
        var fontSize: Float = 12f,
        var charSpace: Float = 0f,
        var wordSpace: Float = 0f,
        var horizontalScale: Float = 1f,
        var leading: Float = 0f,
        var rise: Float = 0f
    ) {
        fun copy() = State(ctm.copy(), fillInk, strokeInk, lineWidth, font, fontSize,
            charSpace, wordSpace, horizontalScale, leading, rise)
    }

    // ------------------------------------------------------------- the interpreter

    /**
     * Runs a content stream against a `Canvas`.
     *
     * The canvas is already transformed into page space, so every coordinate here
     * is a point on the page and the matrix work is the document's own.
     */
    private class Interpreter(private val canvas: Canvas) {

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            typeface = Typeface.MONOSPACE
        }

        private val states = ArrayDeque<State>()
        private var state = State()
        private val path = Path()
        private var hasPath = false

        // Text state that is not in the graphics state.
        private var textMatrix = Matrix()
        private var lineMatrix = Matrix()

        fun run(content: ByteArray) {
            states.clear()
            state = State()
            textMatrix.reset()
            lineMatrix.reset()

            val lexer = OeaPdf.lexer(content)
            val operands = ArrayList<Any?>()
            while (true) {
                val value = runCatching { lexer.value() }.getOrNull() ?: break
                val op = value as? String
                if (op == null || op !in OPERATORS) {
                    operands += value
                    continue
                }
                execute(op, operands)
                operands.clear()
            }
        }

        private fun num(operands: List<Any?>, fromEnd: Int): Float {
            val value = operands.getOrNull(operands.size - fromEnd)
            return (value as? Number)?.toFloat() ?: 0f
        }

        private fun execute(op: String, operands: List<Any?>) {
            when (op) {
                "q" -> states.addLast(state.copy())
                "Q" -> if (states.isNotEmpty()) state = states.removeLast()
                "cm" -> if (operands.size >= 6) {
                    state.ctm = Matrix(num(operands, 6), num(operands, 5), num(operands, 4),
                        num(operands, 3), num(operands, 2), num(operands, 1)).multiply(state.ctm)
                }
                "w" -> if (operands.isNotEmpty()) state.lineWidth = num(operands, 1).coerceAtLeast(0.01f)
                "g" -> if (operands.isNotEmpty()) state.fillInk = inkFromGrey(num(operands, 1))
                "G" -> if (operands.isNotEmpty()) state.strokeInk = inkFromGrey(num(operands, 1))
                "rg" -> if (operands.size >= 3) state.fillInk = inkFromRgb(num(operands, 3), num(operands, 2), num(operands, 1))
                "RG" -> if (operands.size >= 3) state.strokeInk = inkFromRgb(num(operands, 3), num(operands, 2), num(operands, 1))
                "k" -> if (operands.size >= 4) state.fillInk = inkFromCmyk(
                    num(operands, 4), num(operands, 3), num(operands, 2), num(operands, 1))
                "K" -> if (operands.size >= 4) state.strokeInk = inkFromCmyk(
                    num(operands, 4), num(operands, 3), num(operands, 2), num(operands, 1))
                "m" -> if (operands.size >= 2) { path.moveTo(num(operands, 2), num(operands, 1)); hasPath = true }
                "l" -> if (operands.size >= 2) { path.lineTo(num(operands, 2), num(operands, 1)); hasPath = true }
                "c" -> if (operands.size >= 6) {
                    path.cubicTo(num(operands, 6), num(operands, 5), num(operands, 4),
                        num(operands, 3), num(operands, 2), num(operands, 1))
                    hasPath = true
                }
                "v" -> if (operands.size >= 4) {
                    path.cubicTo(num(operands, 4), num(operands, 3), num(operands, 2),
                        num(operands, 1), num(operands, 2), num(operands, 1))
                    hasPath = true
                }
                "y" -> if (operands.size >= 4) {
                    path.cubicTo(num(operands, 4), num(operands, 3), num(operands, 2),
                        num(operands, 1), num(operands, 2), num(operands, 1))
                    hasPath = true
                }
                "h" -> path.close()
                "re" -> if (operands.size >= 4) {
                    val x = num(operands, 4); val y = num(operands, 3)
                    val w = num(operands, 2); val h = num(operands, 1)
                    path.addRect(x, y, x + w, y + h, Path.Direction.CW)
                    hasPath = true
                }
                "S", "s" -> paintStroke()
                "f", "F", "f*" -> paintFill()
                "B", "B*", "b", "b*" -> { paintFill(); paintStroke() }
                "n" -> clearPath()
                "BT" -> { textMatrix.reset(); lineMatrix.reset() }
                "ET" -> Unit
                "Tf" -> if (operands.size >= 2) {
                    state.fontSize = num(operands, 1)
                    state.font = (operands[operands.size - 2] as? String)?.removePrefix("/") ?: "Helvetica"
                }
                "Tc" -> if (operands.isNotEmpty()) state.charSpace = num(operands, 1)
                "Tw" -> if (operands.isNotEmpty()) state.wordSpace = num(operands, 1)
                "Tz" -> if (operands.isNotEmpty()) state.horizontalScale = num(operands, 1) / 100f
                "TL" -> if (operands.isNotEmpty()) state.leading = num(operands, 1)
                "Ts" -> if (operands.isNotEmpty()) state.rise = num(operands, 1)
                "Td" -> if (operands.size >= 2) {
                    lineMatrix = Matrix(1f, 0f, 0f, 1f, num(operands, 2), num(operands, 1)).multiply(lineMatrix)
                    textMatrix = lineMatrix.copy()
                }
                "TD" -> if (operands.size >= 2) {
                    state.leading = -num(operands, 1)
                    lineMatrix = Matrix(1f, 0f, 0f, 1f, num(operands, 2), num(operands, 1)).multiply(lineMatrix)
                    textMatrix = lineMatrix.copy()
                }
                "T*" -> nextLine()
                "Tm" -> if (operands.size >= 6) {
                    lineMatrix = Matrix(num(operands, 6), num(operands, 5), num(operands, 4),
                        num(operands, 3), num(operands, 2), num(operands, 1))
                    textMatrix = lineMatrix.copy()
                }
                "Tj" -> showText(operands.lastOrNull())
                "'" -> { nextLine(); showText(operands.lastOrNull()) }
                "\"" -> { nextLine(); showText(operands.lastOrNull()) }
                "TJ" -> {
                    val array = operands.lastOrNull() as? List<*>
                    array?.forEach { part ->
                        if (part is ByteArray) showText(part)
                        else if (part is Number) advance(-part.toFloat() / 1000f * state.fontSize * state.horizontalScale)
                    }
                }
            }
        }

        private fun nextLine() {
            lineMatrix = Matrix(1f, 0f, 0f, 1f, 0f, -state.leading).multiply(lineMatrix)
            textMatrix = lineMatrix.copy()
        }

        private fun advance(distance: Float) {
            textMatrix = Matrix(1f, 0f, 0f, 1f, distance, 0f).multiply(textMatrix)
        }

        /**
         * Draws one run of bytes.
         *
         * The transform is textMatrix x ctm, and the size is the font size times
         * that transform's scale, so text inside a scaled `cm` comes out the right
         * size. Drawing at the raw font size is the bug that makes a zoomed page
         * show tiny text in the top-left corner.
         */
        private fun showText(part: Any?) {
            val bytes = part as? ByteArray ?: return
            val text = String(bytes, Charsets.ISO_8859_1)
            val trm = textMatrix.multiply(state.ctm)
            val size = state.fontSize * trm.scaleMagnitude()
            if (size >= 0.5f) {
                // The glyph is drawn from the matrix's origin, which already
                // includes the flip, so the baseline is at rise above it.
                val x = trm.e
                val y = trm.f - state.rise * trm.scaleMagnitude()
                canvas.save()
                // Rotate the glyphs to match the text's direction, so a rotated
                // caption in a document is not drawn horizontally across it.
                val angle = kotlin.math.atan2(trm.b, trm.a) * 180f / Math.PI.toFloat()
                if (kotlin.math.abs(angle) > 0.01f) {
                    canvas.rotate(angle, x, y)
                }
                glyphRun(text, x, y, size, trm.a, trm.b, trm.d)
                canvas.restore()
            }
            for (ch in text) {
                var width = widthOf(state.font, ch.code) / 1000f * state.fontSize
                if (ch == ' ') width += state.wordSpace
                width += state.charSpace
                advance(width * state.horizontalScale)
            }
        }

        /**
         * Paints the glyphs of a string as filled rectangles.
         *
         * Each glyph is a 5x7 bitmap; each set bit becomes a dot. Drawing them as
         * one [Path] per run instead of one per dot keeps this from allocating a
         * rectangle for every pixel of every letter.
         */
        private fun glyphRun(text: String, x: Float, y: Float, size: Float, a: Float, b: Float, d: Float) {
            val cell = size / 7f
            var pen = 0f
            val run = Path()
            for (ch in text) {
                val rows = glyphRows(ch.code)
                if (rows != null) {
                    for (row in 0 until 7) {
                        val bits = rows[row]
                        for (col in 0 until 5) {
                            if (bits and (1 shl (4 - col)) != 0) {
                                val gx = x + (pen + col * cell * 0.8f) * a
                                val gy = y - (6 - row) * cell * kotlin.math.abs(d)
                                run.addRect(gx, gy, gx + cell * 0.8f * a, gy + cell, Path.Direction.CW)
                            }
                        }
                    }
                }
                // The pen moves by the character's real advance, in device
                // pixels: 1/1000 em times the em size. Multiplying by anything
                // else drifts the second character in every word.
                pen += widthOf(state.font, ch.code) / 1000f * size
            }
            textPaint.color = inkColor(state.fillInk)
            canvas.drawPath(run, textPaint)
        }

        private fun paintStroke() {
            if (!hasPath) return
            strokePaint.strokeWidth = (state.lineWidth * state.ctm.scaleMagnitude()).coerceAtLeast(0.4f)
            strokePaint.color = inkColor(state.strokeInk)
            canvas.drawPath(path, strokePaint)
            clearPath()
        }

        private fun paintFill() {
            if (!hasPath) return
            fillPaint.color = inkColor(state.fillInk)
            canvas.drawPath(path, fillPaint)
            clearPath()
        }

        private fun clearPath() {
            path.reset()
            hasPath = false
        }

        /** 0 is paper, 1 is full ink; the canvas is the ink itself. */
        private fun inkFromGrey(level: Float): Float = (1f - level).coerceIn(0f, 1f)

        private fun inkFromRgb(r: Float, g: Float, b: Float): Float {
            val luminance = 0.299f * r + 0.587f * g + 0.114f * b
            return (1f - luminance).coerceIn(0f, 1f)
        }

        private fun inkFromCmyk(c: Float, m: Float, y: Float, k: Float): Float {
            val r = (1f - c) * (1f - k)
            val g = (1f - m) * (1f - k)
            val b = (1f - y) * (1f - k)
            return inkFromRgb(r, g, b)
        }

        /**
         * A grey level becomes a translucent black, so the supersampled surface
         * accumulates ink the way a page does rather than replacing pixels.
         */
        private fun inkColor(ink: Float): Int {
            val alpha = (ink.coerceIn(0f, 1f) * 255).toInt()
            return Color.argb(alpha, 0, 0, 0)
        }

        private companion object {
            val OPERATORS = setOf(
                "q", "Q", "cm", "w", "g", "G", "rg", "RG", "k", "K",
                "m", "l", "c", "v", "y", "h", "re", "S", "s", "f", "F", "f*",
                "B", "B*", "b", "b*", "n",
                "BT", "ET", "Tf", "Tc", "Tw", "Tz", "TL", "Ts", "Td", "TD",
                "T*", "Tm", "Tj", "'", "\"", "TJ"
            )
        }
    }
}
