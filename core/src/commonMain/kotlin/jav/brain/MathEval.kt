package jav.brain

import kotlin.math.*

/**
 * Exact arithmetic for "this Jav" math.calc (owner: Jav should solve math; small models get numbers wrong).
 * Takes symbols or spoken words: "(17*23)+sqrt(2)", "17 times 23", "15 percent of 80", "2 to the power of 10",
 * "square root of 144", "sin 30" (trig in degrees unless "rad"), "5 factorial", "10 mod 3", "1,000 / 8".
 */
object MathEval {
    class MathException(message: String) : Exception(message)

    /** The value of [expression], formatted for speech ("391", "0.3333333333", "1.2e+20"). Throws MathException. */
    fun calc(expression: String): String = format(eval(expression))

    fun eval(expression: String): Double {
        val p = Parser(tokens(normalize(expression)))
        val v = p.expr()
        if (!p.done()) throw MathException("couldn't read \"${p.rest()}\"")
        if (v.isNaN()) throw MathException("not a real number")
        if (v.isInfinite()) throw MathException("the result is too large")
        return v
    }

    fun format(v: Double): String {
        if (v == 0.0) return "0"
        val a = abs(v)
        if (a < 1e15 && abs(v - v.roundToLong()) < 1e-9 * max(1.0, a)) return v.roundToLong().toString()
        val k = 9 - floor(log10(a)).toInt()
        val r = if (k in -300..300) round(v * 10.0.pow(k)) / 10.0.pow(k) else v
        var s = r.toString()
        if ("E" in s) s = s.replace("E", "e").let { if ("e-" in it) it else it.replace("e", "e+") }
        return s.replace(".0e", "e").removeSuffix(".0")
    }

    /** Spoken words → symbols. Only rewrites; anything else is left for the parser to refuse. */
    internal fun normalize(input: String): String {
        var s = " " + input.lowercase().replace('×', '*').replace('÷', '/').replace('−', '-').replace('–', '-')
            .replace("**", "^").replace("²", "^2").replace("³", "^3") + " "
        s = s.replace(Regex("(?<=\\d),(?=\\d{3}\\b)"), "")              // 1,000 → 1000
        s = s.replace(",", " ")
        s = s.replace(Regex("(?<=\\d)\\s*x\\s*(?=[\\d(])"), "*")        // 17 x 23
        val words = listOf(
            "what is" to " ", "what's" to " ", "how much is" to " ", "calculate" to " ", "compute" to " ", "equals" to " ", "equal to" to " ",
            "square root of" to " sqrt ", "square root" to " sqrt ", "cube root of" to " cbrt ", "cube root" to " cbrt ",
            "multiplied by" to " * ", "times" to " * ", "divided by" to " / ", "over" to " / ", "plus" to " + ", "minus" to " - ",
            "to the power of" to " ^ ", "to the power" to " ^ ", "raised to" to " ^ ", "power of" to " ^ ",
            "squared" to " ^2 ", "cubed" to " ^3 ", "percent of" to " /100* ", "% of" to " /100* ", "percent" to " % ",
            "factorial" to " ! ", "modulo" to " mod ", "remainder of" to " ", "half of" to " 0.5* ", "a quarter of" to " 0.25* ",
            "sine of" to " sin ", "sine" to " sin ", "cosine of" to " cos ", "cosine" to " cos ", "tangent of" to " tan ", "tangent" to " tan ",
            "log of" to " log ", "natural log of" to " ln ", "the absolute value of" to " abs ", "absolute value of" to " abs ",
            "degrees" to " deg ", "degree" to " deg ", "radians" to " rad ", "point" to " . ", "negative" to " - ", " of " to " * ",
        )
        for ((w, r) in words) s = s.replace(Regex("(?<![a-z])" + Regex.escape(w.trim()) + "(?![a-z])"), r)
        s = s.replace(Regex("(?<![a-z])(the|and|is|by|jav|javy|please)(?![a-z])"), " ")
        s = s.replace(Regex("(\\d)\\s+\\.\\s+(\\d)"), "$1.$2")          // "3 point 5"
        return s.trim().trimEnd('?', '.', '=').trim()
    }

    private sealed class Tok {
        data class Num(val v: Double) : Tok()
        data class Op(val c: String) : Tok()
        data class Id(val name: String) : Tok()
    }

    private fun tokens(s: String): List<Tok> {
        val out = mutableListOf<Tok>(); var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c.isWhitespace() -> i++
                c.isDigit() || (c == '.' && i + 1 < s.length && s[i + 1].isDigit()) -> {
                    val j = Regex("\\d*\\.?\\d*(e[+-]?\\d+)?").find(s, i)!!.range.last + 1
                    out += Tok.Num(s.substring(i, j).toDoubleOrNull() ?: throw MathException("bad number ${s.substring(i, j)}")); i = j
                }
                c.isLetter() || c == '°' || c == 'π' -> {
                    if (c == '°') { out += Tok.Id("deg"); i++; continue }
                    if (c == 'π') { out += Tok.Id("pi"); i++; continue }
                    var j = i; while (j < s.length && (s[j].isLetterOrDigit())) j++
                    out += Tok.Id(s.substring(i, j)); i = j
                }
                c in "+-*/^()!%,=" -> { if (c != '=') out += Tok.Op(c.toString()); i++ }
                else -> throw MathException("can't use \"$c\"")
            }
        }
        return out
    }

    private val functions: Map<String, (Double) -> Double> = mapOf(
        "sqrt" to ::sqrt, "cbrt" to ::cbrt, "ln" to { x -> ln(x) }, "log" to ::log10, "log10" to ::log10, "log2" to ::log2,
        "exp" to ::exp, "abs" to ::abs, "round" to { x -> round(x) }, "floor" to ::floor, "ceil" to ::ceil,
        // Trig in degrees (people say "sine of 30" meaning 0.5); "sin(1 rad)" for radians.
        "sin" to { x -> sin(x * PI / 180) }, "cos" to { x -> cos(x * PI / 180) }, "tan" to { x -> tan(x * PI / 180) },
        "asin" to { x -> asin(x) * 180 / PI }, "acos" to { x -> acos(x) * 180 / PI }, "atan" to { x -> atan(x) * 180 / PI },
    )
    private val constants = mapOf("pi" to PI, "e" to E, "tau" to 2 * PI)

    private class Parser(val t: List<Tok>) {
        var i = 0
        fun done() = i >= t.size
        fun rest() = t.drop(i).joinToString(" ") { when (it) { is Tok.Num -> MathEval.format(it.v); is Tok.Op -> it.c; is Tok.Id -> it.name } }
        private fun peekOp(vararg c: String) = (t.getOrNull(i) as? Tok.Op)?.c?.takeIf { it in c }
        private fun peekId(vararg n: String) = (t.getOrNull(i) as? Tok.Id)?.name?.takeIf { it in n }

        fun expr(): Double {
            var v = term()
            while (true) {
                when (peekOp("+", "-")) { "+" -> { i++; v += term() }; "-" -> { i++; v -= term() }; else -> return v }
            }
        }

        private fun term(): Double {
            var v = unary()
            while (true) {
                when {
                    peekOp("*") != null -> { i++; v *= unary() }
                    peekOp("/") != null -> { i++; val d = unary(); if (d == 0.0) throw MathException("division by zero"); v /= d }
                    peekId("mod") != null -> { i++; val d = unary(); if (d == 0.0) throw MathException("division by zero"); v = v.mod(d) }
                    // Implicit multiplication: 2pi, 3(4+1), 2 sqrt 9
                    t.getOrNull(i) is Tok.Num || peekOp("(") != null || (t.getOrNull(i) as? Tok.Id)?.name?.let { it in functions || it in constants } == true -> v *= unary()
                    else -> return v
                }
            }
        }

        private fun unary(): Double = when (peekOp("-", "+")) { "-" -> { i++; -unary() }; "+" -> { i++; unary() }; else -> power() }

        private fun power(): Double {
            val b = postfix()
            if (peekOp("^") != null) { i++; return b.pow(unary()) }
            return b
        }

        private fun postfix(): Double {
            var v = primary()
            while (true) {
                when {
                    peekOp("!") != null -> { i++; v = factorial(v) }
                    peekOp("%") != null -> { i++; v /= 100 }
                    peekId("deg") != null -> { i++ }                  // trig already takes degrees
                    peekId("rad") != null -> { i++; v = v * 180 / PI }
                    else -> return v
                }
            }
        }

        private fun primary(): Double {
            val tok = t.getOrNull(i) ?: throw MathException("the expression ends too early")
            i++
            return when (tok) {
                is Tok.Num -> tok.v
                is Tok.Op -> if (tok.c == "(") expr().also { if (peekOp(")") != null) i++ } else throw MathException("unexpected \"${tok.c}\"")
                is Tok.Id -> {
                    constants[tok.name]?.let { return it }
                    val f = functions[tok.name] ?: throw MathException("unknown \"${tok.name}\"")
                    // sqrt(2), sqrt 2, sin 30 deg
                    f(if (peekOp("(") != null) { i++; expr().also { if (peekOp(")") != null) i++ } } else postfix())
                }
            }
        }

        private fun factorial(v: Double): Double {
            if (v < 0 || v != floor(v)) throw MathException("factorial needs a whole number")
            if (v > 170) throw MathException("the result is too large")
            var r = 1.0; for (k in 2..v.toInt()) r *= k; return r
        }
    }
}
