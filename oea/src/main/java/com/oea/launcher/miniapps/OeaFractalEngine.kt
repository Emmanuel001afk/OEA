package com.oea.launcher.miniapps

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The escape-time renderer behind the calculator's Fractal mode.
 *
 * This is deliberately a **separate** engine from [OeaCalcEngine]. A curve plot is
 * `y = f(x)` evaluated at a point; a fractal is a point iterated tens of millions of
 * times and coloured by *how long it took to escape*, or by what the orbit did while it
 * never did. Folding one into the other is how you get a function plotter that is bad
 * at plots and a fractal renderer that is bad at fractals.
 *
 * What it does share with the calculator is the thing that matters to the user: the
 * formulas are read by the same parser, so the iteration is written the way a
 * mathematician writes it, and anything the keypad or the graph can type can go in it.
 *
 * ## The complex functions
 *
 * A complex value here is a pair of doubles on the stack. Every function in
 * [VOCABULARY] takes and returns complex numbers, so `z² + c` really is the square of a
 * complex number. That matters: `z^2` on a complex number is not `|z|² + c`, and a
 * renderer that fakes one with the other draws something that looks like a Mandelbrot
 * and is not one.
 *
 * `|z|` and `arg(z)` deliberately return a **real** number (the imaginary part is 0),
 * because they are the bridge between the two worlds: `|z|²` in an iteration is what
 * makes a burning-ship or a Phoenix variant, and it only works if `|z|` is usable as a
 * magnitude.
 *
 * ## Cost
 *
 * A full screen is a few hundred thousand pixels × up to a few thousand iterations. The
 * whole per-pixel loop here is written to allocate nothing: no complex objects, no
 * throwing, no string work. That is what makes it usable in a launcher on a phone, and
 * it is why [render] takes callbacks for the row and the cancellation check rather than
 * building anything itself.
 */
internal object OeaFractalEngine {

    // ------------------------------------------------------------- the complex stack

    /**
     * The interpreter's working state.
     *
     * [re] and [im] are the value stack: index 0 is the top. Every [VOCABULARY] entry
     * pops what it consumes and pushes what it returns. [depth] is a hard ceiling as
     * well as a check — a pathological formula cannot grow the array.
     */
    private const val STACK = 32

    /**
     * The functions a formula may use.
     *
     * Order matters only for `startsWith` matching where one name is a prefix of
     * another; this list is used with an explicit length check per name, and the
     * longest names come first for the same reason as the scalar vocabulary.
     */
    private val VOCABULARY = listOf(
        "cosec", "asinh", "acosh", "atanh", "conj", "sqrt", "cabs", "sinh", "cosh",
        "tanh", "asin", "acos", "atan", "csc", "sec", "cot", "arg", "log", "exp",
        "sin", "cos", "tan", "sqr", "abs", "inv", "abs2", "re", "im"
    ).sortedByDescending { it.length }

    /**
     * One iteration step: evaluate [formula] starting from `z = (zr, zi)` with `c` and
     * `p` constant for the whole image.
     *
     * Returns false when the formula cannot be read — the caller then abandons the
     * render rather than drawing a picture of a formula nobody asked for.
     *
     * The escape test is `|z|² > bail²`, squared so no square root is needed per
     * iteration. [out] receives the new z, and [iterations] the number of steps taken,
     * which is what the colouring is made of.
     *
     * [converge] inverts the question, for the Newton presets. Newton's method does not
     * run away from a root, it *falls into* one — the roots of `z³ = 1` all sit at
     * `|z| = 1`, so no orbit ever exceeds a bail of 4 and an escape test would paint the
     * entire plane as "inside". The interesting quantity there is how *fast* it settles,
     * so an orbit that has stopped moving reports the step it stopped on, in exactly the
     * same packed form an escaping orbit does. The channel is the same; only the
     * interpretation differs, which keeps [colour] and the whole UI unchanged.
     *
     * "Stopped moving" is deliberately measured as `|z_next − z|`, not `|z|`: the roots of
     * `z³ = 1` are at distance 1 from the origin, so a proximity-to-zero test would call
     * every orbit unconverged and paint the whole picture flat. It is also the test a
     * Newton iteration actually implies — a step of zero size *is* a solved equation,
     * whatever the root happens to be.
     */
    fun iterate(
        formula: String,
        zr0: Double,
        zi0: Double,
        cr: Double,
        ci: Double,
        pr: Double,
        pi: Double,
        maxIterations: Int,
        bail: Double,
        converge: Boolean = false
    ): Long {
        // Compiling here would put a parse back on the per-pixel path, which is the
        // defect this whole path exists to avoid; see [iterateCompiled].
        val program = OeaFractalProgram.compile(formula) ?: return NOT_READABLE
        return iterateCompiled(
            program, zr0, zi0, cr, ci, pr, pi, maxIterations, bail, converge,
            scratch = DoubleArray(program.maxDepth.coerceAtLeast(2) + 2),
            out = DoubleArray(2)
        )
    }

    /**
     * One orbit, evaluated through an already-compiled [program].
     *
     * This is the hot path: [render] compiles once and calls this per pixel, so a step
     * is a walk over a `DoubleArray` with no allocation and no parsing. [scratch] and
     * [out] are caller-owned and reused, which is what keeps a 745,200-pixel image off
     * the allocation path entirely.
     */
    fun iterateCompiled(
        program: OeaFractalProgram,
        zr0: Double,
        zi0: Double,
        cr: Double,
        ci: Double,
        pr: Double,
        pi: Double,
        maxIterations: Int,
        bail: Double,
        converge: Boolean,
        scratch: DoubleArray,
        out: DoubleArray
    ): Long {
        var zr = zr0
        var zi = zi0
        val bail2 = bail * bail
        var iteration = 0
        while (iteration < maxIterations) {
            val ok = try {
                program.step(scratch, zr, zi, cr, ci, pr, pi, out)
            } catch (_: OeaFractalProgram.Pole) {
                // The orbit left through a pole. Escaped, at this iteration.
                return escapedCode(iteration + 1, zr, zi)
            }
            if (!ok) return NOT_READABLE
            val movedR = out[0] - zr
            val movedI = out[1] - zi
            zr = out[0]
            zi = out[1]
            if (!zr.isFinite() || !zi.isFinite()) {
                // Overflow is an escape: the orbit ran away, and pretending otherwise
                // would colour the whole outside of the set as if it were inside.
                return escapedCode(iteration + 1, zr, zi)
            }
            if (converge) {
                // Settled: the step stopped moving, so the equation is solved here.
                if (movedR * movedR + movedI * movedI < CONVERGED) return settledCode(iteration + 1)
            } else if (zr * zr + zi * zi > bail2) {
                return escapedCode(iteration + 1, zr, zi)
            }
            iteration++
        }
        return insideCode(zr, zi)
    }

    /** Sentinel: the formula could not be evaluated. Distinguishable from every orbit. */
    const val NOT_READABLE = -1L

    /**
     * The arithmetic hit a pole: a division by zero, `inv(0)`, `log` of zero at a negative
     * power, the pole of `tan`.
     *
     * This is deliberately **not** the same thing as an unreadable formula, and the
     * difference is not pedantry. Newton's method on `z³ − 1` is divided by `sqr(z)*3`,
     * which is zero exactly at `z = 0` — one pixel of a perfectly good picture. Treating
     * that as a syntax error would throw the whole image away to punish a single point.
     * A pole means the orbit went to infinity, which is an escape, which the colouring
     * already knows how to draw.
     */
    private class Escaped : RuntimeException() {
        override fun fillInStackTrace(): Throwable = this
    }

    /**
     * An escaped orbit, packed as a negative value.
     *
     * Packing keeps [iterate] allocation-free and lets the caller tell the three
     * outcomes apart in one `Long`: negative and not [NOT_READABLE] is an escape (with
     * the smooth-iteration numerator and the final angle), 0 and above is an orbit that
     * never escaped, and [NOT_READABLE] is a broken formula.
     */
    private fun escapedCode(iteration: Int, zr: Double, zi: Double): Long {
        // Smooth colouring: the fractional escape count removes the banding that makes
        // a low iteration cap look like a contour map. log2 of the magnitude is the
        // standard correction and costs one log per escaped pixel, not per iteration.
        val magnitude = sqrt(zr * zr + zi * zi)
        val smooth = iteration - log2(ln(magnitude.coerceAtLeast(1.0000001)).coerceAtLeast(1e-9))
        val angle = atan2(zi, zr)
        // 21 bits each: enough resolution for a phone screen at any zoom.
        val n = (smooth.coerceIn(0.0, 65535.0) * SMOOTH_SCALE).toLong().coerceIn(0L, 0x1FFFFF)
        val a = (((angle / PI + 1.0) / 2.0) * 0x3FFFFF).toLong().coerceIn(0L, 0x3FFFFF)
        return -(n * 0x400000L + a + 1L)
    }

    /** How small a step counts as "solved". A squared distance, like the escape test. */
    private const val CONVERGED = 1e-14

    /**
     * A Newton orbit that reached a root on [iteration], packed the way an escape is.
     *
     * `smooth` is stored in the same *512 scale [escapedCode] uses, and the angle bits are
     * zero because a converged orbit has no interesting direction.
     */
    private fun settledCode(iteration: Int): Long {
        val n = (iteration.toLong() * SMOOTH_SCALE.toLong()).coerceIn(0L, 0x1FFFFFL)
        return -(n * 0x400000L + 1L)
    }

    /** An orbit that stayed bounded: 0 means "inside", and carries the final angle. */
    private fun insideCode(zr: Double, zi: Double): Long {
        val angle = atan2(zi, zr)
        return (((angle / PI + 1.0) / 2.0) * 0x3FFFFF).toLong().coerceIn(0L, 0x3FFFFF) + INSIDE
    }

    private const val INSIDE = 0x400000L

    /**
     * The smooth escape count of a packed code, in iterations.
     *
     * Fractional on purpose — that is the whole point of smooth colouring — and the
     * division by [SMOOTH_SCALE] is not optional: [escapedCode] stores the count in
     * 512ths, so reading it back without undoing that reports an escape as happening
     * hundreds of times too late. Every pixel then saturates at the top of the ramp and
     * the picture collapses to one flat colour, which is the failure this division
     * exists to prevent.
     */
    fun smoothCount(code: Long): Double = if (code >= 0L) 0.0 else ((-code - 1L) / 0x400000L) / SMOOTH_SCALE

    /** Sub-iteration precision stored in a packed code. */
    private const val SMOOTH_SCALE = 512.0

    /** True when the packed code says the orbit never escaped. */
    fun isInside(code: Long): Boolean = code >= INSIDE

    /**
     * One step of the formula, returning `[re, im]`.
     *
     * A small recursive-descent interpreter over the complex stack. It is written out
     * rather than shared with [OeaCalcEngine]'s scalar parser because every operator
     * here means something different on a pair of doubles: `*` is complex
     * multiplication, `^` is a complex power, and `<`/`>` are not meaningful at all.
     */
    fun evaluate(
        formula: String,
        zr: Double,
        zi: Double,
        cr: Double,
        ci: Double,
        pr: Double,
        pi: Double
    ): DoubleArray? {
        // A tiny stack machine, allocated only when a formula actually needs it.
        val stack = Array(4) { DoubleArray(STACK) }
        val context = Machine(stack, zr, zi, cr, ci, pr, pi)
        // The result is at index 1, not 0. push() increments depth before storing, so a
        // well-formed formula - exactly one value left - left it in slot 1 and slot 0 was
        // never written. This returned 0.0 for every formula that evaluated successfully,
        // which is why the only caller, OeaFractalProgramTest, could compare it against
        // the compiled path and fail on all of them.
        return if (context.evaluate(formula)) doubleArrayOf(stack[0][1], stack[1][1]) else null
    }

    /** The stack and the constants; one is made per iteration, which is unavoidable. */
    private class Machine(
        val values: Array<DoubleArray>,
        val zr: Double,
        val zi: Double,
        val cr: Double,
        val ci: Double,
        val pr: Double,
        val pi: Double
    ) {
        private var depth = 0

        /**
         * The argument of `r + i·i`, with the branch cut placed as complex analysis
         * places it.
         *
         * This exists because `atan2(-0.0, -1.0)` is −π while `atan2(+0.0, -1.0)` is +π,
         * and the difference is not academic here. Negating a real number produces a
         * *negative zero* imaginary part — `-1` is stored as `(-1.0, -0.0)` — so without
         * this, `sqrt(-1)` came out as −i, `log(-1)` as −iπ and `arg(-1)` as −π: every
         * one of them the wrong side of the cut. In a renderer that means half a picture
         * mirrored, because a branch discontinuity is drawn as a seam where the colours
         * jump.
         *
         * A zero imaginary part means "on the real axis", where the principal branch has
         * to agree with the real function: the argument of a negative real is +π.
         *
         * The parameters are **(imaginary, real)**, the same order as [atan2] and not the
         * `(re, im)` order used everywhere else in this file. That is deliberate: every
         * call site used to be `atan2(y, x)` and the whole point of introducing this
         * function was to change as little as possible while fixing the cut.
         */
        private fun principalAngle(imaginary: Double, real: Double): Double = when {
            imaginary == 0.0 && real < 0.0 -> PI
            imaginary == 0.0 -> 0.0
            else -> atan2(imaginary, real)
        }

        private fun push(r: Double, i: Double) {
            // A formula that pushes more than STACK is a runaway, not a picture.
            if (depth >= STACK - 1) throw Unsupported()
            depth++
            values[0][depth] = r
            values[1][depth] = i
        }

        private fun pop() {
            if (depth <= 0) throw Unsupported()
            depth--
        }

        fun evaluate(text: String): Boolean = try {
            depth = 0
            expression(Tape(text))
            // Exactly one value left is the only well-formed outcome.
            depth == 1
        } catch (_: Unsupported) {
            false
        } catch (pole: Escaped) {
            // Not a syntax fault: hand it to the caller as an escape.
            throw pole
        } catch (_: Throwable) {
            false
        }

        /** Signals "this formula is not something we can evaluate" without throwing one. */
        private class Unsupported : RuntimeException() {
            init {
                // No stack trace: this is control flow on a per-pixel path.
            }

            override fun fillInStackTrace(): Throwable = this
        }

        /** A cursor over the formula text. */
        private class Tape(val text: String) {
            var at = 0
            fun atEnd() = at >= text.length
            fun peek(): Char = if (at < text.length) text[at] else '\u0000'
            fun take(): Char = text[at++]
            fun skipSpaces() {
                while (at < text.length && text[at].isWhitespace()) at++
            }
            fun looking(name: String): Boolean =
                text.startsWith(name, at) &&
                    // A name is only a name when it is not the start of a longer one.
                    (at + name.length >= text.length || !text[at + name.length].isLetter())
        }

        // ---------------------------------------------------------------- grammar

        private fun expression(tape: Tape) {
            term(tape)
            while (true) {
                tape.skipSpaces()
                when (tape.peek()) {
                    '+' -> {
                        tape.take()
                        term(tape)
                        val ar = values[0][depth]; val ai = values[1][depth]; pop()
                        values[0][depth] += ar; values[1][depth] += ai
                    }
                    '-' -> {
                        tape.take()
                        term(tape)
                        val ar = values[0][depth]; val ai = values[1][depth]; pop()
                        values[0][depth] -= ar; values[1][depth] -= ai
                    }
                    else -> return
                }
            }
        }

        private fun term(tape: Tape) {
            unary(tape)
            while (true) {
                tape.skipSpaces()
                when (tape.peek()) {
                    '*' -> {
                        tape.take()
                        unary(tape)
                        val br = values[0][depth]; val bi = values[1][depth]; pop()
                        complexMultiply(br, bi)
                    }
                    '/' -> {
                        tape.take()
                        unary(tape)
                        val br = values[0][depth]; val bi = values[1][depth]; pop()
                        complexDivide(br, bi)
                    }
                    else -> return
                }
            }
        }

        private fun unary(tape: Tape) {
            tape.skipSpaces()
            if (tape.peek() == '-') {
                tape.take()
                unary(tape)
                values[0][depth] = -values[0][depth]
                values[1][depth] = -values[1][depth]
                return
            }
            if (tape.peek() == '+') {
                tape.take()
                unary(tape)
                return
            }
            power(tape)
        }

        /**
         * `base ^ exponent`.
         *
         * An integer exponent is done by repeated squaring on the complex pair, which is
         * exact-ish and fast — `z^2` and `z^3` are the overwhelming majority of formulas
         * and deserve to be cheap. Anything else goes through `exp(w·ln z)`, which is the
         * principal branch and is what a complex calculator means by a general power.
         */
        private fun power(tape: Tape) {
            primary(tape)
            tape.skipSpaces()
            if (tape.peek() != '^') return
            tape.take()
            unary(tape)
            val er = values[0][depth]; val ei = values[1][depth]; pop()
            val bd = values[0][depth]; val bi = values[1][depth]
            val whole = ei == 0.0 && abs(er) < 1e6 && er == floor(er)
            if (whole) {
                complexPower(bd, bi, er.toInt())
            } else {
                complexPowerGeneral(bd, bi, er, ei)
            }
        }

        private fun primary(tape: Tape) {
            tape.skipSpaces()
            val c = tape.peek()
            if (c == '(') {
                tape.take()
                expression(tape)
                tape.skipSpaces()
                if (tape.peek() != ')') throw Unsupported()
                tape.take()
                return
            }
            // `|z|` is the modulus; `|` on its own is not an operator here.
            //
            // Inside the bars is a full expression, not a single primary: `|z + c|` is
            // the modulus of the sum, and reading only a primary made the interpreter
            // reject it after `z` and give up on the `+`. The bars are their own
            // delimiter, so the expression stops at the closing `|` by itself.
            if (c == '|') {
                tape.take()
                expression(tape)
                val r = values[0][depth]; val i = values[1][depth]
                values[0][depth] = sqrt(r * r + i * i)
                values[1][depth] = 0.0
                tape.skipSpaces()
                if (tape.peek() != '|') throw Unsupported()
                tape.take()
                return
            }
            for (name in VOCABULARY) {
                if (!tape.looking(name)) continue
                // A bare letter that starts a *function* is a function call; `c`, `z`,
                // `i` and `e` are values and have no bracket.
                if (name.length == 1) continue
                tape.at += name.length
                tape.skipSpaces()
                if (tape.peek() != '(') throw Unsupported()
                tape.take()
                expression(tape)
                tape.skipSpaces()
                if (tape.peek() != ')') throw Unsupported()
                tape.take()
                apply(name)
                return
            }
            when {
                c == 'z' -> { tape.take(); push(zr, zi) }
                c == 'c' -> { tape.take(); push(cr, ci) }
                c == 'p' -> { tape.take(); push(pr, pi) }
                c == 'i' -> { tape.take(); push(0.0, 1.0) }
                c == 'e' -> { tape.take(); push(kotlin.math.E, 0.0) }
                c == 'π' -> { tape.take(); push(PI, 0.0) }
                c.isDigit() || c == '.' -> {
                    val start = tape.at
                    while (!tape.atEnd() && (tape.peek().isDigit() || tape.peek() == '.')) tape.take()
                    val value = tape.text.substring(start, tape.at).toDoubleOrNull() ?: throw Unsupported()
                    push(value, 0.0)
                }
                else -> throw Unsupported()
            }
        }

        // ------------------------------------------------------------ the arithmetic

        private fun complexMultiply(br: Double, bi: Double) {
            val ar = values[0][depth]; val ai = values[1][depth]
            values[0][depth] = ar * br - ai * bi
            values[1][depth] = ar * bi + ai * br
        }

        private fun complexDivide(br: Double, bi: Double) {
            val denominator = br * br + bi * bi
            if (denominator == 0.0) throw Escaped()
            val ar = values[0][depth]; val ai = values[1][depth]
            values[0][depth] = (ar * br + ai * bi) / denominator
            values[1][depth] = (ai * br - ar * bi) / denominator
        }

        private fun complexPower(bd: Double, bi: Double, exponent: Int) {
            val negative = exponent < 0
            var n = if (negative) -exponent else exponent
            var rr = 1.0
            var ri = 0.0
            var xr = bd
            var xi = bi
            while (n > 0) {
                if (n and 1 == 1) {
                    val t = rr * xr - ri * xi
                    ri = rr * xi + ri * xr
                    rr = t
                }
                val t = xr * xr - xi * xi
                xi = 2 * xr * xi
                xr = t
                n = n shr 1
            }
            if (negative) {
                val denominator = rr * rr + ri * ri
                if (denominator == 0.0) throw Escaped()
                values[0][depth] = rr / denominator
                values[1][depth] = -ri / denominator
            } else {
                values[0][depth] = rr
                values[1][depth] = ri
            }
        }

        private fun complexPowerGeneral(br: Double, bi: Double, er: Double, ei: Double) {
            // a^b = exp(b · ln a); for a == 0 and a real exponent, the answer is 0.
            if (br == 0.0 && bi == 0.0) {
                values[0][depth] = if (er > 0) 0.0 else if (er == 0.0) 1.0 else throw Escaped()
                values[1][depth] = 0.0
                return
            }
            val logR = ln(sqrt(br * br + bi * bi))
            val logI = principalAngle(bi, br)
            // b · ln a, complex multiplication.
            val mr = er * logR - ei * logI
            val mi = er * logI + ei * logR
            val e = kotlin.math.exp(mr)
            values[0][depth] = e * cos(mi)
            values[1][depth] = e * sin(mi)
        }

        // ------------------------------------------------------------- the functions

        private fun apply(name: String) {
            val r = values[0][depth]
            val i = values[1][depth]
            when (name) {
                "sqr" -> { values[0][depth] = r * r - i * i; values[1][depth] = 2 * r * i }
                "cabs", "abs" -> { values[0][depth] = sqrt(r * r + i * i); values[1][depth] = 0.0 }
                "abs2" -> { values[0][depth] = r * r + i * i; values[1][depth] = 0.0 }
                "re" -> values[1][depth] = 0.0
                "im" -> { values[0][depth] = i; values[1][depth] = 0.0 }
                "arg" -> { values[0][depth] = principalAngle(i, r); values[1][depth] = 0.0 }
                "conj" -> values[1][depth] = -i
                "inv" -> {
                    val d = r * r + i * i
                    if (d == 0.0) throw Escaped()
                    values[0][depth] = r / d
                    values[1][depth] = -i / d
                }
                "sqrt" -> {
                    // The principal root, written so it stays stable on the negative
                    // real axis where the naive formula loses all its precision.
                    val m = sqrt(sqrt(r * r + i * i))
                    val theta = principalAngle(i, r) / 2.0
                    values[0][depth] = m * cos(theta)
                    values[1][depth] = m * sin(theta)
                }
                "exp" -> {
                    val e = kotlin.math.exp(r)
                    values[0][depth] = e * cos(i)
                    values[1][depth] = e * sin(i)
                }
                "log" -> {
                    values[0][depth] = ln(sqrt(r * r + i * i))
                    values[1][depth] = principalAngle(i, r)
                }
                // sin(x+iy) = sin x cosh y + i cos x sinh y
                "sin" -> {
                    values[0][depth] = sin(r) * kotlin.math.cosh(i)
                    values[1][depth] = cos(r) * kotlin.math.sinh(i)
                }
                // cos(x+iy) = cos x cosh y - i sin x sinh y
                "cos" -> {
                    values[0][depth] = cos(r) * kotlin.math.cosh(i)
                    values[1][depth] = -sin(r) * kotlin.math.sinh(i)
                }
                "tan" -> {
                    val d = cos(2 * r) + kotlin.math.cosh(2 * i)
                    if (d == 0.0) throw Escaped()
                    values[0][depth] = sin(2 * r) / d
                    values[1][depth] = kotlin.math.sinh(2 * i) / d
                }
                "sinh" -> {
                    values[0][depth] = kotlin.math.sinh(r) * cos(i)
                    values[1][depth] = kotlin.math.cosh(r) * sin(i)
                }
                "cosh" -> {
                    values[0][depth] = kotlin.math.cosh(r) * cos(i)
                    values[1][depth] = kotlin.math.sinh(r) * sin(i)
                }
                "tanh" -> {
                    val d = kotlin.math.cosh(2 * r) + cos(2 * i)
                    if (d == 0.0) throw Escaped()
                    values[0][depth] = kotlin.math.sinh(2 * r) / d
                    values[1][depth] = sin(2 * i) / d
                }
                // asin(z) = -i ln(iz + sqrt(1 - z²)); acos from it, atan likewise.
                "asin" -> {
                    val ar = 1 - (r * r - i * i)
                    val ai = -(2 * r * i)
                    val sr = sqrtOf(ar, ai)
                    // i·z = (-i, r)
                    val ur = -i + sr.first
                    val ui = r + sr.second
                    val lr = ln(sqrt(ur * ur + ui * ui))
                    val li = principalAngle(ui, ur)
                    // -i · ln(...) = (li, -lr)
                    values[0][depth] = li
                    values[1][depth] = -lr
                }
                "acos" -> {
                    apply("asin")
                    values[0][depth] = PI / 2 - values[0][depth]
                    values[1][depth] = -values[1][depth]
                }
                "atan" -> {
                    // atan(z) = (i/2) ln((i+z)/(i-z))
                    val nr = r; val ni = 1 + i
                    val dr = -r; val di = 1 - i
                    val denominator = dr * dr + di * di
                    if (denominator == 0.0) throw Escaped()
                    val qr = (nr * dr + ni * di) / denominator
                    val qi = (ni * dr - nr * di) / denominator
                    val lr = ln(sqrt(qr * qr + qi * qi))
                    val li = principalAngle(qi, qr)
                    // (i/2)·(lr + i·li) = (-li/2, lr/2)
                    values[0][depth] = -li / 2
                    values[1][depth] = lr / 2
                }
                // The three reciprocals, by their definitions and not by a power:
                // sec = 1/cos, csc = 1/sin, cot = cos/sin. Written out so a pole is a
                // genuine division by zero rather than a huge number dressed as one.
                "sec" -> { apply("cos"); reciprocal() }
                "csc", "cosec" -> { apply("sin"); reciprocal() }
                "cot" -> {
                    // cos/sin, with cos computed first and held while sin replaces it.
                    val cosR = cos(r) * kotlin.math.cosh(i)
                    val cosI = -sin(r) * kotlin.math.sinh(i)
                    apply("sin")
                    val sinR = values[0][depth]
                    val sinI = values[1][depth]
                    values[0][depth] = cosR
                    values[1][depth] = cosI
                    complexDivide(sinR, sinI)
                }
                // The inverse hyperbolics: asinh(z) = ln(z + sqrt(z² + 1)), and the other
                // two from the logarithm identities every complex analysis text uses.
                "asinh" -> {
                    val sr = sqrtOf(r * r - i * i + 1, 2 * r * i)
                    val ur = r + sr.first
                    val ui = i + sr.second
                    values[0][depth] = ln(sqrt(ur * ur + ui * ui))
                    values[1][depth] = principalAngle(ui, ur)
                }
                "acosh" -> {
                    // acosh(z) = ln(z + sqrt(z-1)·sqrt(z+1)), the branch-safe form.
                    val ar = sqrtOf(r - 1, i)
                    val br = sqrtOf(r + 1, i)
                    val qr = ar.first * br.first - ar.second * br.second
                    val qi = ar.first * br.second + ar.second * br.first
                    val ur = r + qr
                    val ui = i + qi
                    values[0][depth] = ln(sqrt(ur * ur + ui * ui))
                    values[1][depth] = principalAngle(ui, ur)
                }
                "atanh" -> {
                    // atanh(z) = ½ ln((1+z)/(1-z))
                    val nr = 1 + r
                    val ni = i
                    val dr = 1 - r
                    val di = -i
                    val denominator = dr * dr + di * di
                    if (denominator == 0.0) throw Escaped()
                    val qr = (nr * dr + ni * di) / denominator
                    val qi = (ni * dr - nr * di) / denominator
                    values[0][depth] = ln(sqrt(qr * qr + qi * qi)) / 2
                    values[1][depth] = principalAngle(qi, qr) / 2
                }
                else -> throw Unsupported()
            }
        }

        /** `1/z` on the top of the stack, with the pole treated as unreadable. */
        private fun reciprocal() {
            val r = values[0][depth]
            val i = values[1][depth]
            val d = r * r + i * i
            if (d == 0.0) throw Escaped()
            values[0][depth] = r / d
            values[1][depth] = -i / d
        }

        /** `sqrt` as a plain pair-returning helper, for the inverse functions. */
        private fun sqrtOf(r: Double, i: Double): Pair<Double, Double> {
            val m = sqrt(sqrt(r * r + i * i))
            val theta = principalAngle(i, r) / 2.0
            return m * cos(theta) to m * sin(theta)
        }
    }

    // ----------------------------------------------------------------- the renderer

    /** One rendered image: packed orbit codes, row by row, plus the iteration cap used. */
    class Frame(val width: Int, val height: Int, val codes: LongArray, val maxIterations: Int)

    /**
     * Renders [formula] over the rectangle [centreRe] ± [halfWidth] at [width]×[height].
     *
     * `c` is the pixel and `z0 = c` (the Mandelbrot family); [zStart] is used by the
     * Julia family, where `c` is a fixed constant and the *starting z* is the pixel.
     * [param] is the third constant `p`, available to formulas that want one.
     *
     * [cancelled] is asked once per row: a finished row is never thrown away, and a
     * cancelled render returns null so the caller keeps whatever it had. [onRow] receives
     * each completed row so the screen can draw it as it arrives instead of staring at a
     * blank box for a second.
     *
     * The pixel-to-plane mapping is exact at the corners: pixel centres, not pixel
     * corners, so zooming in does not drift by half a pixel per level.
     */
    fun render(
        formula: String,
        width: Int,
        height: Int,
        centreRe: Double,
        centreIm: Double,
        halfWidth: Double,
        maxIterations: Int,
        bail: Double,
        julia: Boolean = false,
        paramRe: Double = 0.0,
        paramIm: Double = 0.0,
        converge: Boolean = false,
        cancelled: () -> Boolean = { false },
        onRow: ((row: Int, codes: LongArray, last: Boolean) -> Unit)? = null
    ): Frame? {
        if (width <= 0 || height <= 0 || halfWidth <= 0.0 || !halfWidth.isFinite()) return null
        // One parse for the whole image. The interpreter used to re-parse the formula
        // for every iteration of every pixel -- 168 GB of allocation for one 1080x690
        // card -- which is why the fractal mode never finished a frame.
        val program = OeaFractalProgram.compile(formula) ?: return null
        val scratch = DoubleArray(program.maxDepth.coerceAtLeast(2) + 2)
        val out = DoubleArray(2)
        val halfHeight = halfWidth * height.toDouble() / width
        val codes = LongArray(width * height)
        val row = LongArray(width)
        val pixelWidth = 2 * halfWidth / width
        val pixelHeight = 2 * halfHeight / height
        for (y in 0 until height) {
            if (cancelled()) return null
            val imaginary = centreIm + halfHeight - (y + 0.5) * pixelHeight
            for (x in 0 until width) {
                val real = centreRe - halfWidth + (x + 0.5) * pixelWidth
                val code = if (julia) {
                    iterateCompiled(
                        program, real, imaginary, paramRe, paramIm,
                        paramRe, paramIm, maxIterations, bail, converge, scratch, out
                    )
                } else {
                    iterateCompiled(
                        program, 0.0, 0.0, real, imaginary,
                        paramRe, paramIm, maxIterations, bail, converge, scratch, out
                    )
                }
                if (code == NOT_READABLE) return null
                row[x] = code
            }
            System.arraycopy(row, 0, codes, y * width, width)
            onRow?.invoke(y, row, y == height - 1)
        }
        return Frame(width, height, codes, maxIterations)
    }

    /**
     * The real part of [formula] evaluated once at `z = 0`, `c = 0`, `p = 0`, or null.
     *
     * One complex expression goes in, one real number comes out. That is enough to state
     * `sinh(asinh(x)) = x` or `exp(iπ) = −1` as a test rather than a comment, and it is
     * the same interpreter the renderer runs — so a test that passes here is a
     * statement about the picture.
     */
    fun realValue(formula: String): Double? = evaluate(formula, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)?.get(0)

    /**
     * True when the orbit of `c = re + i·im` stays bounded under [formula].
     *
     * This is set membership — the question the Mandelbrot picture answers per pixel —
     * at a single point, which is what makes it checkable against mathematics instead
     * of against yesterday's output.
     */
    fun isMember(formula: String, re: Double, im: Double, julia: Boolean = false): Boolean {
        val code = if (julia) {
            iterate(formula, re, im, 0.0, 0.0, 0.0, 0.0, 400, 4.0)
        } else {
            iterate(formula, 0.0, 0.0, re, im, 0.0, 0.0, 400, 4.0)
        }
        return isInside(code)
    }

    /**
     * Checks that [formula] can be read at all, at a couple of sample points.
     *
     * Worth having: a typo in the formula would otherwise come back as a blank render,
     * and "it drew nothing" is indistinguishable from "this really is empty here".
     */
    fun readable(formula: String): Boolean {
        if (formula.isBlank()) return false
        // The same compiler the renderer uses, so "readable" and "will draw" cannot
        // disagree. A formula that compiles but always steps to a bad value is caught
        // by running it at z = 0 and at a point off the origin.
        val program = OeaFractalProgram.compile(formula) ?: return false
        val scratch = DoubleArray(program.maxDepth.coerceAtLeast(2) + 2)
        val out = DoubleArray(2)
        return iterateCompiled(program, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 4, 4.0, false, scratch, out) != NOT_READABLE &&
            iterateCompiled(program, 0.3, 0.4, -0.7, 0.27, 0.0, 0.0, 4, 4.0, false, scratch, out) != NOT_READABLE &&
            iterateCompiled(program, 0.3, 0.4, -0.7, 0.27, 0.0, 0.0, 4, 4.0, true, scratch, out) != NOT_READABLE
    }

    // ------------------------------------------------------------ colour, and truth

    /**
     * A colour for a packed orbit code.
     *
     * Two things are honest here rather than decorative. An escaped pixel is coloured by
     * its *smooth* escape count, so zooming reveals structure instead of pixelating a
     * band. An inside pixel is coloured by the angle it settled into — which is not
     * decoration either: for the Mandelbrot set the angle of the final iterate is what
     * the interior petals of a Julia set are made of, and a flat colour inside would
     * hide that they are there.
     */
    fun colour(code: Long, palette: Palette, maxIterations: Int): Int {
        if (isInside(code)) {
            val angle = (code and 0x3FFFFF) / 0x3FFFFFL.toDouble()
            // Inside: a dark wash that still shows its angle.
            val shade = 0.10 + 0.22 * abs(angle * 2 - 1)
            return palette.map(angle, shade, inside = true)
        }
        val count = smoothCount(code)
        val t = (count / maxIterations.coerceAtLeast(1)).coerceIn(0.0, 1.0)
        val angle = ((-code - 1) % 0x400000L) / 0x400000L.toDouble()
        return palette.map(t, adjusted = 0.5 + 0.5 * abs(angle * 2 - 1), inside = false)
    }

    /**
     * A named colour scheme, as three anchor colours the escape fraction runs through.
     *
     * Cycles on a log scale so the detail near the boundary stays visible: a linear ramp
     * maps the first hundred iterations into the only colours a phone can distinguish
     * and leaves the rest of the image a single flat colour.
     */
    enum class Palette(val label: String, val a: Int, val b: Int, val c: Int, val cycles: Double) {
        EMBER("Ember", 0xFF0B0A10.toInt(), 0xFFC2410C.toInt(), 0xFFFFE8B0.toInt(), 2.4),
        OCEAN("Ocean", 0xFF04121F.toInt(), 0xFF0E7490.toInt(), 0xFFB8F2FF.toInt(), 2.0),
        VIOLET("Violet", 0xFF0A0614.toInt(), 0xFF6D28D9.toInt(), 0xFFF5D0FE.toInt(), 2.8),
        FOREST("Forest", 0xFF05130B.toInt(), 0xFF15803D.toInt(), 0xFFD9F99D.toInt(), 2.2),
        GREY("Graphite", 0xFF08090B.toInt(), 0xFF6B7280.toInt(), 0xFFF3F4F6.toInt(), 1.8);

        /** Blends the three anchors at [t] ∈ 0..1, with [adjusted] as a per-pixel shade. */
        fun map(t: Double, adjusted: Double, inside: Boolean): Int {
            if (inside) {
                // The interior never gets a bright colour: it is the part of the picture
                // a fractal is *about*, and washing it out hides the shape.
                val level = (0.35 + 0.65 * adjusted).coerceIn(0.0, 1.0)
                return blend(0xFF000000.toInt(), c, level * 0.45)
            }
            // `cycles` full sweeps of the ramp, on a log scale so early escapees are not
            // all the same colour, then a shade by the orbit's angle.
            val position = (ln(1 + t * 40.0) / ln(41.0)) * cycles
            val phase = position - floor(position)
            val base = when {
                phase < 0.5 -> blend(a, b, phase * 2)
                else -> blend(b, c, (phase - 0.5) * 2)
            }
            return blend(0xFF000000.toInt(), base, (0.55 + 0.45 * adjusted).coerceIn(0.0, 1.0))
        }

        private fun blend(from: Int, to: Int, t: Double): Int {
            val f = t.coerceIn(0.0, 1.0)
            val r = (((from shr 16) and 0xFF) * (1 - f) + ((to shr 16) and 0xFF) * f).toInt()
            val g = (((from shr 8) and 0xFF) * (1 - f) + ((to shr 8) and 0xFF) * f).toInt()
            val blue = ((from and 0xFF) * (1 - f) + (to and 0xFF) * f).toInt()
            return (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or
                (g.coerceIn(0, 255) shl 8) or blue.coerceIn(0, 255)
        }
    }

    /**
     * The formulas the screen offers, every one of them a real fractal family.
     *
     * Each carries the plane it should be viewed in, because a formula that is right and
     * a view that is wrong shows a black rectangle: the Mandelbrot set lives between
     * -2.5 and 1 in the real direction, and centring on 0 with half-width 1 misses most
     * of it.
     */
    enum class Preset(
        val label: String,
        val formula: String,
        val centreRe: Double,
        val centreIm: Double,
        val halfWidth: Double,
        val julia: Boolean = false,
        val paramRe: Double = 0.0,
        val paramIm: Double = 0.0,
        val iterations: Int = 220,
        /** Newton-style: colour by how fast the orbit settles, not by how fast it runs. */
        val converge: Boolean = false,
        val note: String = ""
    ) {
        MANDELBROT(
            "Mandelbrot", "z^2 + c", -0.6, 0.0, 1.6,
            note = "The one everybody means. z starts at 0, c is the pixel."
        ),
        JULIA(
            "Julia (c = −0.7 + 0.27i)", "z^2 + c", 0.0, 0.0, 1.7,
            julia = true, paramRe = -0.7, paramIm = 0.27,
            note = "Same iteration; c is fixed and the pixel is z. Drag the sphere to move c."
        ),
        BURNING_SHIP(
            "Burning Ship", "sqr(abs(re(z)) + abs(im(z))*i) + c", -0.5, -0.5, 1.9,
            note = "The absolute values fold the plane, which is what gives it the hull shape."
        ),
        TRICORN(
            "Tricorn (Mandelbar)", "sqr(conj(z)) + c", -0.25, 0.0, 1.8,
            note = "Conjugate the square; the set flips into three-cornered symmetry."
        ),
        CELTIC(
            "Celtic", "re(sqr(z)) + abs(im(sqr(z)))*i + c", -0.25, 0.0, 1.8,
            note = "z² with its imaginary part folded positive. The fold is what makes the shape."
        ),
        PERPENDICULAR(
            "Perpendicular", "re(sqr(z)) - abs(im(sqr(z)))*i + c", -0.25, 0.0, 1.8,
            note = "The same fold, mirrored the other way — a different set again."
        ),
        NEWTON(
            // The pixel is the starting z and c is unused, so this takes the Julia path;
            // what makes it Newton is [converge], not the formula.
            "Newton (z³ − 1)", "z - (z^3 - 1)/(sqr(z)*3)", 0.0, 0.0, 2.2,
            julia = true, iterations = 60, converge = true,
            note = "Newton's method on z³ = 1: colour is how many steps it took to reach a root."
        ),
        MULTIBROT(
            "Multibrot (z⁵ + c)", "z^5 + c", -0.2, 0.0, 1.5,
            note = "Power 5: five-fold symmetry instead of two."
        ),
        SIN_Z_PLUS_C(
            "sin(z) + c", "sin(z) + c", 0.0, 0.0, 3.0,
            note = "A transcendental iteration — bounded everywhere, so most of it stays coloured in."
        ),
        EXP_Z_PLUS_C(
            "eᶻ + c", "exp(z) + c", 0.0, -1.0, 2.6,
            note = "eᶻ is periodic, so the plane tiles: infinity repeats."
        );

        /** The zoom levels a preset starts at and steps through, most useful first. */
        val zooms: List<Double> get() = listOf(halfWidth, halfWidth / 8, halfWidth / 64)
    }
}
