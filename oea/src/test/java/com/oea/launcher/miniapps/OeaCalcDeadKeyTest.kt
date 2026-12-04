package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Keys that were on the keypad but did nothing.
 *
 * Every case here is a key the user could press, that inserted text the parser could
 * not read or that vanished before the parser saw it. A key that does nothing is
 * worse than a missing key: the person assumes the calculator cannot do it, or that
 * they pressed it wrong.
 */
class OeaCalcDeadKeyTest {

    /** `x³` inserted the literal "x³"; `normalise` turns that into `^(3)` with no base. */
    @Test
    fun theCubeKeyNowInsertsTheCubeFunction() {
        assertEquals(27.0, OeaCalcEngine.evaluate("cube(3)")!!, 1e-9)
        assertEquals(27.0, OeaCalcEngine.evaluate("3^(3)")!!, 1e-9)
    }

    /** `10^(` and `e^(` were inserted as text the parser has no production for. */
    @Test
    fun thePowerTenKeyIsAFunction() {
        assertEquals(1000.0, OeaCalcEngine.evaluate("pow10(3)")!!, 1e-9)
        assertEquals(0.001, OeaCalcEngine.evaluate("pow10(-3)")!!, 1e-12)
    }

    @Test
    fun theEToTheXKeyIsExp() {
        assertEquals(Math.E, OeaCalcEngine.evaluate("exp(1)")!!, 1e-9)
        assertEquals(1.0, OeaCalcEngine.evaluate("exp(0)")!!, 1e-12)
    }

    /** `log_b` is a keypad spelling; the engine's name is `logb(base, x)`. */
    @Test
    fun theArbitraryBaseLogIsTwoArgument() {
        assertEquals(3.0, OeaCalcEngine.evaluate("logb(2, 8)")!!, 1e-9)
        assertEquals(2.0, OeaCalcEngine.evaluate("logb(10, 100)")!!, 1e-9)
    }

    /** `Π` and `Σ` are the product and sum range operators, which the engine has. */
    /**
     * A range operator is `sum(index, from, to, body)` — four parts. The `Σ` key used
     * to insert a bare `sum(`, which no user can turn into a valid call by continuing
     * to type, because the index has to come before the numbers.
     */
    @Test
    fun theRangeKeysTypeTheWholeShape() {
        assertEquals("sum(k,1,10,", OeaCalculatorKeys.insert("Σ"))
        assertEquals("prod(k,1,10,", OeaCalculatorKeys.insert("Π"))
        // And the shape completes: `sum(k,1,3,k)` is 6, `prod(k,1,4,k)` is 24.
        assertEquals(6.0, OeaCalcEngine.evaluate("sum(k,1,3,k)")!!, 1e-9)
        assertEquals(24.0, OeaCalcEngine.evaluate("prod(k,1,4,k)")!!, 1e-9)
        // The body is what the cursor lands in, so `sum(k,1,10,k^2)` must read too.
        assertEquals(385.0, OeaCalcEngine.evaluate("sum(k,1,10,k^2)")!!, 1e-9)
    }

    /** The five counting functions need their bracket; bare, they were not expressions. */
    @Test
    fun theCountingFunctionsOpenTheirBracket() {
        assertEquals("fib(", OeaCalculatorKeys.insert("fib"))
        assertEquals("nCr(", OeaCalculatorKeys.insert("nCr"))
        assertEquals(55.0, OeaCalcEngine.evaluate("fib(10)")!!, 1e-9)
        assertEquals(10.0, OeaCalcEngine.evaluate("nCr(5, 2)")!!, 1e-9)
        assertEquals(6.0, OeaCalcEngine.evaluate("gcd(12, 18)")!!, 1e-9)
    }

    /**
     * `0x`/`0b`/`0o` are prefixes and sit beside each other on the programmer
     * keypad, so `1` then `0x` produced `10x`. The prefix needs a boundary to be a
     * prefix, and the parser used to strip every space before it looked.
     */
    @Test
    fun theBasePrefixesCanFollowANumber() {
        assertEquals(0x1FL, OeaCalcEngine.programmer("1 0x1F"))
        assertEquals(10L, OeaCalcEngine.programmer("1 0"))
        assertEquals(0x10L, OeaCalcEngine.programmer("0x10"))
        assertEquals(8L, OeaCalcEngine.programmer("0b1000"))
        assertEquals(8L, OeaCalcEngine.programmer("0o10"))
    }

    @Test
    fun theBasePrefixesStillParseWhenTypedDirectly() {
        // Unchanged behaviour: the prefixes worked when typed by hand and must keep
        // working, separators or not.
        assertEquals(255L, OeaCalcEngine.programmer("0xFF"))
        assertEquals(0x1FL, OeaCalcEngine.programmer("0x1F AND 0x1F"))
        assertNotNull(OeaCalcEngine.programmer("0x1F OR 0x1"))
        assertNull(OeaCalcEngine.programmer("0xZZ"))
    }

    @Test
    fun aMistypedHexLetterIsStillAnError() {
        // `1F` without its prefix is not 31; the parser must not quietly guess a base.
        assertNull(OeaCalcEngine.programmer("1F"))
    }

    /**
     * The tripwire, and the one that matters.
     *
     * Every label on every page of every keypad is inserted by the same path
     * [OeaCalculatorKeys.insert] describes, so the check here is the real question:
     * after translation, does the text begin with something the evaluator can read?
     * A label that translates to a name with no production is a key that does
     * nothing, which is exactly how `x³`, `10^(`, `e^(`, `log₂`, `log_b`, `Π` and `Σ`
     * came to be dead. It would have caught all seven.
     */
    @Test
    fun everyKeypadLabelTranslatesToSomethingTheParserKnows() {
        val vocabulary = OeaCalcEngine.Parser.vocabulary()
        val dead = ArrayList<String>()
        OeaCalculatorKeys.keyLabels().forEach { label ->
            if (label in OeaCalculatorKeys.ACTIONS) return@forEach
            if (label in OeaCalculatorKeys.DIRECT) return@forEach
            val inserted = OeaCalculatorKeys.insert(label)
            if (inserted == label) {
                // A DIRECT label is a bare token; anything else must at least be a
                // token the parser can start from.
                if (inserted.trim() !in vocabulary && inserted.toDoubleOrNull() == null) dead.add(label)
                return@forEach
            }
            // A translated label must begin a call the parser knows. A range operator
            // also carries its index and bounds, so only the name is checked.
            val head = inserted.substringBefore('(').plus("(")
            if (head !in vocabulary) dead.add("$label -> $inserted")
        }
        assertEquals("keypad keys that do nothing: $dead", emptyList<String>(), dead)
    }

    /** The specific seven, named, so a regression says which key died. */
    @Test
    fun theKeysThatWereDeadAreLive() {
        val dead = listOf("x³", "10^(", "e^(", "log₂", "log_b", "Π", "Σ")
        dead.forEach { label ->
            assertEquals("$label is not translated any more", false, OeaCalculatorKeys.insert(label) == label)
        }
    }

    @Test
    fun bothSpellingsOfTheMemoryMinusAreActions() {
        // The scientific keypad writes "M−" with U+2212; the standard keypad writes
        // "M-". They must not fall through to being typed into the expression.
        assertTrue("M−" in OeaCalculatorKeys.ACTIONS)
        assertTrue("M-" in OeaCalculatorKeys.ACTIONS)
    }
}
