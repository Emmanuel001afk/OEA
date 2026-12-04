package com.oea.launcher.miniapps

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.acosh
import kotlin.math.asin
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.atanh
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

/**
 * The arithmetic and the number formatting behind OEA's calculator, in one place.
 *
 * Everything a calculator can get quietly wrong is decided here, once, and pinned by
 * `OeaCalcEngineTest`:
 *
 * - **Precedence and associativity.** `^` is right associative (`2^3^2` is 512, not
 *   64) and binds tighter than a minus sign, so `-2²` is `-4` the way mathematics
 *   writes it, not `4`. Postfix `!` and `%` bind to the number, so `-3!` is `-6`.
 * - **Percent.** A trailing `%` divides by a hundred: `200×10%` is 20. Inside `+` or
 *   `-` it means *percent of the value on the left*, which is what a phone calculator
 *   does: `200+10%` is 220, `200−10%` is 180. Thresholds, discounts and VAT are the
 *   reason people reach for a calculator, so this has to be the useful meaning.
 * - **Honest errors.** A result that is not a finite number — `tan(90°)`, `√(-1)`,
 *   `1÷0` — is `null`, and the screen says so. It never prints `1.6e16` for a tangent
 *   and never prints `NaN`.
 * - **Angles.** Degrees or radians, chosen by the caller, with degrees the default
 *   because the keypad says "DEG". The graph plots in radians (a function plot is a
 *   mathematical curve, not a survey).
 * - **Numbers.** [format] is locale independent, rounds to twelve significant digits,
 *   and always emits a plain decimal string that [evaluate] can read back, so a
 *   result can be used as the start of the next calculation.
 * - **Programmer mode is integers.** `Long` arithmetic with 64-bit wraparound,
 *   truncating division, `%` as modulo, hex/binary/octal literals anywhere in the
 *   expression, and the four bases of the current value for the display.
 */
internal object OeaCalcEngine {

    /** Twelve significant digits: more than a phone screen shows, fewer than a double's noise. */
    private val SIGNIFICANT = MathContext(12, RoundingMode.HALF_UP)

    /** Below this, a value is floating point dust from an identity (`sin(180°)`), not an answer. */
    private const val DUST = 1e-12

    /** The largest factorial a double holds exactly enough to be worth printing. */
    private const val MAX_FACTORIAL = 170

    /**
     * The most terms a sum or product may take. A bound typed backwards would
     * otherwise be a loop that never ends on a phone; 200 000 terms covers every
     * series a person plots, and finishes in milliseconds.
     */
    private const val MAX_TERMS = 200_000

    // ------------------------------------------------------------------ formatting

    /**
     * A display string for [value]: plain digits, no exponent, no group separators,
     * `.` as the decimal mark whatever the phone's locale is.
     *
     * The output always parses back through [evaluate], so `=` can leave a usable
     * number in the entry field instead of a pretty dead end.
     */
    fun format(value: Double): String {
        if (value.isNaN() || value.isInfinite()) return "Error"
        if (value == 0.0) return "0"
        if (abs(value) < DUST) return "0"
        val rounded = BigDecimal(value).round(SIGNIFICANT).stripTrailingZeros()
        val text = rounded.toPlainString()
        return text.ifEmpty { "0" }
    }

    /** True when [text] can be read back as an expression, i.e. it is safe to reuse. */
    fun reusable(text: String): Boolean = evaluate(text) != null

    // ------------------------------------------------------------------ evaluation

    /**
     * Evaluates arithmetic written with the calculator's symbols (`×`, `÷`, `−`), or
     * with plain ASCII, with `π` and `e` as constants. Returns null — never a
     * meaningless number — when the expression is incomplete, malformed, or does not
     * have a finite answer.
     *
     * A trailing operator is treated as "not typed yet" (`5+` evaluates as 5), which
     * is what the `=` key needs; the live preview applies its own stricter rule.
     */
    fun evaluate(raw: String, isDeg: Boolean = true): Double? {
        val text = normalise(raw).trimEnd('+', '-', '*', '/', '^')
        if (text.isBlank()) return null
        val parser = Parser(text, isDeg)
        val value = runCatching { parser.parse() }.getOrNull() ?: return null
        if (!parser.atEnd()) return null
        return value.takeIf { it.isFinite() }
    }

    /**
     * Rewrites the symbols the keypad writes into ones the parser reads.
     *
     * `x²`/`x³` are what the scientific keypad puts on screen (the `x²` key is
     * labelled that way because `sqr(` reads badly on a button), so the superscripts
     * have to become `^(2)`/`^(3)` here. `√` and `∛` stay as they are: they are
     * function names in the vocabulary, and `√(9)` is already how people write it.
     */
    private fun normalise(raw: String): String = raw
        .replace('×', '*')
        .replace('÷', '/')
        .replace('−', '-')
        .replace('—', '-')
        .replace("²", "^(2)")
        .replace("³", "^(3)")
        .replace(" ", "")

    /**
     * Programmer-mode evaluation: 64-bit integers, `0x`/`0b`/`0o` literals, `AND`,
     * `OR`, `XOR`, `NOT`, `<<`, `>>`, the C symbols `&`, `|`, `^`, `~`, and `%` as
     * modulo rather than percent. Division truncates towards zero and overflow wraps
     * around, because this mode is about bit patterns, not about magnitudes.
     *
     * Precedence, loosest first: `OR`/`|`, then `XOR`/`^`, then `AND`/`&`, then the
     * shifts, then `+ -`, then `* / %`, then unary `NOT`/`~`/`-`, then brackets.
     */
    fun programmer(raw: String): Long? {
        // The internal spaces matter here: the 0x/0b/0o keys sit side by side on the
        // keypad, so `1` then `0x` produced `10x` -- which the parser rejected, and the
        // key did nothing. A prefix is only a prefix at the start of a number, so the
        // space is what tells the parser where one literal ends and the next begins.
        // The parser indexes the text itself, so the separators must survive the strip
        // that [normalise] would otherwise do; each is removed by the parser in turn.
        val text = normalise(raw)
            .replace(" ", ProgrammerParser.SEP.toString())
            .uppercase()
        if (text.isBlank()) return null
        val parser = ProgrammerParser(text.trimEnd('+', '-', '*', '/', '&', '|', '^', ProgrammerParser.SEP))
        val value = runCatching { parser.parse() }.getOrNull() ?: return null
        if (!parser.atEnd()) return null
        return value
    }

    // ------------------------------------------------------------- programmer bases

    /** One line of the programmer display: the same number in another base. */
    data class Base(val label: String, val text: String)

    /**
     * The current value in the four bases this mode promises. Negative values are
     * shown as their 64-bit two's complement, which is what the bitwise operators
     * actually act on.
     */
    fun bases(value: Long): List<Base> = listOf(
        Base("HEX", "0x" + java.lang.Long.toUnsignedString(value, 16).uppercase()),
        Base("DEC", value.toString()),
        Base("OCT", "0o" + java.lang.Long.toUnsignedString(value, 8)),
        Base("BIN", "0b" + nibbles(java.lang.Long.toUnsignedString(value, 2)))
    )

    /** Splits a binary string into groups of four bits, from the right, so it can be read. */
    fun nibbles(bits: String): String {
        if (bits.length <= 4) return bits
        val out = StringBuilder()
        val pad = (4 - bits.length % 4) % 4
        val padded = if (pad == 0) bits else "0".repeat(pad) + bits
        padded.forEachIndexed { index, c ->
            if (index > 0 && index % 4 == 0) out.append(' ')
            out.append(c)
        }
        return out.toString()
    }

    // ------------------------------------------------------------------- graphing

    /**
     * The value of `y = f(x)` at [x] for the graph.
     *
     * [x] is bracketed before substitution so a negative sample cannot change the
     * meaning of the expression (`x^2` at `x = -3` is 9 either way, but `-x^2` is
     * not), and the angle unit is radians: `sin(x)` must have a period of 2π on the
     * plot or the picture is a lie.
     */
    fun sample(function: String, x: Double): Double? = sample(function, "x", x)

    /**
     * The same, with the independent variable named. The graph needs `f(y)` as much
     * as `f(x)`: a vertical line, a Fibonacci spiral or a curve written the other way
     * round are all "y as a function of y" until the other is chosen.
     */
    fun sample(function: String, variable: String, value: Double): Double? {
        if (function.isBlank()) return null
        if (!value.isFinite()) return null
        val body = normalise(function).replace("X", "x").replace("Y", "y")
        return evaluate(body, isDeg = false, variables = mapOf(variable to value))
    }

    /**
     * Evaluation with named variables bound, in radians.
     *
     * Used by the graph and by the range functions; the keypad never needs it. A
     * variable that is not bound is an error, never zero: silently treating an
     * unknown letter as 0 is how `y = ay` plots a flat line and looks deliberate.
     */
    fun evaluate(raw: String, isDeg: Boolean, variables: Map<String, Double>): Double? {
        val text = normalise(raw).trimEnd('+', '-', '*', '/', '^')
        if (text.isBlank()) return null
        val parser = Parser(text, isDeg, variables)
        val value = runCatching { parser.parse() }.getOrNull() ?: return null
        if (!parser.atEnd()) return null
        return value.takeIf { it.isFinite() }
    }

    // -------------------------------------------------- plotting the curve itself

    /** One plotted sample: a point, or a break in the curve. */
    data class Sample(val value: Double?, val broken: Boolean)

    /**
     * How big a jump between neighbouring samples means "this is not a steep curve,
     * this is a gap": half the visible height. A curve that rises that far in one
     * pixel column is a pole or a discontinuity, and joining across it draws a
     * vertical line that is not part of the function.
     */
    private const val BREAK_FRACTION = 0.5

    /**
     * Samples `y = f(variable)` across a window, one entry per requested sample.
     *
     * The caller works in pixels, so this works in pixels too: it walks the
     * independent coordinate in [samples] equal steps between [from] and [to], and for
     * each one decides whether the curve continues from the previous point.
     *
     * A sample is broken (never drawn, never joined) when
     *
     *  * the function has no value there (`1/x` at 0, `√(x)` below 0, `ln(0)`);
     *  * it is not finite, or larger than [limit] in magnitude; or
     *  * it is so far from the previous sample that the two are not neighbours —
     *    which is how `tan(x)` stops being one line with vertical stripes through it
     *    and becomes the separate branches it actually is.
     *
     * That last rule is the difference between a plot that is *correct* and a plot
     * that merely has pixels in about the right place.
     */
    fun plot(
        function: String,
        variable: String,
        from: Double,
        to: Double,
        samples: Int,
        ySpan: Double = abs(to - from),
        limit: Double = 1e6
    ): List<Sample> {
        if (samples < 2 || !from.isFinite() || !to.isFinite()) return emptyList()
        val step = (to - from) / (samples - 1)
        // The jump threshold is in *y* units, so it is measured against the visible
        // height, not the width: on a tall view a steep line is steep, not broken.
        val jump = BREAK_FRACTION * (if (ySpan > 0) ySpan else abs(to - from))
        val out = ArrayList<Sample>(samples)
        var previous: Double? = null
        for (index in 0 until samples) {
            val at = from + step * index
            val value = sample(function, variable, at)?.takeIf { it.isFinite() && abs(it) <= limit }
            val gap = value != null && previous != null && abs(value - previous) > jump
            out += Sample(value, broken = value == null || gap)
            previous = value ?: previous
        }
        return out
    }

    /**
     * The grid step for an axis: 1, 2 or 5 times a power of ten, so the labels read
     * as numbers a person counts in and stay legible at any zoom.
     *
     * [minimumPixels] is how much room one step needs to be labelled; the smallest
     * nice step at or above it wins. The old grid drew at a fixed pixel spacing and
     * labelled it with rounded world values, so at high zoom the labels repeated
     * ("1 1 1") and at low zoom they skipped.
     */
    fun gridStep(pixelsPerUnit: Float, minimumPixels: Float = 56f): Double {
        if (pixelsPerUnit <= 0f) return 1.0
        val unitsPerStep = minimumPixels / pixelsPerUnit
        val exponent = floor(ln(unitsPerStep.toDouble()) / ln(10.0))
        val magnitude = 10.0.pow(exponent)
        val normalised = unitsPerStep / magnitude
        val nice = when {
            normalised <= 1.0 -> 1.0
            normalised <= 2.0 -> 2.0
            normalised <= 5.0 -> 5.0
            else -> 10.0
        }
        return nice * magnitude
    }

    /**
     * An axis label for [value] at the given [step], with only as many decimals as
     * the step makes meaningful. Labelling a 0.02 step with integers is how a grid
     * ends up with four lines all marked "0".
     */
    fun axisLabel(value: Double, step: Double): String {
        if (!value.isFinite()) return ""
        if (abs(value) < step / 2.0) return "0"
        val decimals = when {
            step >= 1.0 -> 0
            step >= 0.1 -> 1
            step >= 0.01 -> 2
            step >= 0.001 -> 3
            else -> 4
        }
        val rounded = BigDecimal(value).setScale(decimals, RoundingMode.HALF_UP).stripTrailingZeros()
        val text = rounded.toPlainString()
        return if (text == "-0") "0" else text
    }

    // ------------------------------------------------------------------ editing

    /**
     * The tokens a backspace should remove whole. Deleting one character from `sin(`
     * leaves `si`, which is not an expression and looks like a bug; deleting the token
     * removes the function the user actually typed.
     */
    private val TOKENS = listOf(
        "sin⁻¹(", "cos⁻¹(", "tan⁻¹(", "sinh⁻¹(", "cosh⁻¹(", "tanh⁻¹(",
        "sinh(", "cosh(", "tanh(", "asin(", "acos(", "atan(", "arcsin(", "arccos(", "arctan(",
        "asinh(", "acosh(", "atanh(", "sqrt(", "cbrt(", "log10(", "log2(", "logb(",
        "sigma(", "product(", "sum(", "prod(",
        "sin(", "cos(", "tan(", "sec(", "csc(", "cosec(", "cot(",
        "log(", "ln(", "lg(", "exp(", "sqr(", "cube(", "inv(", "abs(",
        "gcd(", "lcm(", "nCr(", "nPr(", "fib(", "10^(", "e^(",
        // The keypad types "10" and then the power key, so `10^(` is one token; the
        // range keys type a whole prefix, and backspacing it should take the prefix
        // rather than leave `sum(k,1,1` behind.
        "sum(k,1,10,", "prod(k,1,10,",
        "AND", "XOR", "NOT", "Ans", "0x", "0b", "0o", "<<", ">>", "√(", "∛("
    ).distinct().sortedByDescending { it.length }

    /** Removes one whole token from the end of [text], or one character if none matches. */
    fun backspace(text: String): String {
        val token = TOKENS.firstOrNull { text.endsWith(it) } ?: return text.dropLast(1)
        return text.dropLast(token.length)
    }

    // ---------------------------------------------------------------- the tape

    /** One recorded answer, written as `expression = value`. */
    fun tapeLine(expression: String, value: Double): String = "${expression.trim()} = ${format(value)}"

    /** Splits a tape line back into its expression and its answer. */
    fun tapeParts(line: String): Pair<String, String> {
        val at = line.lastIndexOf(" = ")
        if (at < 0) return line.trim() to ""
        return line.substring(0, at).trim() to line.substring(at + 3).trim()
    }

    /** Prepends [line] to the stored tape and keeps the newest [limit] lines. */
    fun pushTape(stored: String?, line: String, limit: Int = 100): String {
        val existing = stored.orEmpty().lineSequence().filter { it.isNotBlank() }.toList()
        return (listOf(line) + existing).take(limit.coerceAtLeast(1)).joinToString("\n")
    }

    /**
     * The tape's lines, newest first, optionally filtered by [query]. A blank query
     * returns everything: the sheet shows its whole history, not the first thirty
     * lines with the rest unreachable.
     */
    fun tapeLines(stored: String?, query: String = "", limit: Int = 100): List<String> {
        val q = query.trim()
        return stored.orEmpty()
            .lineSequence()
            .filter { it.isNotBlank() }
            .filter { q.isEmpty() || it.contains(q, ignoreCase = true) }
            .take(limit.coerceAtLeast(1))
            .toList()
    }

    // ------------------------------------------------------------------- parser

    /**
     * Recursive descent over doubles. The method per precedence level is the whole
     * grammar:
     * `expression := term (('+'|'-') term)*`, `term := unary (('*'|'/') unary)*`,
     * `unary := ('-'|'+')* power`, `power := postfix ('^' unary)?`,
     * `postfix := atom ('%'|'!')*`, `atom := number | 'π' | 'e' | func '(' expression ')' | '(' expression ')'`.
     */
    internal class Parser(
        private val text: String,
        private val isDeg: Boolean,
        private val variables: Map<String, Double> = emptyMap()
    ) {
        private var i = 0
        /** True when the last postfix parsed was a bare percentage, e.g. the `10%` of `200+10%`. */
        private var barePercent = false

        fun atEnd(): Boolean = i >= text.length

        fun parse(): Double? = expression()

        private fun expression(): Double? {
            var value = term() ?: return null
            while (i < text.length) {
                val op = text[i]
                if (op != '+' && op != '-') return value
                i++
                val right = term() ?: return null
                val operand = if (barePercent) value * right else right
                value = if (op == '+') value + operand else value - operand
            }
            return value
        }

        private fun term(): Double? {
            var value = unary() ?: return null
            var factors = 1
            while (i < text.length) {
                when (text[i]) {
                    '*' -> { i++; factors++; value *= unary() ?: return null }
                    '/' -> {
                        i++
                        factors++
                        val divisor = unary() ?: return null
                        if (divisor == 0.0) return null
                        value /= divisor
                    }
                    else -> break
                }
            }
            // `200+10%` is a percentage of the left side, but `2+3×10%` is a product
            // that merely ends in a percentage; only a term that is one percentage
            // takes the first meaning.
            if (factors > 1) barePercent = false
            return value
        }

        private fun unary(): Double? {
            var sign = 1.0
            while (i < text.length && (text[i] == '-' || text[i] == '+')) {
                if (text[i] == '-') sign = -sign
                i++
            }
            val value = power() ?: return null
            return sign * value
        }

        private fun power(): Double? {
            val base = postfix() ?: return null
            if (i < text.length && text[i] == '^') {
                i++
                val exponent = unary() ?: return null
                return base.pow(exponent)
            }
            return base
        }

        private fun postfix(): Double? {
            barePercent = false
            var value = atom() ?: return null
            while (i < text.length && (text[i] == '%' || text[i] == '!')) {
                when (text[i]) {
                    '%' -> { value /= 100.0; barePercent = true; i++ }
                    '!' -> { value = factorial(value) ?: return null; barePercent = false; i++ }
                }
            }
            return value
        }

        private fun atom(): Double? {
            if (i >= text.length) return null
            // A range function is read from the raw text, not through expression():
            // `sum(k, 1, 100, 1/k)` has four parts and its own variable, and only the
            // function itself knows where each part ends (commas at this depth).
            for (name in RANGE) {
                if (!text.startsWith(name, i)) continue
                i += name.length - 1      // leave the '(' for parseRange to consume
                return parseRange(name.removeSuffix("("))
            }
            for (name in FUNCTIONS) {
                if (!text.startsWith(name, i)) continue
                i += name.length
                if (i >= text.length || text[i] != '(') return null
                i++
                if (name in TWO_ARGUMENT) {
                    val first = expression() ?: return null
                    if (i >= text.length || text[i] != ',') return null
                    i++
                    val second = expression() ?: return null
                    if (i >= text.length || text[i] != ')') return null
                    i++
                    return applyTwo(name, first, second)
                }
                val arg = expression() ?: return null
                if (i >= text.length || text[i] != ')') return null
                i++
                return apply(name, arg)
            }
            when (text[i]) {
                'π' -> { i++; return Math.PI }
                'e' -> { i++; return Math.E }
                '(' -> {
                    i++
                    val value = expression() ?: return null
                    if (i >= text.length || text[i] != ')') return null
                    i++
                    return value
                }
            }
            // A bound variable: the graph supplies `x` or `y`, and a sum supplies its
            // own index. Anything else that is a letter is not a variable this
            // evaluator knows, and returning null is the honest answer -- silently
            // reading an unknown name as zero is how `y = ay` plots a flat line.
            if (text[i].isLetter()) {
                val start = i
                while (i < text.length && text[i].isLetter()) i++
                val bound = variables[text.substring(start, i)]
                if (bound != null) return bound
                i = start
                return null
            }
            val start = i
            while (i < text.length && (text[i].isDigit() || text[i] == '.')) i++
            if (i == start) return null
            return text.substring(start, i).toDoubleOrNull()
        }

        /**
         * `sum(index, from, to, step, expression)` — and `prod`/`sigma`/`product`
         * spelled the same way, which is the notation a scientific calculator puts on
         * its sigma key.
         *
         * The step is optional: `sum(k, 1, 10, k)` sums k from 1 to 10 by ones, and
         * `sum(k, 1, 2, 0.1, k)` walks in tenths. A step of zero, or one that points
         * away from `to`, is an error rather than an empty sum, because silently
         * returning 0 is the kind of quiet wrong answer this file exists to avoid.
         *
         * The body is re-parsed for every term with `index` bound, so `sum(k, 1, 5, k²)`
         * is 55 and `sum(k, 1, 5, 1/k)` is 2.283… A body that cannot be read at any
         * term makes the whole sum null: half a sum is not a sum.
         */
        private fun parseRange(kind: String): Double? {
            if (i >= text.length || text[i] != '(') return null
            i++
            val indexStart = i
            while (i < text.length && text[i].isLetter()) i++
            if (i == indexStart) return null
            val index = text.substring(indexStart, i)
            if (i >= text.length || text[i] != ',') return null
            i++

            val from = expression() ?: return null
            if (i >= text.length || text[i] != ',') return null
            i++
            val to = expression() ?: return null
            if (i >= text.length || text[i] != ',') return null
            i++

            // The body runs to the closing bracket that belongs to this call. Read it as
            // text and hand it to a fresh parser per term so the index can change.
            val bodyStart = i
            var depth = 0
            while (i < text.length) {
                when (text[i]) {
                    '(' -> depth++
                    ')' -> if (depth == 0) break else depth--
                }
                i++
            }
            if (i >= text.length) return null
            val body = text.substring(bodyStart, i)
            i++   // the ')'

            // The step is optional: `sum(k, 1, 10, k)` and `sum(k, 1, 2, 0.5, k)` are
            // both legal. The form is decided by *which reading works*, not by the
            // presence of a comma -- a body may contain its own commas inside brackets
            // (`sum(k, 1, 9, gcd(k, 6))`), and guessing from a top-level comma without
            // trying the plain reading would break that.
            val comma = body.lastIndexOf(',')
            var stepText: String? = null
            var expressionText = body
            if (comma >= 0 && depthAt(body, comma) == 0) {
                val candidateStep = body.substring(0, comma)
                val candidateBody = body.substring(comma + 1)
                val probe: Double? = OeaCalcEngine.evaluate(candidateStep, isDeg)
                // A real step is a constant that parses *and* whose removal still
                // leaves a body that reads at the first term. `sum(k, 1, 10, k)` has a
                // top-level comma whose left side (`k`) does not parse as a constant,
                // so it stays the body -- which is how the plain form is distinguished
                // from the stepped one without guessing.
                val restReads: Boolean = probe != null &&
                    Parser(candidateBody, isDeg, variables + (index to from)).parse() != null
                if (restReads) {
                    // The step reads as a constant and the rest still reads as a body,
                    // so this *is* the stepped form. A step of zero is refused here
                    // rather than falling back to the unstepped reading, which would
                    // answer 55 for `sum(k, 1, 10, 0, k)` -- a number that looks like a
                    // sum and is not one.
                    if (probe == 0.0) return null
                    stepText = candidateStep
                    expressionText = candidateBody
                }
            }
            // A step that was written and does not parse is an error; a step that was
            // not written at all is 1.
            val step: Double = if (stepText != null) {
                val parsed = OeaCalcEngine.evaluate(stepText, isDeg)
                if (parsed == null || !parsed.isFinite()) return null
                parsed
            } else {
                1.0
            }
            // A step of zero would run forever, and that is the one thing worse than
            // an error: the phone simply stops answering. Refuse it.
            if (step == 0.0) return null

            // A step pointing away from `to` means no terms, and the sum of no terms
            // is 0 (the product of none is 1) -- that is arithmetic, not a failure.
            // `sum(k, 1, 0, k)` is legitimately 0.
            val expectedTerms = ((to - from) / step).let { if (it < 0) 0.0 else it }
            if (!expectedTerms.isFinite() || expectedTerms > MAX_TERMS) return null

            var accumulator = if (kind == "prod" || kind == "product") 1.0 else 0.0
            var term = from
            var taken = 0
            while ((step > 0 && term <= to + 1e-12) || (step < 0 && term >= to - 1e-12)) {
                val value = Parser(expressionText, isDeg, variables + (index to term)).parse()
                    ?.takeIf { it.isFinite() } ?: return null
                accumulator = if (kind == "prod" || kind == "product") accumulator * value
                else accumulator + value
                if (!accumulator.isFinite()) return null
                term += step
                if (++taken > MAX_TERMS) return null
            }
            return accumulator
        }

        /** Bracket depth at [at] within [text], used to find a top-level comma. */
        private fun depthAt(text: String, at: Int): Int {
            var level = 0
            for (k in 0 until at) {
                when (text[k]) {
                    '(', '[', '{' -> level++
                    ')', ']', '}' -> level--
                }
            }
            return level
        }

        /**
         * The two-argument functions.
         *
         * `logb(base, value)`: `logb(2, 8)` is 3 — the base first, as a log table is
         * read. `gcd`/`lcm` take wholes; `nCr`/`nPr` take counts. `nCr(5, 2)` is 10
         * combinations and `nPr(5, 2)` is 20 permutations; both are computed with
         * products rather than factorials so `nCr(60, 30)` is exact enough to print
         * instead of overflowing a double on the way.
         */
        private fun applyTwo(name: String, first: Double, second: Double): Double? = when (name) {
            "logb" -> if (first <= 0.0 || first == 1.0 || second <= 0.0) null
            else ln(second) / ln(first)
            "gcd" -> whole(first)?.let { a -> whole(second)?.let { b -> gcdOf(a, b) } }
            "lcm" -> whole(first)?.let { a -> whole(second)?.let { b -> lcmOf(a, b) } }
            "nCr" -> choose(whole(first), whole(second))
            "nPr" -> whole(first)?.let { n ->
                whole(second)?.let { k ->
                    if (k < 0 || n < 0 || k > n) null
                    // n!/(n-k)! as a falling product: exact for the sizes a phone
                    // calculator is asked about, and no factorial overflow on the way.
                    var result = 1.0
                    for (t in 0 until k) result *= (n - t)
                    result.takeIf { it.isFinite() && it < 9.0e15 }
                }
            }
            else -> null
        }

        private fun gcdOf(a: Long, b: Long): Double? {
            if (a == 0L && b == 0L) return null
            var x = abs(a)
            var y = abs(b)
            while (y != 0L) { val t = x % y; x = y; y = t }
            return x.toDouble()
        }

        private fun lcmOf(a: Long, b: Long): Double? {
            if (a == 0L || b == 0L) return 0.0
            val g = gcdOf(a, b)?.toLong() ?: return null
            return (abs(a) / g * abs(b)).toDouble().takeIf { it.isFinite() }
        }

        /** n choose k, by the multiplicative form, refusing nonsense rather than guessing. */
        private fun choose(n: Long?, k: Long?): Double? {
            if (n == null || k == null || k < 0 || n < 0 || k > n) return null
            val r = minOf(k, n - k)
            var result = 1.0
            for (t in 0 until r) {
                result = result * (n - t) / (t + 1)
                if (!result.isFinite()) return null
            }
            return result.roundToLong().toDouble()
        }

        private fun factorial(value: Double): Double? {
            if (value < 0 || value != floor(value) || value > OeaCalcEngine.MAX_FACTORIAL) return null
            var result = 1.0
            for (k in 2..value.toInt()) result *= k
            return result
        }

        /**
         * Applies one function to its argument, honouring the degree/radian choice.
         *
         * `tan` is the one function with a value it cannot show: at a right angle the
         * cosine is zero and the true tangent does not exist, so the identity's
         * 1.6e16 dust is reported as an error rather than printed as an answer.
         */
        private fun apply(name: String, argument: Double): Double? {
            val angle = if (isDeg) Math.toRadians(argument) else argument
            return when (name) {
                "sin" -> sin(angle)
                "cos" -> cos(angle)
                "tan" -> if (abs(cos(angle)) < OeaCalcEngine.DUST) null else tan(angle)
                // sec/cosec/cot are 1/cos, 1/sin and 1/tan, and they are *undefined*
                // exactly where those are zero rather than enormous. cos(90°) is
                // 6.1e-17, not 0, so testing the cosine directly is the only way this
                // returns an honest error instead of a number near 1.6e16.
                "sec" -> if (abs(cos(angle)) < OeaCalcEngine.DUST) null else 1.0 / cos(angle)
                "csc", "cosec" -> if (abs(sin(angle)) < OeaCalcEngine.DUST) null else 1.0 / sin(angle)
                "cot" -> if (abs(sin(angle)) < OeaCalcEngine.DUST) null else cos(angle) / sin(angle)
                "sinh" -> sinh(argument)
                "cosh" -> cosh(argument)
                "tanh" -> tanh(argument)
                // The inverse hyperbolics: asinh is defined everywhere, acosh only at
                // 1 and above, atanh only strictly inside (-1, 1). Reporting null
                // outside those is the domain, not a failure.
                "asinh" -> asinh(argument)
                "acosh" -> if (argument < 1.0) null else acosh(argument)
                "atanh" -> if (abs(argument) >= 1.0) null else atanh(argument)
                "asin", "arcsin" -> domainUnit(argument) { fromRadians(asin(argument)) }
                "acos", "arccos" -> domainUnit(argument) { fromRadians(acos(argument)) }
                "atan", "arctan" -> fromRadians(atan(argument))
                "log", "log10", "lg" -> if (argument <= 0.0) null else log10(argument)
                "log2" -> if (argument <= 0.0) null else ln(argument) / ln(2.0)
                "ln" -> if (argument <= 0.0) null else ln(argument)
                "exp" -> exp(argument)
                // `10^(x)` is written on the keypad as a power, not as a function.
                "pow10" -> 10.0.pow(argument)
                "sqrt", "√" -> if (argument < 0.0) null else sqrt(argument)
                "cbrt", "∛" -> cbrt(argument)
                "sqr" -> argument * argument
                "cube" -> argument * argument * argument
                "inv" -> if (argument == 0.0) null else 1.0 / argument
                "abs" -> abs(argument)
                // Integer-only helpers. Non-integers are refused rather than rounded:
                // a GCD of 4.5 is not a thing, and silently returning something is how
                // a calculator loses trust.
                "gcd" -> whole(argument)?.takeIf { it > 0 }?.toDouble()
                "lcm" -> whole(argument)?.takeIf { it > 0 }?.toDouble()
                "fib" -> fibonacci(whole(argument))
                else -> null
            }
        }

        /** `asin`/`acos` take exactly [-1, 1]; anything else has no real answer. */
        private inline fun domainUnit(value: Double, block: () -> Double): Double? =
            if (value < -1.0 || value > 1.0) null else block()

        /** A value that must be a non-negative whole number, or null. */
        private fun whole(value: Double): Long? =
            if (value < 0 || value != floor(value) || value > Long.MAX_VALUE.toDouble()) null
            else value.toLong()

        /**
         * `fib(n)`: 0, 1, 1, 2, 3, 5…
         *
         * The iterative form, not Binet's formula: Binet uses `pow` and starts lying
         * above about n = 70, where the golden ratio's floating error exceeds half a
         * step. Integers up to n = 78 are exact in a double; past that the answer is
         * refused, because a wrong Fibonacci number looks exactly like a right one.
         */
        private fun fibonacci(n: Long?): Double? {
            if (n == null || n > 78) return null
            var a = 0L
            var b = 1L
            for (k in 0 until n) { val t = a + b; a = b; b = t }
            return a.toDouble()
        }

        private fun fromRadians(angle: Double): Double =
            if (isDeg) Math.toDegrees(angle) else angle

        companion object {
            /**
             * The vocabulary, longest name first so `sinh` is never read as `sin`
             * followed by a stray `h`, and `asinh` never as `asin` followed by `h`.
             *
             * The names are the ones a scientific calculator actually has, plus the
             * aliases people type: `sec`/`csc`/`cosec`/`cot`, `arcsin`, `lg` (base ten),
             * `log2`, `log10`, `logb(b, x)`, `exp`, `cbrt`, `gcd`, `lcm`, `nCr`.
             *
             * `log` is base ten and `ln` is natural, as on every scientific calculator;
             * `log(8, 2)` is base-`8`-of-`2`? No — the two-argument form is
             * `logb(base, value)`, and `log(x, base)` is accepted the other way round
             * because that is how people write it in text. Both are documented in
             * [apply] so the order is never guessed at.
             */
            val FUNCTIONS = listOf(
                // The range functions are *not* here: their names carry the bracket
                // (`sum(`), and this list is matched by appending `(` itself. [RANGE]
                // is checked first, from the raw text, in [Parser.atom].
                //
                // **Longest name first, and this list is order-critical.** `cos` is a
                // prefix of `cosec`, so with `cos` earlier the parser read `cosec(30)`
                // as `cos` followed by `ec(` and returned an error. `sin`/`sinh`,
                // `asin`/`asinh` and `log`/`log2`/`log10` had the same hazard. A test
                // caught this only because the port was executed; the sort key below
                // makes the invariant explicit rather than relying on the ordering
                // that happens to be written here.
                "asinh", "acosh", "atanh",
                "arcsin", "arccos", "arctan",
                "sinh", "cosh", "tanh",
                "asin", "acos", "atan",
                "cosec", "sin", "cos", "tan", "sec", "csc", "cot",
                "log10", "log2", "logb", "log", "ln", "lg",
                "sqrt", "cbrt", "sqr", "cube", "inv", "abs", "exp", "pow10",
                "gcd", "lcm", "nCr", "nPr", "fib",
                "√", "∛"
            ).sortedByDescending { it.length }

            /**
             * Functions that take two arguments, written `f(a, b)`.
             *
             * Everything else takes one. `logb(base, value)` is deliberate: `logb(2, 8)`
             * is 3, the base first, because that is how log tables are read. The
             * single-argument `log` stays base ten.
             */
            val TWO_ARGUMENT = setOf("logb", "gcd", "lcm", "nCr", "nPr")

            /**
             * Functions that take an expression *and* a range: `sum(k, 1, 100, 1/k)`.
             *
             * Four arguments, and the range ones must be constants -- a sum whose
             * bounds depend on the summed variable has no meaning. The evaluator is
             * given the raw text and parses each part itself, so nothing here has to
             * guess where one argument ends.
             */
            val RANGE = setOf("sum(", "prod(", "sigma(", "product(")

            /**
             * Every name [evaluate] can produce, for the keypad tripwire.
             *
             * A key that inserts `name(` where no such name exists is a key that does
             * nothing: the parser reaches the bracket, finds no function and fails.
             * [OeaCalculatorKeys] is checked against this list in a unit test.
             */
            fun vocabulary(): Set<String> =
                FUNCTIONS.map { "$it(" }.toSet() + RANGE +
                    setOf("(", ")", "+", "−", "-", "×", "*", "÷", "/", "%", "^", "!", ".")
        }
    }

    /**
     * Recursive descent over [Long]. Every operation is the bit-level one the mode
     * promises: `AND`/`&`, `OR`/`|`, `XOR`/`^`, `NOT`/`~`, `<<`, `>>` (arithmetic),
     * `%` (modulo), truncating `/`.
     */
    private class ProgrammerParser(private val text: String) {
        private var i = 0

        fun atEnd(): Boolean = i >= text.length

        fun parse(): Long? = or()

        private fun or(): Long? {
            var value = xor() ?: return null
            while (true) {
                value = when {
                    text.startsWith("OR", i) -> { i += 2; value or (xor() ?: return null) }
                    text.startsWith("|", i) -> { i++; value or (xor() ?: return null) }
                    else -> return value
                }
            }
        }

        private fun xor(): Long? {
            var value = and() ?: return null
            while (true) {
                value = when {
                    text.startsWith("XOR", i) -> { i += 3; value xor (and() ?: return null) }
                    text.startsWith("^", i) -> { i++; value xor (and() ?: return null) }
                    else -> return value
                }
            }
        }

        private fun and(): Long? {
            var value = shift() ?: return null
            while (true) {
                value = when {
                    text.startsWith("AND", i) -> { i += 3; value and (shift() ?: return null) }
                    text.startsWith("&", i) -> { i++; value and (shift() ?: return null) }
                    else -> return value
                }
            }
        }

        private fun shift(): Long? {
            var value = additive() ?: return null
            while (true) {
                value = when {
                    text.startsWith("<<", i) -> { i += 2; value shl count(additive() ?: return null) }
                    text.startsWith(">>", i) -> { i += 2; value shr count(additive() ?: return null) }
                    else -> return value
                }
            }
        }

        private fun additive(): Long? {
            var value = multiplicative() ?: return null
            while (true) {
                value = when {
                    text.startsWith("+", i) -> { i++; value + (multiplicative() ?: return null) }
                    text.startsWith("-", i) -> { i++; value - (multiplicative() ?: return null) }
                    else -> return value
                }
            }
        }

        private fun multiplicative(): Long? {
            var value = unary() ?: return null
            while (true) {
                value = when {
                    text.startsWith("*", i) -> { i++; value * (unary() ?: return null) }
                    text.startsWith("%", i) -> {
                        i++
                        val divisor = unary() ?: return null
                        if (divisor == 0L) return null
                        value % divisor
                    }
                    text.startsWith("/", i) -> {
                        i++
                        val divisor = unary() ?: return null
                        if (divisor == 0L) return null
                        value / divisor
                    }
                    else -> return value
                }
            }
        }

        private fun unary(): Long? {
            if (text.startsWith("NOT", i)) { i += 3; return unary()?.inv() }
            if (text.startsWith("~", i)) { i++; return unary()?.inv() }
            if (text.startsWith("-", i)) { i++; return unary()?.let { -it } }
            if (text.startsWith("+", i)) { i++; return unary() }
            return primary()
        }

        private fun primary(): Long? {
            // Adjacent literals are separated by SEP; a literal never contains one.
            while (i < text.length && text[i] == SEP) i++
            if (i < text.length && text[i] == '(') {
                i++
                val value = or() ?: return null
                if (i >= text.length || text[i] != ')') return null
                i++
                return value
            }
            if (text.startsWith("0X", i)) { i += 2; return digits(16) }
            if (text.startsWith("0B", i)) { i += 2; return digits(2) }
            if (text.startsWith("0O", i)) { i += 2; return digits(8) }
            return digits(10)
        }

        /**
         * Reads the digits of one literal in the given base. A bare literal is
         * decimal: hex letters need their `0x`, so a mistyped `1F` is an error rather
         * than a silently different number.
         */
        private fun digits(radix: Int): Long? {
            val start = i
            while (i < text.length) {
                // `A` is a hex digit and also the first letter of `AND`, so a hex literal
                // would otherwise swallow the operator: `0x1F AND 0x0F` read as `0x1FA`.
                if (radix == 16 && text.startsWith("AND", i)) break
                val digit = Character.digit(text[i], radix)
                if (digit < 0) break
                i++
            }
            if (i == start) return null
            return java.lang.Long.parseUnsignedLong(text.substring(start, i), radix)
        }

        /** A shift count is a bit offset: only the low six bits are meaningful. */
        private fun count(value: Long): Int = (value and 63L).toInt()

        companion object {
            /** Separates two adjacent literals; not a character any literal can hold. */
            const val SEP: Char = '\u0001'
        }
    }
}
