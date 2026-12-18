package com.toolboxai.app.engine

import kotlin.math.*

/**
 * Safe arithmetic expression evaluator (no reflection, no code execution).
 * Used by the calculators and by the spreadsheet formula engine (via [refs]).
 *
 * Grammar: comparison := additive (( = | <> | < | > | <= | >= ) additive)?
 *          additive := term (( + | - ) term)* ; term := power (( * | / | % ) power)*
 *          power := unary ( ^ power )? ; unary := ( - | + ) unary | postfix ; postfix := primary ( ! )?
 */
class Expr(
    private val degrees: Boolean = false,
    private val refs: ((String) -> Double?)? = null,
    private val ranges: ((String, String) -> List<Double>)? = null,
) {
    class ExprException(msg: String) : Exception(msg)

    private lateinit var src: String
    private var pos = 0

    fun eval(expression: String): Double {
        src = expression.replace("×", "*").replace("÷", "/").replace("−", "-").replace("π", "pi")
        pos = 0
        val v = comparison()
        skipWs()
        if (pos < src.length) throw ExprException("Unexpected '${src[pos]}' at position ${pos + 1}")
        return v
    }

    private fun skipWs() { while (pos < src.length && src[pos].isWhitespace()) pos++ }
    private fun peek(): Char? { skipWs(); return src.getOrNull(pos) }
    private fun eat(s: String): Boolean { skipWs(); return if (src.startsWith(s, pos)) { pos += s.length; true } else false }

    private fun comparison(): Double {
        val l = additive()
        for (op in listOf("<=", ">=", "<>", "=", "<", ">")) {
            if (eat(op)) {
                val r = additive()
                val res = when (op) { "<=" -> l <= r; ">=" -> l >= r; "<>" -> l != r; "=" -> l == r; "<" -> l < r; else -> l > r }
                return if (res) 1.0 else 0.0
            }
        }
        return l
    }

    private fun additive(): Double {
        var v = term()
        while (true) v = when { eat("+") -> v + term(); eat("-") -> v - term(); else -> return v }
    }

    private fun term(): Double {
        var v = power()
        while (true) v = when {
            eat("*") -> v * power()
            eat("/") -> { val d = power(); if (d == 0.0) throw ExprException("Division by zero"); v / d }
            eat("%") -> v % power()
            else -> return v
        }
    }

    private fun power(): Double {
        val b = unary()
        return if (eat("^")) b.pow(power()) else b
    }

    private fun unary(): Double = when { eat("-") -> -unary(); eat("+") -> unary(); else -> postfix() }

    private fun postfix(): Double {
        var v = primary()
        while (eat("!")) v = factorial(v)
        return v
    }

    private fun factorial(n: Double): Double {
        if (n < 0 || n != floor(n)) throw ExprException("Factorial needs a non-negative integer")
        if (n > 170) throw ExprException("Factorial too large")
        var r = 1.0; for (i in 2..n.toInt()) r *= i; return r
    }

    private fun primary(): Double {
        val c = peek() ?: throw ExprException("Unexpected end of expression")
        if (eat("(")) { val v = comparison(); if (!eat(")")) throw ExprException("Missing ')'"); return v }
        if (c.isDigit() || c == '.') return number()
        if (c.isLetter() || c == '$' || c == '_') {
            val name = ident()
            if (peek() == '(') { pos++; return call(name.lowercase()) }
            return when (name.lowercase()) {
                "pi" -> PI
                "e" -> E
                "true" -> 1.0
                "false" -> 0.0
                else -> refs?.invoke(name.uppercase().replace("$", "")) ?: throw ExprException("Unknown name '$name'")
            }
        }
        throw ExprException("Unexpected '$c'")
    }

    private fun number(): Double {
        val start = pos
        while (pos < src.length && (src[pos].isDigit() || src[pos] == '.')) pos++
        if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E') && pos + 1 < src.length &&
            (src[pos + 1].isDigit() || src[pos + 1] in "+-")) {
            pos += 2; while (pos < src.length && src[pos].isDigit()) pos++
        }
        return src.substring(start, pos).toDoubleOrNull() ?: throw ExprException("Bad number '${src.substring(start, pos)}'")
    }

    private fun ident(): String {
        skipWs(); val start = pos
        while (pos < src.length && (src[pos].isLetterOrDigit() || src[pos] == '$' || src[pos] == '_')) pos++
        return src.substring(start, pos)
    }

    private val cellRef = Regex("\\$?[A-Za-z]{1,3}\\$?\\d{1,6}")

    private fun args(): List<Double> {
        val out = mutableListOf<Double>()
        if (eat(")")) return out
        do {
            val save = pos
            val id = if (peek()?.let { it.isLetter() || it == '$' } == true) ident() else ""
            if (id.matches(cellRef) && eat(":")) {
                val end = ident()
                out += ranges?.invoke(id.uppercase().replace("$", ""), end.uppercase().replace("$", ""))
                    ?: throw ExprException("Ranges are not supported here")
            } else { pos = save; out += comparison() }
        } while (eat(","))
        if (!eat(")")) throw ExprException("Missing ')' after arguments")
        return out
    }

    private fun ang(x: Double) = if (degrees) Math.toRadians(x) else x
    private fun inv(x: Double) = if (degrees) Math.toDegrees(x) else x

    private fun call(f: String): Double {
        val a = args()
        fun one(): Double { if (a.size != 1) throw ExprException("$f() takes one argument"); return a[0] }
        fun need(n: Int) { if (a.size < n) throw ExprException("$f() needs $n arguments") }
        return when (f) {
            "sin" -> sin(ang(one())); "cos" -> cos(ang(one())); "tan" -> tan(ang(one()))
            "asin" -> inv(asin(one())); "acos" -> inv(acos(one())); "atan" -> inv(atan(one()))
            "sinh" -> sinh(one()); "cosh" -> cosh(one()); "tanh" -> tanh(one())
            "sqrt" -> one().also { if (it < 0) throw ExprException("sqrt of negative number") }.let { sqrt(it) }
            "cbrt" -> cbrt(one())
            "ln" -> ln(one()); "log", "log10" -> log10(one()); "log2" -> log2(one())
            "exp" -> exp(one()); "abs" -> abs(one())
            "floor" -> floor(one()); "ceil" -> ceil(one())
            "round" -> if (a.size == 2) { val m = 10.0.pow(a[1]); Math.round(a[0] * m) / m } else Math.round(one()).toDouble()
            "pow" -> { need(2); a[0].pow(a[1]) }
            "mod" -> { need(2); a[0].mod(a[1]) }
            "min" -> a.minOrNull() ?: 0.0
            "max" -> a.maxOrNull() ?: 0.0
            "sum" -> a.sum()
            "avg", "average", "mean" -> if (a.isEmpty()) throw ExprException("average of nothing") else a.average()
            "count" -> a.size.toDouble()
            "median" -> a.sorted().let { s -> if (s.isEmpty()) 0.0 else if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 }
            "if" -> { need(3); if (a[0] != 0.0) a[1] else a[2] }
            "and" -> if (a.all { it != 0.0 }) 1.0 else 0.0
            "or" -> if (a.any { it != 0.0 }) 1.0 else 0.0
            "not" -> if (one() == 0.0) 1.0 else 0.0
            "fact" -> factorial(one())
            "rad" -> Math.toRadians(one()); "deg" -> Math.toDegrees(one())
            else -> throw ExprException("Unknown function '$f'")
        }
    }
}
