package com.toolboxai.app.docs

import com.toolboxai.app.engine.Expr
import com.toolboxai.app.engine.formatNumber

/** Spreadsheet formula evaluation with cycle detection. Pure Kotlin (unit tested). */
class FormulaEngine(private val sheet: Sheet) {
    private val cache = HashMap<String, String>()
    private val visiting = HashSet<String>()

    fun display(ref: String): String {
        cache[ref]?.let { return it }
        val raw = sheet.cells[ref] ?: return ""
        val v = if (raw.startsWith("=")) evaluate(ref, raw.substring(1)) else raw
        cache[ref] = v
        return v
    }

    private fun evaluate(ref: String, formula: String): String {
        if (!visiting.add(ref)) return "#CYCLE!"
        return try {
            val n = Expr(refs = { r -> numeric(r) }, ranges = { a, b -> range(a, b) }).eval(formula)
            formatNumber(n)
        } catch (e: CycleException) { "#CYCLE!" }
        catch (e: Exception) { "#ERROR: ${e.message}" }
        finally { visiting.remove(ref) }
    }

    private class CycleException : Exception()

    private fun numeric(r: String): Double {
        if (CellRef.parse(r) == null) throw Expr.ExprException("Unknown name '$r'")
        if (r in visiting) throw CycleException()
        val d = display(r)
        if (d.startsWith("#CYCLE")) throw CycleException()
        return if (d.isBlank()) 0.0 else d.replace(",", "").toDoubleOrNull() ?: throw Expr.ExprException("$r is not a number")
    }

    private fun range(a: String, b: String): List<Double> {
        val (c1, r1) = CellRef.parse(a) ?: throw Expr.ExprException("Bad range start $a")
        val (c2, r2) = CellRef.parse(b) ?: throw Expr.ExprException("Bad range end $b")
        if ((maxOf(c1, c2) - minOf(c1, c2) + 1) * (maxOf(r1, r2) - minOf(r1, r2) + 1) > 100_000) throw Expr.ExprException("Range too large")
        val out = mutableListOf<Double>()
        for (r in minOf(r1, r2)..maxOf(r1, r2)) for (c in minOf(c1, c2)..maxOf(c1, c2)) {
            val ref = CellRef.of(c, r)
            if (ref in visiting) throw CycleException()
            display(ref).replace(",", "").toDoubleOrNull()?.let { out += it } // text/blank cells are skipped, like spreadsheets do
        }
        return out
    }
}
