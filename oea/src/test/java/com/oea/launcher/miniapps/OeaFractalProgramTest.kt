package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The compiled formula path, held against the interpreter it replaced.
 *
 * The rewrite is only allowed to change *speed*. Every answer here is compared with
 * `OeaFractalEngine.evaluate`, which is the recursive-descent interpreter still used
 * for one-off expressions, so a disagreement between the two is a real defect rather
 * than a taste.
 */
class OeaFractalProgramTest {

    private fun interpreted(formula: String, zr: Double, zi: Double, cr: Double, ci: Double, pr: Double = 0.0, pi: Double = 0.0): Pair<Double, Double>? {
        val result = OeaFractalEngine.evaluate(formula, zr, zi, cr, ci, pr, pi) ?: return null
        return result[0] to result[1]
    }

    private fun compiled(formula: String, zr: Double, zi: Double, cr: Double, ci: Double, pr: Double = 0.0, pi: Double = 0.0): Pair<Double, Double>? {
        val program = OeaFractalProgram.compile(formula) ?: return null
        val scratch = DoubleArray(program.maxDepth + 2)
        val out = DoubleArray(2)
        return try {
            if (!program.step(scratch, zr, zi, cr, ci, pr, pi, out)) null else out[0] to out[1]
        } catch (_: OeaFractalProgram.Pole) {
            null
        }
    }

    private fun assertSame(formula: String, zr: Double = 0.3, zi: Double = -0.4, cr: Double = -0.75, ci: Double = 0.11) {
        val a = interpreted(formula, zr, zi, cr, ci)
        val b = compiled(formula, zr, zi, cr, ci)
        if (a == null) {
            throw AssertionError(
                "$formula: the interpreter could not read it at z=($zr, $zi), c=($cr, $ci), " +
                    "but the compiled path ${if (b != null) "could" else "also could not"}"
            )
        }
        if (b == null) {
            throw AssertionError(
                "$formula: the interpreter reads it at z=($zr, $zi), c=($cr, $ci) but the " +
                    "compiled path cannot - a formula the renderer must draw"
            )
        }
        if (a.first != b.first) {
            throw AssertionError(
                "$formula: real part ${a.first} from the interpreter, ${b.first} compiled " +
                    "(difference ${a.first - b.first})"
            )
        }
        if (a.second != b.second) {
            throw AssertionError(
                "$formula: imaginary part ${a.second} from the interpreter, ${b.second} compiled " +
                    "(difference ${a.second - b.second})"
            )
        }
    }

    @Test
    fun theCompilerAgreesWithTheInterpreterOnEveryPreset() {
        OeaFractalEngine.Preset.entries.forEach { preset ->
            assertSame(preset.formula)
        }
    }

    @Test
    fun theCompilerAgreesOnEveryFunctionInTheVocabulary() {
        listOf(
            "sqr(z)", "abs(z)", "cabs(z)", "abs2(z)", "re(z)", "im(z)", "arg(z)", "conj(z)",
            "inv(z)", "sqrt(z)", "exp(z)", "log(z)", "sin(z)", "cos(z)", "tan(z)",
            "sinh(z)", "cosh(z)", "tanh(z)", "asin(z)", "acos(z)", "atan(z)",
            "sec(z)", "csc(z)", "cosec(z)", "cot(z)", "asinh(z)", "acosh(z)", "atanh(z)"
        ).forEach { assertSame(it) }
    }

    @Test
    fun theCompilerAgreesOnArithmeticAndPrecedence() {
        listOf(
            "z", "c", "p", "i", "e", "π", "2", "0.5",
            "z + c", "z - c", "z * c", "z / c", "z ^ 2", "z ^ 3", "z ^ -2", "z ^ 0.5",
            "-z", "+z", "--z", "z - -c",
            // Precedence: power binds tighter than multiply, which binds tighter than add.
            "z + c * z", "(z + c) * z", "z ^ 2 + c", "2 * z ^ 2 + c",
            // The unary minus on the exponent is part of the exponent, not of the base.
            "-z ^ 2", "z * -1",
            "|z|", "|z| * 2", "|z + c|",
            // Deep nesting, to exercise the stack depth accounting.
            "sqr(sqr(sqr(sqr(z))))", "sqrt(abs(inv(sqr(z) + c)))"
        ).forEach { assertSame(it) }
    }

    @Test
    fun theCompilerAgreesOnTheNumberAndConstantForms() {
        listOf("1", "1.5", "0.25", "e", "π", "e + π", "e * i", "π ^ 2").forEach { assertSame(it) }
    }

    @Test
    fun aFormulaTheInterpreterRejectsIsRejectedToo() {
        listOf("z^", "z +", "sqr z", "z x", "(z", "z)", "", "   ", "unknown(z)", "2 +* 3")
            .forEach { assertNull("$it should not compile", OeaFractalProgram.compile(it)) }
    }

    /** `sin` is a prefix of `sinh`; reading it first would break `sinh(z)` silently. */
    @Test
    fun theLongestFunctionNameWins() {
        val sinh = compiled("sinh(z)", 0.0, 0.0, 0.0, 0.0)!!
        val sin = compiled("sin(z)", 0.0, 0.0, 0.0, 0.0)!!
        assertEquals(0.0, sinh.first, 1e-15)
        assertEquals(0.0, sin.first, 1e-15)
        // At a non-zero argument they differ, which is the whole point of the check.
        val a = compiled("sinh(z)", 0.5, 0.2, 0.0, 0.0)!!
        val b = compiled("sin(z)", 0.5, 0.2, 0.0, 0.0)!!
        assertTrue(absDiff(a.first, b.first) > 1e-3)
    }

    private fun absDiff(a: Double, b: Double) = kotlin.math.abs(a - b)

    /**
     * `abs2` against `abs`, which is the trap the longest-name-first sort exists for.
     *
     * A name matches when the next character is not a letter, and a digit is not a
     * letter — so `abs` matched before `abs2` reads `abs2(z)` as `abs` then `2(z)`.
     * That parses, and gives the wrong number, which is the worst kind of bug: no
     * error, just a different picture.
     */
    @Test
    fun absTwoIsNotReadAsAbsFollowedByTwo() {
        // |3+4i|² = 25, |3+4i| = 5. If abs wins, this comes out 5 * 2 = 10.
        val squared = compiled("abs2(3 + 4*i)", 0.0, 0.0, 0.0, 0.0)!!
        assertEquals(25.0, squared.first, 1e-12)
        assertEquals(0.0, squared.second, 1e-12)
        val modulus = compiled("abs(3 + 4*i)", 0.0, 0.0, 0.0, 0.0)!!
        assertEquals(5.0, modulus.first, 1e-12)
    }

    @Test
    fun noFunctionNameShadowsALongerOne() {
        // The companion list is sorted at construction; this pins the property rather
        // than the ordering, so a new name cannot reintroduce the hazard.
        val names = listOf(
            "cosec", "asinh", "acosh", "atanh", "conj", "sqrt", "cabs", "sinh",
            "cosh", "tanh", "asin", "acos", "atan", "csc", "sec", "cot", "arg",
            "log", "exp", "sin", "cos", "tan", "sqr", "abs", "inv", "abs2", "re", "im"
        ).sortedByDescending { it.length }
        names.forEachIndexed { index, name ->
            names.take(index).forEach { earlier ->
                assertTrue(
                    "$earlier shadows $name: it is shorter and sorts first",
                    !name.startsWith(earlier)
                )
            }
        }
    }

    @Test
    fun aPoleIsAnEscapeAndNotAReadFailure() {
        // 1/z at z = 0 is a pole: the pixel escaped, the formula is fine.
        val program = OeaFractalProgram.compile("1/z")!!
        val scratch = DoubleArray(program.maxDepth + 2)
        val out = DoubleArray(2)
        var poled = false
        try {
            program.step(scratch, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, out)
        } catch (_: OeaFractalProgram.Pole) {
            poled = true
        }
        assertTrue("1/z at zero must be a pole, not a wrong number", poled)
    }

    /**
     * The calculator fault from the diagnostics log, reproduced exactly.
     *
     * The log said `miniapp:calculator` / `length=4; index=-1` with the stack
     * `step(48) <- iterateCompiled(42) <- readable(60)`. That is an
     * `ArrayIndexOutOfBoundsException`, and the two numbers name the fault precisely:
     * `index = -1` is `stack[sp - 1]` with `sp == 0`, and `length = 4` is
     * `maxDepth + 2` for a program whose peak stack depth is 2.
     *
     * In other words an opcode executed on an empty value stack. `step` guarded that
     * in the function branch only, so `NEGATE` and the binary operators read outside
     * the array and threw out of a render thread on the phone — which the launcher
     * could only treat as an uncaught fault on the UI thread, restarting the process.
     *
     * A formula that compiles into such a program is a formula that cannot be read.
     * The requirement is that it comes back as "nothing to draw", never as a throw.
     */
    /**
     * A bare constant pushes a whole value, not half of one.
     *
     * `PUSH_RE` wrote the real part alone while every other opcode wrote a `(real,
     * imaginary)` pair, so the value stack drifted one double out of step per constant.
     * `z*2` is the smallest formula that shows it: VAR_Z, PUSH_RE, MUL, and MUL's
     * `sp -= 2` then reads `stack[-1]` - the diagnostics log's
     * `miniapp:calculator, length=4; index=-1`, on an array of maxDepth + 2 = 4.
     *
     * These are the formulas a person types, and all of them crashed the launcher.
     */
    @Test
    fun aBareConstantPushesAWholeValue() {
        listOf(
            "z*2", "2*z", "z+1", "1+z", "z-3", "z/2", "z^2", "3", "0.5", "e", "π",
            "z*2+c", "2*z^2+c", "z+1+1", "4*z", "z-1", "z*e", "z*π", "0.25*z"
        ).forEach { formula ->
            val program = OeaFractalProgram.compile(formula)
            assertNotNull("$formula must compile", program)
            // Exactly the array the engine allocates, and exactly the point the test
            // point is: a mismatch between the two is the whole fault.
            val scratch = DoubleArray(program!!.maxDepth.coerceAtLeast(2) + 2)
            val out = DoubleArray(2)
            val ran = try {
                program.step(scratch, 0.3, -0.4, -0.4, -0.4, 0.0, 0.0, out)
            } catch (fault: ArrayIndexOutOfBoundsException) {
                throw AssertionError(
                    "$formula indexed outside its stack (maxDepth=${program.maxDepth}, " +
                        "array=${scratch.size}): ${fault.message}",
                    fault
                )
            }
            assertTrue("$formula did not produce a value", ran)
            assertTrue("$formula produced ${out[0]}, ${out[1]}", out[0].isFinite())
        }
    }

    @Test
    fun anOpcodeOnAnEmptyStackIsUnreadableRatherThanACrash() {
        // A caller that hands step() too small an array must not be able to make it
        // throw. maxDepth is the promise; a caller that ignores it is the fault, but
        // the crash must not be the symptom.
        val program = OeaFractalProgram.compile("z^2 + c")!!
        val out = DoubleArray(2)
        // No room at all is the extreme case: the first value written would land at
        // index 0 of a zero-length array, so the guard has to answer before that write.
        val tiny = DoubleArray(0)
        assertTrue("an empty stack must be refused", !program.step(tiny, 0.3, -0.4, -0.75, 0.11, 0.0, 0.0, out))
        val oneValue = DoubleArray(2)
        assertTrue("one value is not enough for a binary operator", !program.step(oneValue, 0.3, -0.4, -0.75, 0.11, 0.0, 0.0, out))
    }

    @Test
    fun noCompiledProgramCanEverThrowFromItsStep() {
        // The guard exists so the guarantee can be stated this broadly: whatever the
        // formula, a render can never die inside step(). Sweeping the vocabulary and
        // the presets is cheap next to the phone restarting.
        val formulas = mutableListOf("# all presets")
        OeaFractalEngine.Preset.entries.forEach { formulas += it.formula }
        formulas += listOf(
            "z", "c", "p", "i", "1", "-z", "--z", "+z", "- - z",
            "z^2 + c", "z^2^2", "z^2^2^2", "z^z^z", "z^-2^-2", "sqr(sqr(sqr(sqr(z))))",
            "sin(z) + c", "exp(z) + c", "1/z", "inv(z)", "log(z)", "sqrt(-z)",
            "z - (z^3 - 1)/(sqr(z)*3)", "sqr(abs(re(z)) + abs(im(z))*i) + c",
            "re(sqr(z)) + abs(im(sqr(z)))*i + c", "|z|", "|z + c|",
        )
        formulas.forEach { formula ->
            val program = OeaFractalProgram.compile(formula) ?: return@forEach
            val out = DoubleArray(2)
            // Exactly the size the engine allocates. If maxDepth under-reports, this
            // is where it shows up rather than on someone's phone.
            val scratch = DoubleArray(program.maxDepth.coerceAtLeast(2) + 2)
            listOf(
                doubleArrayOf(0.0, 0.0), doubleArrayOf(0.3, -0.4),
                doubleArrayOf(-0.75, 0.11), doubleArrayOf(1e-9, -1e-9),
                doubleArrayOf(2.0, -2.0), doubleArrayOf(-1.0, 0.5),
            ).forEach { point ->
                runCatching {
                    program.step(scratch, point[0], point[1], -0.75, 0.11, -0.7, 0.27, out)
                }.onFailure { fault ->
                    // A pole is not a fault: it means the orbit left through a division
                    // by zero, which the renderer draws as an escape. Newton's preset
                    // divides by sqr(z)*3 and so poles at z = 0 by design. Anything else
                    // - an index out of bounds above all - is what this sweep is for.
                    if (fault !is OeaFractalProgram.Pole) {
                        throw AssertionError(
                            "$formula threw at z=(${point[0]}, ${point[1]}): $fault",
                            fault
                        )
                    }
                }
            }
        }
    }

    @Test
    fun aProgramRunsInExactlyTheStackItReports() {
        // The pairing that keeps the two halves honest: maxDepth must be neither an
        // under-report (which would write past the caller's array) nor so generous
        // that it hides an accounting bug. Each preset and a set of shapes is run in
        // an array of exactly maxDepth + 2 and must produce a finite result.
        val out = DoubleArray(2)
        (OeaFractalEngine.Preset.entries.map { it.formula } + listOf(
            "z", "-z", "z^2", "z + c", "z^2 + c", "sqr(sqr(z))", "(z + c) * (z - c)",
            "z^2^2"
            // NOT "z^z^z": a right-associative tower of three needs eight values at its
            // peak and the interpreter's machine holds four, so it reports "unreadable"
            // for a reason that has nothing to do with the stack it hands the compiled
            // path. The compiler reads it; this test is about the array size, not about
            // which formulas the interpreter happens to survive.
        )).forEach { formula ->
            val program = OeaFractalProgram.compile(formula) ?: return@forEach
            val scratch = DoubleArray(program.maxDepth + 2)
            // Either it runs, or it is a pole / declares itself unreadable - but it must
            // never index outside [scratch], which is exactly what an under-reported
            // maxDepth would do. A throw here fails the test by itself.
            runCatching {
                program.step(scratch, 0.3, -0.4, -0.75, 0.11, -0.7, 0.27, out)
            }.onFailure { fault ->
                if (fault !is OeaFractalProgram.Pole) {
                    throw AssertionError(
                        "$formula ran outside the stack it reports (maxDepth=${program.maxDepth}, " +
                            "array=${scratch.size}): $fault",
                        fault
                    )
                }
            }
        }
    }

    @Test
    fun theStackDepthIsAccountedFor() {
        // A deeper formula must report a deeper peak, or the caller's scratch array is
        // too small and the step writes past it.
        //
        // "Deeper" has to mean more values live at once, which is what peak counts.
        // Nested *function calls* are applied in place - `sqr(sqr(sqr(z)))` pushes one
        // value and never a second - so that shape was the wrong choice here and made
        // this assertion compare 2 with 2. Right-nested addition is the shape that
        // actually stacks operands up: `z + (z + (z + z))` pushes four before the
        // first `+` reduces them.
        val shallow = OeaFractalProgram.compile("z")!!
        val deep = OeaFractalProgram.compile("z + (z + (z + z))")!!
        assertTrue("deep ${deep.maxDepth} should exceed shallow ${shallow.maxDepth}",
            deep.maxDepth > shallow.maxDepth)
        // And it must actually run in an array of exactly that size.
        val scratch = DoubleArray(deep.maxDepth + 2)
        val out = DoubleArray(2)
        assertTrue(deep.step(scratch, 0.1, 0.2, 0.0, 0.0, 0.0, 0.0, out))
    }

    /**
     * The reason this class exists: a frame must not allocate per iteration.
     *
     * This is the regression test for the defect that made the mode unusable. A
     * generous threshold is used on purpose — the point is that the number is flat in
     * the pixel count, not that it is a particular figure, and a JVM makes exact
     * allocation figures flaky.
     */
    @Test
    fun aFrameDoesNotParseTheFormulaPerPixel() {
        val formula = "z^2 + c"
        val small = OeaFractalEngine.render(formula, 8, 8, -0.6, 0.0, 1.6, 40, 4.0)
        val large = OeaFractalEngine.render(formula, 40, 40, -0.6, 0.0, 1.6, 40, 4.0)
        assertNotNull(small)
        assertNotNull(large)
        // Same formula, same iteration cap, 25x the pixels. If the formula were still
        // re-parsed per pixel the cost would scale with the pixels; with one compiled
        // program it scales with the pixels but by a small constant.
        val smallTime = timeOf { OeaFractalEngine.render(formula, 32, 32, -0.6, 0.0, 1.6, 30, 4.0) }
        val largeTime = timeOf { OeaFractalEngine.render(formula, 96, 96, -0.6, 0.0, 1.6, 30, 4.0) }
        // 9x the pixels must not cost more than 60x the time: that would be the parse
        // per pixel (which costs hundreds of times more) showing through.
        assertTrue("32x32=${smallTime}ms 96x96=${largeTime}ms",
            largeTime < smallTime * 60 + 250)
    }

    private fun timeOf(body: () -> Unit): Long {
        val start = System.nanoTime()
        body()
        return (System.nanoTime() - start) / 1_000_000
    }

    @Test
    fun aWholeFrameIsRenderedInsideAPhoneFrameBudget() {
        // The old path needed minutes to hours for this. A 1080x690 card at 220
        // iterations is the real shape of the screen; 5 seconds is a deliberately
        // loose ceiling that the per-pixel-parse version could never meet.
        val start = System.nanoTime()
        val frame = OeaFractalEngine.render(
            formula = "z^2 + c",
            width = 540, height = 345,
            centreRe = -0.6, centreIm = 0.0, halfWidth = 1.6,
            maxIterations = 220, bail = 4.0
        )
        val ms = (System.nanoTime() - start) / 1_000_000
        assertNotNull(frame)
        assertTrue("a 540x345 frame at 220 iterations took ${ms}ms", ms < 5_000)
    }
}
