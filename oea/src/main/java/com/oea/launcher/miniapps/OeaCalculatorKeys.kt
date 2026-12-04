package com.oea.launcher.miniapps

/**
 * The calculator's keypad, as data.
 *
 * This used to live inline in [OeaCalculatorApp.buildMode], which made it impossible
 * to test: the labels and the insert table were two lists that had to agree, and
 * nothing checked that they did. They did not. `x³`, `10^(`, `e^(`, `log_b`, `Π` and
 * `Σ` were on the keypad and unanswered — a label the insert table does not map is
 * typed into the expression as literal text, and the parser has no production for
 * `x³`, so pressing the key did nothing at all.
 *
 * Keeping the tables here lets [OeaCalcDeadKeyTest] hold every label to that rule.
 */
internal object OeaCalculatorKeys {

    /**
     * Labels that stand for a function, and the text they must insert.
     *
     * Anything with a bracket, a power or a subscript in its label belongs here. A
     * label that is *not* here is inserted verbatim, which is only correct for
     * digits, operators and names the parser reads literally.
     */
    val INSERT: Map<String, String> = mapOf(
        "1/x" to "inv(",
        "x²" to "sqr(",
        // `x³` fell through to the literal "x³" and was dead on press.
        "x³" to "cube(",
        // Keypad spellings of the engine's names. None of these was mapped, so all
        // three were dead: `log_b` is not a production, and `Π`/`Σ` were inserted as
        // `prod(`/`sum(` with nothing after them -- but a range operator is
        // `sum(index, from, to, body)`, so a bare bracket is an expression no user can
        // finish. The key types the whole shape with the cursor inside the body, which
        // is the one form that works when typed left to right.
        "log_b" to "logb(",
        "Π" to "prod(k,1,10,",
        "Σ" to "sum(k,1,10,",
        // `10^(` and `e^(` were inserted as literal text; neither is a production.
        // `log₂` is a subscript; the parser knows `log2(`. Unmapped, the key was dead.
        "log₂" to "log2(",
        // These five are functions that need their bracket. Inserted bare, the label
        // was the whole expression, and `fib` on its own is not one.
        "fib" to "fib(",
        "gcd" to "gcd(",
        "lcm" to "lcm(",
        "nCr" to "nCr(",
        "nPr" to "nPr(",
        "10^(" to "pow10(",
        "e^(" to "exp(",
        // The inverse functions, spelled the way they are written on paper. The engine
        // already accepted the `arc*` spellings as well, so a student who types either
        // gets the inverse — and never the reciprocal, which is the trap the two
        // families set for each other: sin⁻¹(x) is not 1/sin(x), and sec(x) is.
        "sin⁻¹(" to "asin(",
        "cos⁻¹(" to "acos(",
        "tan⁻¹(" to "atan(",
        "sinh⁻¹(" to "asinh(",
        "cosh⁻¹(" to "acosh(",
        "tanh⁻¹(" to "atanh("
    )

    /**
     * Labels the parser reads directly, with no translation.
     *
     * Digits, the arithmetic symbols [OeaCalcEngine] normalises, the names of the
     * bitwise operators in programmer mode, and the ASCII-safe tokens.
     */
    val DIRECT: Set<String> = setOf(
        "0", "1", "2", "3", "4", "5", "6", "7", "8", "9",
        "A", "B", "C", "D", "E", "F",
        ".", "+", "−", "×", "÷", "%", "^", "!", "(", ")", "( )",
        "π", "e", "0x", "0b", "0o",
        "AND", "OR", "XOR", "NOT", "<<", ">>"
    )

    /** Labels that are actions rather than insertions. */
    val ACTIONS: Set<String> = setOf(
        "AC", "C", "⌫", "=", "2nd", "DEG/RAD", "Ans",
        "MC", "MR", "M+", "M-", "M−"
    )

    /** Rows per mode and page. The first page of the scientific keypad is [page] 0. */
    fun rows(mode: OeaCalculatorApp.CalcMode, second: Boolean): List<List<String>> = when (mode) {
        OeaCalculatorApp.CalcMode.STANDARD -> listOf(
            listOf("AC", "( )", "%", "÷"),
            listOf("7", "8", "9", "×"),
            listOf("4", "5", "6", "−"),
            listOf("1", "2", "3", "+"),
            listOf("0", ".", "⌫", "=")
        )
        OeaCalculatorApp.CalcMode.SCIENTIFIC -> if (!second) listOf(
            listOf("2nd", "DEG/RAD", "sin(", "cos(", "tan(", "AC"),
            listOf("sec(", "cosec(", "cot(", "π", "e", "^"),
            listOf("log(", "ln(", "e^(", "√(", "x²", "!"),
            listOf("sinh(", "cosh(", "tanh(", "1/x", "Ans", "x³"),
            listOf("Σ", "Π", "nCr", "nPr", "gcd", "fib"),
            listOf("(", ")", "%", "÷", "×", "⌫"),
            listOf("7", "8", "9", "−", "MC", "MR"),
            listOf("4", "5", "6", "+", "M+", "M−"),
            listOf("1", "2", "3", "0", ".", "=")
        ) else listOf(
            listOf("2nd", "DEG/RAD", "sin⁻¹(", "cos⁻¹(", "tan⁻¹(", "AC"),
            listOf("sinh⁻¹(", "cosh⁻¹(", "tanh⁻¹(", "csc(", "exp(", "!"),
            listOf("log₂", "log_b", "10^(", "∛(", "x³", "abs("),
            listOf("Σ", "Π", "nCr", "nPr", "lcm", "fib"),
            listOf("(", ")", "%", "÷", "×", "⌫"),
            listOf("7", "8", "9", "−", "MC", "MR"),
            listOf("4", "5", "6", "+", "M+", "M−"),
            listOf("1", "2", "3", "0", ".", "=")
        )
        OeaCalculatorApp.CalcMode.PROGRAMMER -> listOf(
            listOf("0x", "0b", "0o", "(", ")", "AC"),
            listOf("A", "B", "C", "D", "E", "F"),
            listOf("7", "8", "9", "AND", "OR", "⌫"),
            listOf("4", "5", "6", "XOR", "NOT", "÷"),
            listOf("1", "2", "3", "<<", ">>", "×"),
            listOf("0", "Ans", "+", "−", "%", "=")
        )
        // Converter, graphing and fractal draw their own controls; there is no keypad.
        else -> emptyList()
    }

    /** Every label on every keypad, for the tripwire. */
    fun labels(): List<String> = buildList {
        addAll(rows(OeaCalculatorApp.CalcMode.STANDARD, false).flatten())
        addAll(rows(OeaCalculatorApp.CalcMode.SCIENTIFIC, false).flatten())
        addAll(rows(OeaCalculatorApp.CalcMode.SCIENTIFIC, true).flatten())
        addAll(rows(OeaCalculatorApp.CalcMode.PROGRAMMER, false).flatten())
        addAll(listOf("MC", "MR", "M+", "M-", "Ans"))
    }.distinct()

    /** What pressing a label puts in the expression. */
    fun insert(label: String): String = INSERT[label] ?: label

    /** Every key that is translated rather than typed. */
    fun insertKeys(): Set<String> = INSERT.keys

    /** Every key that is typed as-is. */
    fun directKeys(): Set<String> = DIRECT

    /** Every keypad label, for the tripwire. */
    fun keyLabels(): List<String> = labels()
}
