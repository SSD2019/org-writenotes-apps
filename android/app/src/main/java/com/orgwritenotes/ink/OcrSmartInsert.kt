package com.orgwritenotes.ink

import java.util.Locale

/**
 * E3: rule-based post-processing of handwriting-OCR text.
 *  - a hand-drawn checkbox (`[ ]`, `[]`, `[x]`, `☐`, `☑`) becomes a checklist item
 *  - plain-text maths (`x^2 + a/b = sqrt(y)`) becomes LaTeX
 *
 * This is deliberately heuristic: it cleans up what the OCR engine already recognised; it is not a
 * handwriting-to-maths model.
 */
object OcrSmartInsert {
    data class Checkbox(val checked: Boolean, val text: String)

    private val checkboxRegex = Regex(
        """^\s*(?:[\[\(\{]\s*([xXvV✓✔]?)\s*[\]\)\}]|([☐☑☒]))\s*(.*)$""",
        RegexOption.DOT_MATCHES_ALL
    )

    /** Returns the parsed checkbox if [text] starts with a drawn checkbox, else null. */
    fun parseCheckbox(text: String): Checkbox? {
        val m = checkboxRegex.matchEntire(text.trim()) ?: return null
        val rest = m.groupValues[3].trim()
        if (rest.isEmpty()) return null
        val checked = m.groupValues[1].isNotEmpty() || m.groupValues[2] == "☑" || m.groupValues[2] == "☒"
        return Checkbox(checked, rest)
    }

    private val greek = mapOf(
        "alpha" to "\\alpha",
        "beta" to "\\beta",
        "gamma" to "\\gamma",
        "delta" to "\\delta",
        "theta" to "\\theta",
        "lambda" to "\\lambda",
        "mu" to "\\mu",
        "pi" to "\\pi",
        "sigma" to "\\sigma",
        "omega" to "\\omega",
        "infinity" to "\\infty",
        "inf" to "\\infty"
    )

    private val mathFunctions = setOf("sqrt", "sin", "cos", "tan", "log", "exp", "lim", "sum")

    private const val BRACED = """\{(?:[^{}]|\{[^{}]*\})*\}"""
    private const val PARENS = """\([^()]*\)"""
    private const val ATOM = """(?:\\[A-Za-z]+(?:$BRACED)*|$BRACED|$PARENS|[A-Za-z0-9.]+)"""
    private const val TOKEN = """$ATOM(?:\^\s*$BRACED)*"""

    private val mathOperatorRegex = Regex(
        """[=^]|sqrt\(|\d\s*[/*+\-]\s*\d|[A-Za-z]\s*[/^]\s*[A-Za-z0-9(]""",
        RegexOption.IGNORE_CASE
    )
    private val whitespaceRegex = Regex("""\s+""")
    private val sqrtRegex = Regex("""sqrt\(([^()]*)\)""", RegexOption.IGNORE_CASE)
    private val greekRegexes = greek.map { (word, cmd) -> Regex("""\b$word\b""", RegexOption.IGNORE_CASE) to "$cmd " }
    private val powerRegex = Regex("""\^\s*($TOKEN)""")
    private val fracRegex = Regex("""($TOKEN)\s*/\s*($TOKEN)""")
    private val multRegex = Regex("""\s*\*\s*""")

    /** True when [text] looks like a formula rather than prose. */
    fun looksLikeMath(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 200) return false
        val hasOperator = mathOperatorRegex.containsMatchIn(t)
        val wordCount = t.split(whitespaceRegex).count { token ->
            if (token.length <= 3 || !token.all(Char::isLetter)) return@count false
            val lower = token.lowercase(Locale.ROOT)
            lower !in greek && lower !in mathFunctions
        }
        return hasOperator && wordCount <= 2
    }

    private fun group(s: String): String {
        val trimmed = s.trim()
        return if (trimmed.startsWith("(") && trimmed.endsWith(")")) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
    }

    /** Converts simple plain-text maths to a LaTeX expression (without delimiters). */
    fun toLatex(text: String): String {
        var s = text.trim()
        s = s.replace("<=", "\\le ").replace(">=", "\\ge ").replace("!=", "\\ne ")
        s = sqrtRegex.replace(s) { "\\sqrt{${it.groupValues[1]}}" }
        for ((regex, replacement) in greekRegexes) {
            s = regex.replace(s) { replacement }
        }
        // x^2, x^(n+1) -> x^{2}, x^{n+1}
        s = powerRegex.replace(s) { "^{${group(it.groupValues[1])}}" }
        // a/b, 1/sqrt(x), x^2/y, (a+b)/c -> \frac{...}{...}; applied repeatedly for chained fractions
        var prev: String
        do {
            prev = s
            s = fracRegex.replace(s) { "\\frac{${group(it.groupValues[1])}}{${group(it.groupValues[2])}}" }
        } while (s != prev)
        s = multRegex.replace(s) { " \\cdot " }
        return s.replace(whitespaceRegex, " ").trim()
    }

    fun toLatexParagraph(text: String): String = "\\(${toLatex(text)}\\)"
}
