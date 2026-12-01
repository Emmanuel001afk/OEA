package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.math.pow

/**
 * The arithmetic the calculator can get wrong without crashing.
 *
 * A calculator fails quietly: `2^3^2` evaluating to 64 instead of 512, a tangent at a
 * right angle printing 1.6e16, a comma-decimal phone printing a result its own parser
 * cannot read back, a programmer mode promising four bases and showing none. None of
 * that throws, so all of it is pinned here.
 */
class OeaCalcEngineTest {

    // ---------------------------------------------------------------- formatting

    @Test
    fun formatKeepsTwelveSignificantDigits() {
        assertEquals("0.333333333333", OeaCalcEngine.format(1.0 / 3.0))
        assertEquals("0.666666666667", OeaCalcEngine.format(2.0 / 3.0))
        assertEquals("1.41421356237", OeaCalcEngine.format(kotlin.math.sqrt(2.0)))
        assertEquals("3.14285714286", OeaCalcEngine.format(22.0 / 7.0))
    }

    @Test
    fun formatHidesBinaryDust() {
        assertEquals("0.3", OeaCalcEngine.format(0.1 + 0.2))
        assertEquals("1", OeaCalcEngine.format(1.0 / 3.0 * 3.0))
    }

    @Test
    fun formatNeverUsesAnExponentOrAComma() {
        // The old formatter used the device locale and switched to `%.8f`, which the
        // parser cannot read back; this one always emits plain digits with a dot.
        assertEquals("100000000000000000000", OeaCalcEngine.format(1e20))
        assertEquals("0.000000001", OeaCalcEngine.format(1e-9))
        assertEquals("479001600", OeaCalcEngine.format(479001600.0))
        assertEquals("-2.5", OeaCalcEngine.format(-2.5))
    }

    @Test
    fun formatCallsDustZero() {
        assertEquals("0", OeaCalcEngine.format(1e-13))
        assertEquals("0", OeaCalcEngine.format(-0.0))
        assertEquals("0", OeaCalcEngine.format(0.0))
    }

    @Test
    fun formatSaysErrorOnlyForNonNumbers() {
        assertEquals("Error", OeaCalcEngine.format(Double.NaN))
        assertEquals("Error", OeaCalcEngine.format(Double.POSITIVE_INFINITY))
        assertEquals("Error", OeaCalcEngine.format(Double.NEGATIVE_INFINITY))
    }

    @Test
    fun everyFormattedNumberCanBeUsedAgain() {
        listOf(1.0 / 3.0, 22.0 / 7.0, -0.125, 1e-9, 123456.789, 1e18).forEach { value ->
            val text = OeaCalcEngine.format(value)
            assertTrue("$text should parse back", OeaCalcEngine.reusable(text))
            assertEquals(value, OeaCalcEngine.evaluate(text)!!, kotlin.math.abs(value) * 1e-11 + 1e-12)
        }
        assertFalse(OeaCalcEngine.reusable("Error"))
    }

    @Test
    fun commaDecimalPhonesGetDotDecimals() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            // The bug this pins: `"%.8f".format(1.5)` is "1,50000000" in Germany, the
            // result was written back into the entry field, and the parser — which only
            // knows `.` — could not read it, so the next operator produced "Error".
            assertEquals("1.5", OeaCalcEngine.format(1.5))
            assertEquals(2.5, OeaCalcEngine.evaluate("1.5+1")!!, 1e-9)
            assertEquals("0.5", OeaCalcEngine.format(OeaCalcEngine.evaluate("1÷2")!!))
            // The converter's formatter shares the rule, which is why "send to calculator"
            // now hands over a number instead of "1,609344" or "1.609344e+00".
            assertEquals("1.5", OeaUnits.show(1.5))
            assertEquals("1609.344", OeaUnits.show(1609.344))
        } finally {
            Locale.setDefault(previous)
        }
    }

    // ----------------------------------------------------------------- evaluation

    @Test
    fun multiplicationBindsTighterThanAddition() {
        assertEquals(14.0, OeaCalcEngine.evaluate("2+3×4")!!, 1e-9)
        assertEquals(20.0, OeaCalcEngine.evaluate("(2+3)×4")!!, 1e-9)
        assertEquals(41.0, OeaCalcEngine.evaluate("6×7−2÷2")!!, 1e-9)
    }

    @Test
    fun powerIsRightAssociative() {
        // 2^(3^2) = 512. The old parser looped left to right and said 64 — and the
        // launcher's search box said 512, so one expression had two answers.
        assertEquals(512.0, OeaCalcEngine.evaluate("2^3^2")!!, 1e-9)
        assertEquals(64.0, OeaCalcEngine.evaluate("(2^3)^2")!!, 1e-9)
    }

    @Test
    fun aMinusSignBindsLooserThanAPower() {
        assertEquals(-4.0, OeaCalcEngine.evaluate("-2^2")!!, 1e-9)
        assertEquals(-8.0, OeaCalcEngine.evaluate("-2^3")!!, 1e-9)
        assertEquals(0.125, OeaCalcEngine.evaluate("2^-3")!!, 1e-9)
        assertEquals(4.0, OeaCalcEngine.evaluate("(-2)^2")!!, 1e-9)
    }

    @Test
    fun factorialBindsToTheNumberNotTheSign() {
        assertEquals(6.0, OeaCalcEngine.evaluate("3!")!!, 1e-9)
        assertEquals(-6.0, OeaCalcEngine.evaluate("-3!")!!, 1e-9)
        assertEquals(3628800.0, OeaCalcEngine.evaluate("10!")!!, 1e-9)
        assertEquals(1.0, OeaCalcEngine.evaluate("0!")!!, 1e-9)
        assertNull(OeaCalcEngine.evaluate("3.5!"))
        assertNull(OeaCalcEngine.evaluate("(-1)!"))
        assertNull(OeaCalcEngine.evaluate("171!"))
    }

    @Test
    fun aTrailingPercentIsPercentOfTheLeftSide() {
        // The reason anyone opens a calculator: VAT, a discount, a tip.
        assertEquals(220.0, OeaCalcEngine.evaluate("200+10%")!!, 1e-9)
        assertEquals(180.0, OeaCalcEngine.evaluate("200−10%")!!, 1e-9)
        assertEquals(220.0, OeaCalcEngine.evaluate("200+(10%)")!!, 1e-9)
        assertEquals(105.0, OeaCalcEngine.evaluate("100+5%")!!, 1e-9)
        assertEquals(225.0, OeaCalcEngine.evaluate("200+10%+5")!!, 1e-9)
    }

    @Test
    fun percentInAProductIsJustAHundredth() {
        assertEquals(20.0, OeaCalcEngine.evaluate("200×10%")!!, 1e-9)
        // A term that merely ends in a percentage is not a percentage of the left side.
        assertEquals(2.3, OeaCalcEngine.evaluate("2+3×10%")!!, 1e-9)
        assertEquals(0.5, OeaCalcEngine.evaluate("50%")!!, 1e-9)
        assertEquals(5.1, OeaCalcEngine.evaluate("10%+5")!!, 1e-9)
    }

    @Test
    fun trigonometryFollowsTheChosenAngleUnit() {
        assertEquals(0.5, OeaCalcEngine.evaluate("sin(30)")!!, 1e-9)
        assertEquals(1.0, OeaCalcEngine.evaluate("tan(45)")!!, 1e-9)
        assertEquals(90.0, OeaCalcEngine.evaluate("asin(1)")!!, 1e-9)
        assertEquals(1.0, OeaCalcEngine.evaluate("sin(π÷2)", isDeg = false)!!, 1e-9)
        assertEquals(kotlin.math.PI / 2.0, OeaCalcEngine.evaluate("asin(1)", isDeg = false)!!, 1e-9)
    }

    @Test
    fun aTangentAtARightAngleIsNotANumber() {
        // tan(90°) is 1.633e16 if you trust the identity's dust; the true tangent does
        // not exist, and printing that number was a lie.
        assertNull(OeaCalcEngine.evaluate("tan(90)"))
        assertNull(OeaCalcEngine.evaluate("tan(270)"))
        assertNull(OeaCalcEngine.evaluate("tan(-90)"))
    }

    @Test
    fun answersOutsideTheDomainAreNull() {
        assertNull(OeaCalcEngine.evaluate("√(-1)"))
        assertNull(OeaCalcEngine.evaluate("sqrt(-1)"))
        assertNull(OeaCalcEngine.evaluate("log(0)"))
        assertNull(OeaCalcEngine.evaluate("ln(0)"))
        assertNull(OeaCalcEngine.evaluate("asin(2)"))
        assertNull(OeaCalcEngine.evaluate("1÷0"))
        assertNull(OeaCalcEngine.evaluate("0÷0"))
    }

    @Test
    fun aHalfTypedExpressionIsNotAnError() {
        assertEquals(5.0, OeaCalcEngine.evaluate("5+")!!, 1e-9)
        assertEquals(5.0, OeaCalcEngine.evaluate("5×")!!, 1e-9)
        assertEquals(5.0, OeaCalcEngine.evaluate("5^")!!, 1e-9)
    }

    @Test
    fun nonsenseIsNullRatherThanAGuess() {
        assertNull(OeaCalcEngine.evaluate(""))
        assertNull(OeaCalcEngine.evaluate("   "))
        assertNull(OeaCalcEngine.evaluate("5+×3"))
        assertNull(OeaCalcEngine.evaluate("(5"))
        assertNull(OeaCalcEngine.evaluate("foo(2)"))
        assertNull(OeaCalcEngine.evaluate("Error"))
    }

    @Test
    fun constantsAreTheRealOnes() {
        assertEquals(kotlin.math.PI * 2, OeaCalcEngine.evaluate("π×2")!!, 1e-9)
        assertEquals(kotlin.math.E, OeaCalcEngine.evaluate("e")!!, 1e-9)
        assertEquals(1.0, OeaCalcEngine.evaluate("ln(e)")!!, 1e-9)
    }

    @Test
    fun theSecondPageFunctionsExist() {
        assertEquals(100.0, OeaCalcEngine.evaluate("10^(2)")!!, 1e-9)
        assertEquals(9.0, OeaCalcEngine.evaluate("sqr(3)")!!, 1e-9)
        assertEquals(0.25, OeaCalcEngine.evaluate("inv(4)")!!, 1e-9)
        assertEquals(7.0, OeaCalcEngine.evaluate("abs(-7)")!!, 1e-9)
        assertEquals(60.0, OeaCalcEngine.evaluate("acos(0.5)")!!, 1e-9)
        assertTrue(OeaCalcEngine.evaluate("sinh(1)")!! > 1.17)
        assertTrue(OeaCalcEngine.evaluate("tanh(1)")!! < 0.77)
    }

    // ------------------------------------------------------------------- graphing

    @Test
    fun theGraphPlotsInRadians() {
        // The old graph evaluated with isDeg = true, so its own default `sin(x)` was a
        // dozen degrees wide and looked like a straight line.
        assertEquals(1.0, OeaCalcEngine.sample("sin(x)", kotlin.math.PI / 2)!!, 1e-9)
        assertEquals(0.0, OeaCalcEngine.sample("sin(x)", kotlin.math.PI)!!, 1e-9)
    }

    @Test
    fun theGraphBracketsTheSampleItSubstitutes() {
        assertEquals(9.0, OeaCalcEngine.sample("x^2", -3.0)!!, 1e-9)
        assertEquals(4.0, OeaCalcEngine.sample("x^2", 2.0)!!, 1e-9)
        assertEquals(-4.0, OeaCalcEngine.sample("-x^2", 2.0)!!, 1e-9)
    }

    @Test
    fun theGraphHasNoPointWhereTheFunctionHasNone() {
        assertNull(OeaCalcEngine.sample("1/x", 0.0))
        assertNull(OeaCalcEngine.sample("√(x)", -1.0))
        assertNull(OeaCalcEngine.sample("   ", 1.0))
    }

    // ------------------------------------------- the functions a scientific calc has

    @Test
    fun secCosecAndCotExistAndAreReciprocals() {
        // The reported gap: sec and cosec could not be typed at all. They are 1/cos,
        // 1/sin and 1/tan -- and `cosec` is the same function as `csc`.
        assertEquals(2.0, OeaCalcEngine.evaluate("sec(60)")!!, 1e-9)
        assertEquals(2.0, OeaCalcEngine.evaluate("csc(30)")!!, 1e-9)
        assertEquals(2.0, OeaCalcEngine.evaluate("cosec(30)")!!, 1e-9)
        assertEquals(1.0, OeaCalcEngine.evaluate("cot(45)")!!, 1e-9)
        assertEquals(1.0 / kotlin.math.cos(1.0), OeaCalcEngine.evaluate("sec(1)", isDeg = false)!!, 1e-9)
    }

    @Test
    fun theVocabularyIsMatchedLongestFirst() {
        // `cos` is a prefix of `cosec`, and `log` of `log2`/`log10`. Read shortest
        // first, `cosec(30)` parses as `cos` followed by `ec(` and fails while every
        // other name still works -- so this is pinned name by name.
        assertEquals(2.0, OeaCalcEngine.evaluate("cosec(30)")!!, 1e-9)
        assertEquals(3.0, OeaCalcEngine.evaluate("log10(1000)")!!, 1e-9)
        assertEquals(3.0, OeaCalcEngine.evaluate("log2(8)")!!, 1e-9)
        assertEquals(1.0, OeaCalcEngine.evaluate("sinh(asinh(1))")!!, 1e-9)
        assertTrue(OeaCalcEngine.evaluate("asinh(1)")!! < 1.0)
    }

    @Test
    fun secCosecAndCotAreUndefinedWhereTheirReciprocalIsZero() {
        // The whole point of adding them honestly. cos(90°) is 6.1e-17, not 0, so a
        // naive 1/cos prints 1.6e16 as if that were the secant; the secant at a right
        // angle does not exist.
        assertNull(OeaCalcEngine.evaluate("sec(90)"))
        assertNull(OeaCalcEngine.evaluate("sec(270)"))
        assertNull(OeaCalcEngine.evaluate("cosec(0)"))
        assertNull(OeaCalcEngine.evaluate("cosec(180)"))
        assertNull(OeaCalcEngine.evaluate("cot(0)"))
        assertNull(OeaCalcEngine.evaluate("cot(180)"))
    }

    @Test
    fun theRestOfTheScientificVocabularyExists() {
        assertEquals(1.0, OeaCalcEngine.evaluate("sinh(asinh(1))")!!, 1e-9)
        assertEquals(1.0, OeaCalcEngine.evaluate("cosh(acosh(1))")!!, 1e-9)
        assertTrue(OeaCalcEngine.evaluate("tanh(atanh(0.5))")!! > 0.49)
        assertEquals(3.0, OeaCalcEngine.evaluate("log2(8)")!!, 1e-9)
        assertEquals(3.0, OeaCalcEngine.evaluate("logb(2, 8)")!!, 1e-9)
        assertEquals(2.0, OeaCalcEngine.evaluate("cbrt(8)")!!, 1e-9)
        assertEquals(kotlin.math.E, OeaCalcEngine.evaluate("exp(1)")!!, 1e-9)
        assertEquals(30.0, OeaCalcEngine.evaluate("arcsin(0.5)")!!, 1e-9)
        assertEquals(1.0, OeaCalcEngine.evaluate("lg(10)")!!, 1e-9)
        assertEquals(6.0, OeaCalcEngine.evaluate("gcd(12, 18)")!!, 1e-9)
        assertEquals(36.0, OeaCalcEngine.evaluate("lcm(12, 18)")!!, 1e-9)
        assertEquals(10.0, OeaCalcEngine.evaluate("nCr(5, 2)")!!, 1e-9)
        assertEquals(20.0, OeaCalcEngine.evaluate("nPr(5, 2)")!!, 1e-9)
        assertEquals(55.0, OeaCalcEngine.evaluate("fib(10)")!!, 1e-9)
    }

    @Test
    fun theNewFunctionsKeepTheirDomains() {
        assertNull(OeaCalcEngine.evaluate("acosh(0.5)"))
        assertNull(OeaCalcEngine.evaluate("atanh(1)"))
        assertNull(OeaCalcEngine.evaluate("atanh(-1)"))
        assertNull(OeaCalcEngine.evaluate("log2(0)"))
        assertNull(OeaCalcEngine.evaluate("logb(1, 8)"))
        assertNull(OeaCalcEngine.evaluate("gcd(4.5, 2)"))
        assertNull(OeaCalcEngine.evaluate("nCr(2, 5)"))
        assertNull(OeaCalcEngine.evaluate("fib(-1)"))
        // 79 is past the exact range of a double: a wrong Fibonacci number looks
        // exactly like a right one, so it is refused instead.
        assertNull(OeaCalcEngine.evaluate("fib(79)"))
    }

    @Test
    fun sigmaSumsAndProducts() {
        // sum(index, from, to, expression) -- the notation on the sigma key.
        assertEquals(55.0, OeaCalcEngine.evaluate("sum(k, 1, 10, k)")!!, 1e-9)
        assertEquals(385.0, OeaCalcEngine.evaluate("sum(k, 1, 10, k²)")!!, 1e-9)
        assertEquals(385.0, OeaCalcEngine.evaluate("sum(k, 1, 10, k^2)")!!, 1e-9)
        assertEquals(120.0, OeaCalcEngine.evaluate("prod(k, 1, 5, k)")!!, 1e-9)
        // 1 + 1.5 + 2 with a step of a half.
        assertEquals(4.5, OeaCalcEngine.evaluate("sum(k, 1, 2, 0.5, k)")!!, 1e-9)
        // The body may hold its own commas: gcd(k, 6) is a two-argument function, and
        // reading the range's comma out of it would split the wrong place.
        assertEquals(15.0, OeaCalcEngine.evaluate("sum(k, 1, 6, gcd(k, 6))")!!, 1e-9)
        // A descending range sums downwards; an empty range is 0, which is the honest
        // answer for a sum with no terms.
        assertEquals(0.0, OeaCalcEngine.evaluate("sum(k, 1, 0, k)")!!, 1e-9)
    }

    @Test
    fun aSigmaThatCannotBeReadIsNotHalfASum() {
        // A step of zero would run forever; a body with a hole in it is not a sum.
        assertNull(OeaCalcEngine.evaluate("sum(k, 1, 10, 0, k)"))
        assertNull(OeaCalcEngine.evaluate("sum(k, 1, 10, foo(k))"))
        assertNull(OeaCalcEngine.evaluate("sum(k, 1, 10000000, k)"))
        assertNull(OeaCalcEngine.evaluate("sum(1, 1, 10, k)"))
    }

    // -------------------------------------------------- the plot, and its grid

    @Test
    fun thePlotCanVaryEitherAxis() {
        // y = f(y) is a vertical line written the other way round; the graph could
        // only ever substitute x, so half of what a person types could not be drawn.
        assertEquals(2.0, OeaCalcEngine.sample("y^2", "y", kotlin.math.sqrt(2.0))!!, 1e-9)
        assertEquals(0.5, OeaCalcEngine.sample("y/4", "y", 2.0)!!, 1e-9)
        // The same expression, read along either axis: a vertical line y = 2 is the
        // constant 2 in x, and a flat line y = 2 is the constant 2 in y.
        assertEquals(2.0, OeaCalcEngine.sample("2", "y", 7.0)!!, 1e-9)
        assertEquals(2.0, OeaCalcEngine.sample("2", "x", -7.0)!!, 1e-9)
    }

    @Test
    fun thePlotBreaksAtPolesInsteadOfDrawingAWall() {
        // tan(x) has a branch every π. Joined across the pole, the plot draws a
        // vertical line that is not part of the function; the samples must break.
        val samples = OeaCalcEngine.plot("tan(x)", "x", -3.0, 3.0, 601, ySpan = 6.0)
        assertEquals(601, samples.size)
        assertTrue(samples.any { it.broken })
        assertTrue(samples.any { !it.broken })
        // 1/x at 0 has no value at all.
        val hyperbola = OeaCalcEngine.plot("1/x", "x", -1.0, 1.0, 201, ySpan = 2.0)
        val middle = hyperbola[100]
        assertTrue(middle.broken)
    }

    @Test
    fun theGridStepIsANumberAPersonCountsIn() {
        // 1, 2 or 5 times a power of ten: never a step whose labels read 1.37.
        for (scale in listOf(0.2f, 1f, 7f, 40f, 300f, 2000f)) {
            val step = OeaCalcEngine.gridStep(scale)
            val mantissa = step / 10.0.pow(kotlin.math.floor(kotlin.math.log10(step)))
            assertTrue("step $step for $scale is not 1/2/5", mantissa in listOf(1.0, 2.0, 5.0))
        }
        // A tighter scale must never give a coarser grid.
        assertTrue(OeaCalcEngine.gridStep(400f) < OeaCalcEngine.gridStep(40f))
    }

    @Test
    fun axisLabelsCarryOnlyTheDecimalsTheStepNeeds() {
        assertEquals("0", OeaCalcEngine.axisLabel(0.004, 0.1))
        assertEquals("2", OeaCalcEngine.axisLabel(2.0, 1.0))
        assertEquals("0.5", OeaCalcEngine.axisLabel(0.5, 0.5))
        assertEquals("0.02", OeaCalcEngine.axisLabel(0.02, 0.01))
        assertEquals("-2", OeaCalcEngine.axisLabel(-2.0, 1.0))
        // Never "-0": a grid labelled with a signed zero looks like a bug.
        assertEquals("0", OeaCalcEngine.axisLabel(-0.0, 1.0))
    }

    @Test
    fun backspaceTakesWholeTokens() {
        // A backspace that leaves `si` behind looks like a bug; one that takes the
        // prefix the keypad typed is what the user meant.
        assertEquals("", OeaCalcEngine.backspace("sec("))
        assertEquals("1+", OeaCalcEngine.backspace("1+cosec("))
        assertEquals("", OeaCalcEngine.backspace("sum(k,1,10,"))
        assertEquals("2+", OeaCalcEngine.backspace("2+logb("))
    }

    @Test
    fun superscriptPowersFromTheKeypadAreExponents() {
        // The scientific keypad's `x²` key writes `x²`, not `sqr(`; the superscript
        // has to mean ^(2) or the key types nothing the evaluator can read.
        assertEquals(9.0, OeaCalcEngine.evaluate("3²")!!, 1e-9)
        assertEquals(27.0, OeaCalcEngine.evaluate("3³")!!, 1e-9)
        assertEquals(100.0, OeaCalcEngine.evaluate("10²")!!, 1e-9)
    }

    // ----------------------------------------------------------------- programmer

    @Test
    fun literalsWorkInEveryBase() {
        assertEquals(31L, OeaCalcEngine.programmer("0x1F")!!)
        assertEquals(10L, OeaCalcEngine.programmer("0b1010")!!)
        assertEquals(15L, OeaCalcEngine.programmer("0o17")!!)
        assertEquals(255L, OeaCalcEngine.programmer("0xFF")!!)
    }

    @Test
    fun programmerArithmeticIsIntegerArithmetic() {
        assertEquals(3L, OeaCalcEngine.programmer("7 ÷ 2")!!)
        assertEquals(-3L, OeaCalcEngine.programmer("-7 ÷ 2")!!)
        assertEquals(1L, OeaCalcEngine.programmer("10 % 3")!!)
        assertNull(OeaCalcEngine.programmer("5 NOT 3"))
    }

    @Test
    fun moduloIsModuloAndNotPercent() {
        // `%` on the programmer keypad means modulo; as percent it made 10 % 3 an error.
        assertEquals(1L, OeaCalcEngine.programmer("10 % 3")!!)
        assertEquals(0L, OeaCalcEngine.programmer("9 % 3")!!)
        assertNull(OeaCalcEngine.programmer("10 % 0"))
        assertNull(OeaCalcEngine.programmer("10 ÷ 0"))
    }

    @Test
    fun bitwiseOperatorsFollowTheDocumentedPrecedence() {
        assertEquals(15L, OeaCalcEngine.programmer("0x1F AND 0x0F")!!)
        // `A` is a hex digit and the first letter of `AND`; the literal must stop there.
        assertEquals(3L, OeaCalcEngine.programmer("0xF AND 0x3")!!)
        assertEquals(1L, OeaCalcEngine.programmer("0x1 AND 3")!!)
        assertEquals(15L, OeaCalcEngine.programmer("0b1010 OR 0b0101")!!)
        assertEquals(0L, OeaCalcEngine.programmer("0b1100 XOR 0b1100")!!)
        assertEquals(1L, OeaCalcEngine.programmer("1 OR 2 AND 0")!!)
        assertEquals(7L, OeaCalcEngine.programmer("1 + 2 * 3")!!)
        assertEquals(9L, OeaCalcEngine.programmer("(1 + 2) * 3")!!)
        assertEquals(8L, OeaCalcEngine.programmer("1 << 2 + 1")!!)
        assertEquals(15L, OeaCalcEngine.programmer("255 >> 4")!!)
    }

    @Test
    fun notInvertsAllSixtyFourBits() {
        assertEquals(-1L, OeaCalcEngine.programmer("NOT 0")!!)
        assertEquals(-6L, OeaCalcEngine.programmer("NOT 5")!!)
    }

    @Test
    fun shiftsMaskTheirCountAndOverflowWraps() {
        assertEquals(1L, OeaCalcEngine.programmer("1 << 64")!!)
        assertEquals(2L, OeaCalcEngine.programmer("1 << 65")!!)
        assertEquals(Long.MIN_VALUE, OeaCalcEngine.programmer("0x7FFFFFFFFFFFFFFF + 1")!!)
        assertEquals(-1L, OeaCalcEngine.programmer("0xFFFFFFFFFFFFFFFF")!!)
    }

    @Test
    fun hexDigitsNeedTheirPrefix() {
        assertEquals(33L, OeaCalcEngine.programmer("0x1F + 2")!!)
        assertNull(OeaCalcEngine.programmer("1F"))
        assertNull(OeaCalcEngine.programmer("0x"))
        assertNull(OeaCalcEngine.programmer("AND 5"))
        assertNull(OeaCalcEngine.programmer("5 AND"))
        assertNull(OeaCalcEngine.programmer(""))
    }

    @Test
    fun theFourBasesDescribeTheSameNumber() {
        val bases = OeaCalcEngine.bases(31L)
        assertEquals(listOf("HEX", "DEC", "OCT", "BIN"), bases.map { it.label })
        assertEquals("0x1F", bases[0].text)
        assertEquals("31", bases[1].text)
        assertEquals("0o37", bases[2].text)
        assertEquals("0b0001 1111", bases[3].text)
        // Negative values are shown as the bit pattern the operators act on.
        val negative = OeaCalcEngine.bases(-1L)
        assertEquals("0xFFFFFFFFFFFFFFFF", negative[0].text)
        assertEquals("-1", negative[1].text)
        assertEquals(64, negative[3].text.removePrefix("0b").replace(" ", "").length)
    }

    @Test
    fun binaryIsGroupedInNibbles() {
        assertEquals("1010", OeaCalcEngine.nibbles("1010"))
        assertEquals("0001 1111", OeaCalcEngine.nibbles("11111"))
        assertEquals("1111 0000 1010", OeaCalcEngine.nibbles("111100001010"))
    }

    // -------------------------------------------------------------- editing, tape

    @Test
    fun backspaceRemovesAWholeToken() {
        // Deleting one character from `sin(` leaves `si`, which is not an expression.
        assertEquals("2+", OeaCalcEngine.backspace("2+sin("))
        assertEquals("", OeaCalcEngine.backspace("sin("))
        assertEquals("2+", OeaCalcEngine.backspace("2+asin("))
        assertEquals("1", OeaCalcEngine.backspace("12"))
        assertEquals("", OeaCalcEngine.backspace(""))
        assertEquals("5 ", OeaCalcEngine.backspace("5 AND"))
        assertEquals("0x1", OeaCalcEngine.backspace("0x1F"))
    }

    @Test
    fun aTapeLineKeepsItsExpressionAndItsAnswer() {
        val line = OeaCalcEngine.tapeLine("128+64", 192.0)
        assertEquals("128+64 = 192", line)
        assertEquals("128+64" to "192", OeaCalcEngine.tapeParts(line))
    }

    @Test
    fun aTapeLineSplitsFromTheRight() {
        assertEquals("1 = 2" to "3", OeaCalcEngine.tapeParts("1 = 2 = 3"))
        assertEquals("5" to "", OeaCalcEngine.tapeParts("5"))
        assertEquals("" to "7", OeaCalcEngine.tapeParts(" = 7"))
    }

    @Test
    fun theTapeKeepsTheNewestLinesAndItsLimit() {
        assertEquals("a = 1", OeaCalcEngine.pushTape(null, "a = 1"))
        assertEquals("a = 1\nb = 2", OeaCalcEngine.pushTape("b = 2", "a = 1"))
        assertEquals("c = 3\na = 1", OeaCalcEngine.pushTape("a = 1\nb = 2", "c = 3", limit = 2))
        val full = (1..5).joinToString("\n") { "x = $it" }
        assertEquals(3, OeaCalcEngine.pushTape(full, "new = 0", limit = 3).lines().size)
    }

    @Test
    fun theTapeCanBeSearched() {
        val tape = "1+2 = 3\n7×6 = 42\nsin(30) = 0.5"
        assertEquals(3, OeaCalcEngine.tapeLines(tape).size)
        assertEquals(listOf("7×6 = 42"), OeaCalcEngine.tapeLines(tape, "42"))
        assertEquals(listOf("7×6 = 42"), OeaCalcEngine.tapeLines(tape, "×"))
        assertEquals(listOf("sin(30) = 0.5"), OeaCalcEngine.tapeLines(tape, "SIN"))
        assertEquals(emptyList<String>(), OeaCalcEngine.tapeLines(tape, "nothing"))
        assertEquals(emptyList<String>(), OeaCalcEngine.tapeLines(null))
        assertEquals(1, OeaCalcEngine.tapeLines(tape, "", limit = 1).size)
    }
}
