package com.oea.launcher.miniapps

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A fractal formula, compiled once into a flat opcode stream.
 *
 * ## Why this exists
 *
 * `OeaFractalEngine.evaluate` is a recursive-descent *parser*: it walks the formula
 * text and builds a machine every time it is called. It was being called once per
 * iteration. A 1080×690 card at 220 iterations is 164 million calls, each allocating
 * four `DoubleArray(32)` stack columns — about **168 GB of allocation and seven
 * billion `startsWith` calls for one picture**. The fractal mode was not slow, it was
 * arithmetically impossible: the first frame never finished, so the screen sat on
 * "Sizing the picture…" with no picture at all and no error to explain why.
 *
 * Here the formula is parsed once, by the same grammar, into a `DoubleArray` of
 * `(op, arg)` pairs. A step is then a walk over that array with no allocation, no
 * string comparison and no recursion. The same work becomes ~9 ops per step.
 *
 * ## The representation
 *
 * The expression tree is linearised into postfix: operands push, operators pop and
 * push. Values live in one `DoubleArray` used as a stack, which is reused across
 * every pixel of an image.
 *
 * `z`, `c`, `p` and `i` are **not** stored as constants — the renderer substitutes
 * them per pixel — so they are their own opcodes rather than a slot in a constant
 * table. Everything else (numbers, π, e) is a constant and is inlined.
 *
 * ## What it refuses
 *
 * Compilation is total: a formula the grammar cannot read compiles to `null`, and
 * the renderer treats that exactly as it treated an unreadable formula before — it
 * draws nothing and says so. A formula that reads but whose *runtime* hits a pole
 * (division by zero, the pole of tan) throws [Pole], which the renderer turns into an
 * escape. Poles are per-pixel again, so one bad pixel no longer discards the image.
 */
internal class OeaFractalProgram private constructor(
    private val code: DoubleArray,
    /**
     * Highest **array index** this program can reach, so the caller can size the array.
     *
     * This is in `DoubleArray` elements, not in values: every value on the stack occupies
     * two of them (real and imaginary). It used to be the peak *value* count, which is
     * half the size actually written - `sqr(abs(re(z)) + abs(im(z))*i) + c` peaks at
     * three values, so it writes index 5 of a 5-element array. The engine sized the
     * array as `maxDepth + 2` and every formula deeper than two values threw
     * ArrayIndexOutOfBoundsException out of a render thread, which is the class of fault
     * the diagnostics log reported for miniapp:calculator.
     */
    val maxDepth: Int
) {

    /** The arithmetic hit a pole at this pixel. The orbit escaped, the image is fine. */
    class Pole : RuntimeException() {
        override fun fillInStackTrace(): Throwable = this
    }

    /**
     * One step of the formula.
     *
     * [stack] must hold at least [maxDepth] entries and is scribbled on — that figure is
     * in array elements, so a caller can pass `DoubleArray(program.maxDepth + 2)` and be
     * safe. Returns the stack top as the new `z` in [out] (`out[0]` real, `out[1]`
     * imaginary).
     */
    fun step(
        stack: DoubleArray,
        zr: Double,
        zi: Double,
        cr: Double,
        ci: Double,
        pr: Double,
        pi: Double,
        out: DoubleArray
    ): Boolean {
        var sp = 0
        var i = 0
        while (i < code.size) {
            // Every branch below reads the value stack at sp-2 or sp-1. A program whose
            // stack accounting is wrong - an opcode emitted without accounting for its
            // operands - reaches one of those with sp at 0 and throws
            // ArrayIndexOutOfBoundsException out of a *render thread* on the phone,
            // which is how miniapp:calculator ended up in the diagnostics log with
            // "length=4; index=-1": index -1 is stack[sp - 1] with sp == 0, and length 4
            // is maxDepth + 2 for a program whose peak is 2.
            //
            // A malformed program is an unreadable formula, not a crash. Coming out here
            // with false makes the renderer draw nothing and say so, which is what it
            // already does for a formula it cannot read, and it keeps the fault on the
            // side of the code that is allowed to report it.
            if (sp < 2) {
                when (code[i].toInt()) {
                    NEGATE, ADD, SUB, MUL, DIV, POW -> return false
                }
            }
            // Refuse before writing rather than after: a caller that passes no room at
            // all must get "unreadable", not ArrayIndexOutOfBoundsException. The check
            // after the write only catches a push that overflowed part-way.
            if (sp + 2 > stack.size) return false
            when (code[i].toInt()) {
                VAR_Z -> { stack[sp++] = zr; stack[sp++] = zi }
                VAR_C -> { stack[sp++] = cr; stack[sp++] = ci }
                VAR_P -> { stack[sp++] = pr; stack[sp++] = pi }
                VAR_I -> { stack[sp++] = 0.0; stack[sp++] = 1.0 }
                // A value is *two* doubles, real then imaginary - every opcode below
                // depends on that. PUSH_RE used to write the real part alone, which
                // left the stack one double out of step per bare constant: `z*2`
                // compiled to VAR_Z, PUSH_RE, MUL, and MUL's `sp -= 2` then read
                // stack[-1] - the diagnostics log's "length=4; index=-1" for
                // miniapp:calculator. PUSH_IM already wrote a whole value, which is
                // what made the bug look asymmetric.
                PUSH_RE -> { stack[sp++] = code[i + 1]; stack[sp++] = 0.0 }
                PUSH_IM -> { stack[sp++] = 0.0; stack[sp++] = code[i + 1] }
                NEGATE -> {
                    stack[sp - 2] = -stack[sp - 2]
                    stack[sp - 1] = -stack[sp - 1]
                }
                ADD -> { sp -= 2; stack[sp - 2] += stack[sp]; stack[sp - 1] += stack[sp + 1] }
                SUB -> { sp -= 2; stack[sp - 2] -= stack[sp]; stack[sp - 1] -= stack[sp + 1] }
                MUL -> {
                    sp -= 2
                    val ar = stack[sp - 2]; val ai = stack[sp - 1]
                    val br = stack[sp]; val bi = stack[sp + 1]
                    stack[sp - 2] = ar * br - ai * bi
                    stack[sp - 1] = ar * bi + ai * br
                }
                DIV -> {
                    sp -= 2
                    val ar = stack[sp - 2]; val ai = stack[sp - 1]
                    val br = stack[sp]; val bi = stack[sp + 1]
                    val d = br * br + bi * bi
                    if (d == 0.0) throw Pole()
                    stack[sp - 2] = (ar * br + ai * bi) / d
                    stack[sp - 1] = (ai * br - ar * bi) / d
                }
                POW -> {
                    sp -= 2
                    val er = stack[sp]; val ei = stack[sp + 1]
                    val bd = stack[sp - 2]; val bi = stack[sp - 1]
                    val whole = ei == 0.0 && abs(er) < 1e6 && er == floor(er)
                    if (whole) complexIntegerPower(bd, bi, er.toInt(), stack, sp - 2)
                    else complexGeneralPower(bd, bi, er, ei, stack, sp - 2)
                }
                else -> {
                    // A function: one argument on the stack, replaced in place.
                    if (sp < 2) return false
                    apply(code[i].toInt(), stack, sp)
                }
            }
            // A push may not run past the caller's array either: the whole point of
            // [maxDepth] is that the caller can size it correctly, and a program that
            // exceeds its own figure would otherwise corrupt memory silently.
            if (sp > stack.size) return false
            i += 2
        }
        if (sp != 2) return false
        out[0] = stack[0]
        out[1] = stack[1]
        return true
    }

    /**
     * `base ^ n` for an integer n, by repeated squaring on the complex pair.
     *
     * Kept bit-for-bit identical to the interpreter's version: `z^2` is the
     * overwhelming majority of all formulas and it must not change shape when the
     * formula is compiled.
     */
    private fun complexIntegerPower(bd: Double, bi: Double, exponent: Int, stack: DoubleArray, out: Int) {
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
            val d = rr * rr + ri * ri
            if (d == 0.0) throw Pole()
            stack[out] = rr / d
            stack[out + 1] = -ri / d
        } else {
            stack[out] = rr
            stack[out + 1] = ri
        }
    }

    /** `a^b = exp(b · ln a)` on the principal branch. */
    private fun complexGeneralPower(br: Double, bi: Double, er: Double, ei: Double, stack: DoubleArray, out: Int) {
        if (br == 0.0 && bi == 0.0) {
            stack[out] = if (er > 0) 0.0 else if (er == 0.0) 1.0 else throw Pole()
            stack[out + 1] = 0.0
            return
        }
        val logR = ln(sqrt(br * br + bi * bi))
        val logI = principalAngle(bi, br)
        val mr = er * logR - ei * logI
        val mi = er * logI + ei * logR
        val e = exp(mr)
        stack[out] = e * cos(mi)
        stack[out + 1] = e * sin(mi)
    }

    private fun apply(op: Int, s: DoubleArray, sp: Int) {
        val r = s[sp - 2]
        val i = s[sp - 1]
        when (op) {
            F_SQR -> { s[sp - 2] = r * r - i * i; s[sp - 1] = 2 * r * i }
            F_ABS, F_CABS -> { s[sp - 2] = sqrt(r * r + i * i); s[sp - 1] = 0.0 }
            F_ABS2 -> { s[sp - 2] = r * r + i * i; s[sp - 1] = 0.0 }
            F_RE -> s[sp - 1] = 0.0
            F_IM -> { s[sp - 2] = i; s[sp - 1] = 0.0 }
            F_ARG -> { s[sp - 2] = principalAngle(i, r); s[sp - 1] = 0.0 }
            F_CONJ -> s[sp - 1] = -i
            F_INV -> {
                val d = r * r + i * i
                if (d == 0.0) throw Pole()
                s[sp - 2] = r / d
                s[sp - 1] = -i / d
            }
            F_SQRT -> {
                val m = sqrt(sqrt(r * r + i * i))
                val theta = principalAngle(i, r) / 2.0
                s[sp - 2] = m * cos(theta)
                s[sp - 1] = m * sin(theta)
            }
            F_EXP -> {
                val e = exp(r)
                s[sp - 2] = e * cos(i)
                s[sp - 1] = e * sin(i)
            }
            F_LOG -> {
                s[sp - 2] = ln(sqrt(r * r + i * i))
                s[sp - 1] = principalAngle(i, r)
            }
            F_SIN -> {
                s[sp - 2] = sin(r) * kotlin.math.cosh(i)
                s[sp - 1] = cos(r) * kotlin.math.sinh(i)
            }
            F_COS -> {
                s[sp - 2] = cos(r) * kotlin.math.cosh(i)
                s[sp - 1] = -sin(r) * kotlin.math.sinh(i)
            }
            F_TAN -> {
                val d = cos(2 * r) + kotlin.math.cosh(2 * i)
                if (d == 0.0) throw Pole()
                s[sp - 2] = sin(2 * r) / d
                s[sp - 1] = kotlin.math.sinh(2 * i) / d
            }
            F_SINH -> {
                s[sp - 2] = kotlin.math.sinh(r) * cos(i)
                s[sp - 1] = kotlin.math.cosh(r) * sin(i)
            }
            F_COSH -> {
                s[sp - 2] = kotlin.math.cosh(r) * cos(i)
                s[sp - 1] = kotlin.math.sinh(r) * sin(i)
            }
            F_TANH -> {
                val d = kotlin.math.cosh(2 * r) + cos(2 * i)
                if (d == 0.0) throw Pole()
                s[sp - 2] = kotlin.math.sinh(2 * r) / d
                s[sp - 1] = sin(2 * i) / d
            }
            F_ASIN -> {
                val ar = 1 - (r * r - i * i)
                val ai = -(2 * r * i)
                val (sr, si) = sqrtPair(ar, ai)
                val ur = -i + sr
                val ui = r + si
                val lr = ln(sqrt(ur * ur + ui * ui))
                val li = principalAngle(ui, ur)
                s[sp - 2] = li
                s[sp - 1] = -lr
            }
            F_ACOS -> {
                apply(F_ASIN, s, sp)
                s[sp - 2] = PI / 2 - s[sp - 2]
                s[sp - 1] = -s[sp - 1]
            }
            F_ATAN -> {
                val nr = r; val ni = 1 + i
                val dr = -r; val di = 1 - i
                val d = dr * dr + di * di
                if (d == 0.0) throw Pole()
                val qr = (nr * dr + ni * di) / d
                val qi = (ni * dr - nr * di) / d
                val lr = ln(sqrt(qr * qr + qi * qi))
                val li = principalAngle(qi, qr)
                s[sp - 2] = -li / 2
                s[sp - 1] = lr / 2
            }
            F_SEC -> { apply(F_COS, s, sp); reciprocal(s, sp) }
            F_CSC -> { apply(F_SIN, s, sp); reciprocal(s, sp) }
            F_COT -> {
                val cosR = cos(r) * kotlin.math.cosh(i)
                val cosI = -sin(r) * kotlin.math.sinh(i)
                apply(F_SIN, s, sp)
                val sinR = s[sp - 2]
                val sinI = s[sp - 1]
                val d = sinR * sinR + sinI * sinI
                if (d == 0.0) throw Pole()
                s[sp - 2] = (cosR * sinR + cosI * sinI) / d
                s[sp - 1] = (cosI * sinR - cosR * sinI) / d
            }
            F_ASINH -> {
                val (sr, si) = sqrtPair(r * r - i * i + 1, 2 * r * i)
                val ur = r + sr
                val ui = i + si
                s[sp - 2] = ln(sqrt(ur * ur + ui * ui))
                s[sp - 1] = principalAngle(ui, ur)
            }
            F_ACOSH -> {
                val (ar, ai) = sqrtPair(r - 1, i)
                val (br, bi) = sqrtPair(r + 1, i)
                val qr = ar * br - ai * bi
                val qi = ar * bi + ai * br
                val ur = r + qr
                val ui = i + qi
                s[sp - 2] = ln(sqrt(ur * ur + ui * ui))
                s[sp - 1] = principalAngle(ui, ur)
            }
            F_ATANH -> {
                val nr = 1 + r; val ni = i
                val dr = 1 - r; val di = -i
                val d = dr * dr + di * di
                if (d == 0.0) throw Pole()
                val qr = (nr * dr + ni * di) / d
                val qi = (ni * dr - nr * di) / d
                s[sp - 2] = ln(sqrt(qr * qr + qi * qi)) / 2
                s[sp - 1] = principalAngle(qi, qr) / 2
            }
            else -> throw IllegalStateException("unknown opcode $op")
        }
    }

    private fun reciprocal(s: DoubleArray, sp: Int) {
        val r = s[sp - 2]
        val i = s[sp - 1]
        val d = r * r + i * i
        if (d == 0.0) throw Pole()
        s[sp - 2] = r / d
        s[sp - 1] = -i / d
    }

    /** The principal square root, shared by the inverse functions. */
    private fun sqrtPair(r: Double, i: Double): Pair<Double, Double> {
        val m = sqrt(sqrt(r * r + i * i))
        val theta = principalAngle(i, r) / 2.0
        return (m * cos(theta)) to (m * sin(theta))
    }

    /**
     * The argument with the branch cut where complex analysis puts it.
     *
     * `atan2(-0.0, -1.0)` is −π while `atan2(+0.0, -1.0)` is +π, and negating a real
     * number produces a negative-zero imaginary part. Without this, `sqrt(-1)` comes
     * out as −i and half the picture is mirrored across the cut.
     */
    private fun principalAngle(imaginary: Double, real: Double): Double = when {
        imaginary == 0.0 && real < 0.0 -> PI
        imaginary == 0.0 -> 0.0
        else -> kotlin.math.atan2(imaginary, real)
    }

    // ------------------------------------------------------------------ compiling

    /**
     * The compiler: the same recursive-descent grammar that used to run per pixel, run
     * once per formula, emitting postfix instead of values.
     */
    private class Compiler(private val text: String) {
        private var at = 0
        private var depth = 0
        private var peak = 0
        private val out = ArrayList<Double>(32)

        fun compile(): OeaFractalProgram? = try {
            expression()
            skip()
            // peak is a count of values; the array is indexed in doubles.
            if (at != text.length || depth != 1) null
            else OeaFractalProgram(out.toDoubleArray(), peak * 2)
        } catch (_: Unsupported) {
            null
        }

        private class Unsupported : RuntimeException() {
            override fun fillInStackTrace(): Throwable = this
        }

        private fun skip() {
            while (at < text.length && text[at].isWhitespace()) at++
        }

        private fun peek(): Char = if (at < text.length) text[at] else '\u0000'

        private fun looking(name: String): Boolean =
            text.startsWith(name, at) &&
                (at + name.length >= text.length || !text[at + name.length].isLetter())

        /**
         * Emits an operator and accounts for its effect on the value stack.
         *
         * The accounting is what [peak] is: the caller sizes one scratch array from it
         * and reuses that array for every pixel. A wrong count is either an
         * out-of-bounds write in [step] or a formula that refuses to compile, so it is
         * computed here next to the opcode that causes it rather than guessed.
         */
        private fun emit(op: Int) {
            out.add(op.toDouble())
            out.add(0.0)
            when (op) {
                // Binary: two operands become one.
                ADD, SUB, MUL, DIV, POW -> depth--
                // Unary and functions: one operand stays one.
                else -> Unit
            }
        }

        private fun emitValue(op: Int, value: Double) {
            out.add(op.toDouble())
            out.add(value)
        }

        private fun push() {
            depth++
            if (depth > peak) peak = depth
        }

        private fun expression() {
            term()
            while (true) {
                skip()
                when (peek()) {
                    '+' -> { at++; term(); emit(ADD) }
                    '-' -> { at++; term(); emit(SUB) }
                    else -> return
                }
            }
        }

        private fun term() {
            unary()
            while (true) {
                skip()
                when (peek()) {
                    '*' -> { at++; unary(); emit(MUL) }
                    '/' -> { at++; unary(); emit(DIV) }
                    else -> return
                }
            }
        }

        private fun unary() {
            skip()
            if (peek() == '-') { at++; unary(); emit(NEGATE); return }
            if (peek() == '+') { at++; unary(); return }
            power()
        }

        private fun power() {
            primary()
            skip()
            if (peek() != '^') return
            at++
            // Right-associative and binds tighter than unary minus on the exponent,
            // exactly as the interpreter read it: `z^-2` parses the `-2` whole.
            unary()
            emit(POW)
        }

        private fun primary() {
            skip()
            val c = peek()
            if (c == '(') {
                at++
                expression()
                skip()
                if (peek() != ')') throw Unsupported()
                at++
                return
            }
            // `|z|` is the modulus; a bare `|` is not an operator here. What is inside
            // the bars is a whole expression - `|z + c|` is the modulus of the sum - so
            // it must be compiled the same way the interpreter reads it. Both used to
            // take a single primary, which rejected `|z + c|` in both halves.
            if (c == '|') {
                at++
                expression()
                emit(F_CABS)
                skip()
                if (peek() != '|') throw Unsupported()
                at++
                return
            }
            FUNCTIONS.forEach { (name, op) ->
                if (looking(name)) {
                    at += name.length
                    skip()
                    if (peek() != '(') throw Unsupported()
                    at++
                    expression()
                    skip()
                    if (peek() != ')') throw Unsupported()
                    at++
                    emit(op)
                    return
                }
            }
            when {
                c == 'z' -> { at++; emit(VAR_Z); push() }
                c == 'c' -> { at++; emit(VAR_C); push() }
                c == 'p' -> { at++; emit(VAR_P); push() }
                c == 'i' -> { at++; emit(VAR_I); push() }
                // A constant is a real value, so it is emitted as PUSH_RE and counts
                // on the stack exactly like `z` does. The two used to disagree: the
                // opcode pushed one double while `push()` counted a whole value.
                c == 'e' -> { at++; emitValue(PUSH_RE, kotlin.math.E); push() }
                c == 'π' -> { at++; emitValue(PUSH_RE, PI); push() }
                c.isDigit() || c == '.' -> {
                    val start = at
                    while (at < text.length && (text[at].isDigit() || text[at] == '.')) at++
                    val value = text.substring(start, at).toDoubleOrNull() ?: throw Unsupported()
                    emitValue(PUSH_RE, value)
                    push()
                }
                else -> throw Unsupported()
            }
        }
    }

    companion object {
        // Opcodes. The order is arbitrary but fixed; the renderer switches on these.
        private const val VAR_Z = 1
        private const val VAR_C = 2
        private const val VAR_P = 3
        private const val VAR_I = 4
        private const val PUSH_RE = 5
        private const val PUSH_IM = 6
        private const val NEGATE = 7
        private const val ADD = 8
        private const val SUB = 9
        private const val MUL = 10
        private const val DIV = 11
        private const val POW = 12

        private const val F_SQR = 20
        private const val F_ABS = 21
        private const val F_CABS = 22
        private const val F_ABS2 = 23
        private const val F_RE = 24
        private const val F_IM = 25
        private const val F_ARG = 26
        private const val F_CONJ = 27
        private const val F_INV = 28
        private const val F_SQRT = 29
        private const val F_EXP = 30
        private const val F_LOG = 31
        private const val F_SIN = 32
        private const val F_COS = 33
        private const val F_TAN = 34
        private const val F_SINH = 35
        private const val F_COSH = 36
        private const val F_TANH = 37
        private const val F_ASIN = 38
        private const val F_ACOS = 39
        private const val F_ATAN = 40
        private const val F_SEC = 41
        private const val F_CSC = 42
        private const val F_COT = 43
        private const val F_ASINH = 44
        private const val F_ACOSH = 45
        private const val F_ATANH = 46

        /**
         * The functions a formula may use, **longest name first**.
         *
         * The sort is not cosmetic and must not be dropped. A name is matched when the
         * character after it is not a letter, and a *digit* is not a letter — so with
         * `abs` before `abs2`, the text `abs2(z)` reads as `abs` followed by `2(z)`,
         * which parses and means the wrong thing. `sin`/`sinh`, `cos`/`cosh`,
         * `asin`/`asinh` and `cosec`/`csc` have the same hazard. Sorting by length
         * descending is what makes `abs2` win, and it is why the list below is written
         * in a readable order and then sorted rather than being kept sorted by hand.
         */
        private val FUNCTIONS: List<Pair<String, Int>> = listOf(
            "cosec" to F_CSC, "asinh" to F_ASINH, "acosh" to F_ACOSH, "atanh" to F_ATANH,
            "conj" to F_CONJ, "sqrt" to F_SQRT, "cabs" to F_CABS, "sinh" to F_SINH,
            "cosh" to F_COSH, "tanh" to F_TANH, "asin" to F_ASIN, "acos" to F_ACOS,
            "atan" to F_ATAN, "csc" to F_CSC, "sec" to F_SEC, "cot" to F_COT,
            "arg" to F_ARG, "log" to F_LOG, "exp" to F_EXP, "sin" to F_SIN,
            "cos" to F_COS, "tan" to F_TAN, "sqr" to F_SQR, "abs" to F_ABS,
            "inv" to F_INV, "abs2" to F_ABS2, "re" to F_RE, "im" to F_IM
        ).sortedByDescending { it.first.length }

        /** Compiles [formula], or returns null when the grammar cannot read it. */
        fun compile(formula: String): OeaFractalProgram? =
            if (formula.isBlank()) null else Compiler(formula).compile()
    }
}
