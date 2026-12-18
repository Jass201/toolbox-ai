package com.toolboxai.app.engine.ops

import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.Expr
import com.toolboxai.app.engine.OperationException
import com.toolboxai.app.engine.Value
import com.toolboxai.app.engine.formatNumber
import com.toolboxai.app.engine.num
import com.toolboxai.app.engine.oChart
import com.toolboxai.app.engine.oNum
import com.toolboxai.app.engine.oTable
import com.toolboxai.app.engine.oText
import com.toolboxai.app.engine.op
import com.toolboxai.app.engine.pChoice
import com.toolboxai.app.engine.pDate
import com.toolboxai.app.engine.pNum
import com.toolboxai.app.engine.pText
import com.toolboxai.app.engine.txt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.double
import okhttp3.Request
import java.time.LocalDate
import java.time.LocalTime
import java.time.Period
import java.time.temporal.ChronoUnit
import kotlin.math.pow

private fun money(d: Double) = "%,.2f".format(java.util.Locale.ROOT, d)

object Units {
    /** factor to the category base unit; temperature handled separately. */
    val categories: Map<String, Map<String, Double>> = linkedMapOf(
        "Length" to linkedMapOf("mm" to 0.001, "cm" to 0.01, "m" to 1.0, "km" to 1000.0, "in" to 0.0254, "ft" to 0.3048, "yd" to 0.9144, "mi" to 1609.344, "nmi" to 1852.0),
        "Mass" to linkedMapOf("mg" to 1e-6, "g" to 0.001, "kg" to 1.0, "t" to 1000.0, "oz" to 0.028349523125, "lb" to 0.45359237, "st" to 6.35029318),
        "Volume" to linkedMapOf("ml" to 0.001, "l" to 1.0, "m³" to 1000.0, "tsp" to 0.00492892159, "tbsp" to 0.0147867648, "cup (US)" to 0.2365882365, "fl oz (US)" to 0.0295735296, "gal (US)" to 3.785411784, "gal (UK)" to 4.54609),
        "Area" to linkedMapOf("mm²" to 1e-6, "cm²" to 1e-4, "m²" to 1.0, "ha" to 1e4, "km²" to 1e6, "ft²" to 0.09290304, "acre" to 4046.8564224, "mi²" to 2589988.110336),
        "Speed" to linkedMapOf("m/s" to 1.0, "km/h" to 1 / 3.6, "mph" to 0.44704, "knot" to 0.514444444, "ft/s" to 0.3048),
        "Time" to linkedMapOf("ms" to 0.001, "s" to 1.0, "min" to 60.0, "h" to 3600.0, "day" to 86400.0, "week" to 604800.0, "year" to 31557600.0),
        "Data" to linkedMapOf("bit" to 0.125, "B" to 1.0, "KB" to 1e3, "MB" to 1e6, "GB" to 1e9, "TB" to 1e12, "KiB" to 1024.0, "MiB" to 1048576.0, "GiB" to 1073741824.0, "TiB" to 1099511627776.0),
        "Energy" to linkedMapOf("J" to 1.0, "kJ" to 1e3, "cal" to 4.184, "kcal" to 4184.0, "Wh" to 3600.0, "kWh" to 3.6e6),
        "Pressure" to linkedMapOf("Pa" to 1.0, "kPa" to 1e3, "bar" to 1e5, "psi" to 6894.757293168, "atm" to 101325.0, "mmHg" to 133.322387415),
        "Temperature" to linkedMapOf("°C" to 0.0, "°F" to 0.0, "K" to 0.0),
    )

    fun convert(category: String, value: Double, from: String, to: String): Double {
        if (category == "Temperature") {
            val c = when (from) { "°C" -> value; "°F" -> (value - 32) * 5 / 9; "K" -> value - 273.15; else -> throw OperationException("Unknown unit $from") }
            return when (to) { "°C" -> c; "°F" -> c * 9 / 5 + 32; "K" -> c + 273.15; else -> throw OperationException("Unknown unit $to") }
        }
        val units = categories[category] ?: throw OperationException("Unknown category $category")
        val f = units[from] ?: throw OperationException("Unknown unit $from")
        val t = units[to] ?: throw OperationException("Unknown unit $to")
        return value * f / t
    }
}

object CalcFunctions {
    fun loanPayment(principal: Double, annualRatePct: Double, months: Int): Double {
        val r = annualRatePct / 100 / 12
        return if (r == 0.0) principal / months else principal * r / (1 - (1 + r).pow(-months))
    }

    fun compound(principal: Double, ratePct: Double, years: Int, perYear: Int, monthlyContribution: Double): List<Double> {
        val out = mutableListOf<Double>()
        var balance = principal
        val r = ratePct / 100
        for (y in 1..years) {
            for (m in 1..12) {
                balance += monthlyContribution
                if (perYear == 12) balance *= 1 + r / 12
            }
            if (perYear != 12) balance *= (1 + r / perYear).pow(perYear)
            out += balance
        }
        return out
    }

    fun parseTime(s: String): Long {
        val p = s.trim().split(':').map { it.toLongOrNull() ?: throw OperationException("Use HH:MM or HH:MM:SS") }
        return when (p.size) { 2 -> p[0] * 3600 + p[1] * 60; 3 -> p[0] * 3600 + p[1] * 60 + p[2]; else -> throw OperationException("Use HH:MM or HH:MM:SS") }
    }

    fun fmtDuration(totalSec: Long): String {
        val neg = totalSec < 0; val s = kotlin.math.abs(totalSec)
        return (if (neg) "-" else "") + "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
    }
}

object CalcOps {
    val all = listOf(
        op("calc.evaluate", "Evaluate expression", "Calculators", "Evaluate arithmetic and scientific expressions",
            listOf(pText("expression", "Expression"), pChoice("angle", listOf("deg", "rad"), "Angle unit")), listOf(oNum())) {
            val v = try { Expr(degrees = it.text("angle") == "deg").eval(it.text("expression")) } catch (e: Expr.ExprException) { throw OperationException(e.message ?: "Invalid expression") }
            mapOf("result" to num(v))
        },
        op("calc.percentage", "Percentage", "Calculators", "Common percentage calculations",
            listOf(pChoice("mode", listOf("X% of Y", "X is what % of Y", "% change from X to Y", "Y plus X%", "Y minus X%"), "Calculation"),
                pNum("x", "X"), pNum("y", "Y")), listOf(oNum())) {
            val x = it.num("x"); val y = it.num("y")
            val r = when (it.text("mode")) {
                "X% of Y" -> x / 100 * y
                "X is what % of Y" -> { if (y == 0.0) throw OperationException("Y cannot be zero"); x / y * 100 }
                "% change from X to Y" -> { if (x == 0.0) throw OperationException("X cannot be zero"); (y - x) / kotlin.math.abs(x) * 100 }
                "Y plus X%" -> y * (1 + x / 100)
                else -> y * (1 - x / 100)
            }
            mapOf("result" to num(r))
        },
        op("calc.vat", "VAT", "Calculators", "Add or remove VAT / sales tax",
            listOf(pNum("amount", "Amount"), pNum("rate", "Rate %", default = "21"), pChoice("mode", listOf("add VAT to net", "remove VAT from gross"), "Mode")),
            listOf(oNum("net", "Net"), oNum("vat", "VAT"), oNum("gross", "Gross"))) {
            val a = it.num("amount"); val r = it.num("rate") / 100
            val (net, gross) = if (it.text("mode").startsWith("add")) a to a * (1 + r) else a / (1 + r) to a
            mapOf("net" to num(Math.round(net * 100) / 100.0), "vat" to num(Math.round((gross - net) * 100) / 100.0), "gross" to num(Math.round(gross * 100) / 100.0))
        },
        op("calc.salary", "Salary", "Calculators", "Gross-to-net estimate with your own flat rates (not country tax tables)",
            listOf(pNum("gross", "Gross amount"), pChoice("period", listOf("year", "month", "hour"), "Gross is per"), pNum("hoursPerWeek", "Hours per week", default = "40"),
                pNum("taxPct", "Income tax %", default = "30"), pNum("socialPct", "Social contributions %", default = "0"), pNum("deductions", "Other yearly deductions", default = "0")),
            listOf(oTable())) {
            val hours = it.num("hoursPerWeek")
            val yearly = when (it.text("period")) { "month" -> it.num("gross") * 12; "hour" -> it.num("gross") * hours * 52; else -> it.num("gross") }
            val tax = yearly * it.num("taxPct") / 100; val social = yearly * it.num("socialPct") / 100
            val net = yearly - tax - social - it.num("deductions")
            fun row(label: String, y: Double) = listOf(label, money(y), money(y / 12), money(y / 52), money(if (hours > 0) y / 52 / hours else 0.0))
            mapOf("table" to Value.Table(listOf("", "Year", "Month", "Week", "Hour"), listOf(
                row("Gross", yearly), row("Income tax", tax), row("Social", social), row("Other deductions", it.num("deductions")), row("Net", net))))
        },
        op("calc.loan", "Loan", "Calculators", "Monthly payment and amortisation",
            listOf(pNum("principal", "Loan amount", min = 0.0), pNum("rate", "Annual interest %", min = 0.0), pNum("years", "Term (years)", min = 0.1, max = 100.0)),
            listOf(oNum("payment", "Monthly payment"), oNum("interest", "Total interest"), oTable("schedule", "Yearly schedule"), oChart("chart", "Remaining balance"))) { a ->
            val p = a.num("principal"); val months = (a.num("years") * 12).toInt().coerceAtLeast(1)
            val pay = CalcFunctions.loanPayment(p, a.num("rate"), months)
            var bal = p; val rows = mutableListOf<List<String>>(); val labels = mutableListOf<String>(); val values = mutableListOf<Double>()
            var yInt = 0.0; var yPrin = 0.0
            for (m in 1..months) {
                val interest = bal * a.num("rate") / 100 / 12
                val principalPart = pay - interest
                bal = (bal - principalPart).coerceAtLeast(0.0); yInt += interest; yPrin += principalPart
                if (m % 12 == 0 || m == months) {
                    val y = (m + 11) / 12
                    rows += listOf(y.toString(), money(yPrin), money(yInt), money(bal)); labels += "Y$y"; values += bal; yInt = 0.0; yPrin = 0.0
                }
            }
            mapOf("payment" to num(Math.round(pay * 100) / 100.0), "interest" to num(Math.round((pay * months - p) * 100) / 100.0),
                "schedule" to Value.Table(listOf("Year", "Principal", "Interest", "Balance"), rows), "chart" to Value.Chart(labels, values))
        },
        op("calc.compound", "Compound interest", "Calculators", "Growth with optional monthly contributions",
            listOf(pNum("principal", "Starting amount", min = 0.0), pNum("rate", "Annual rate %"), pNum("years", "Years", min = 1.0, max = 100.0),
                pChoice("frequency", listOf("monthly", "quarterly", "yearly"), "Compounding"), pNum("monthly", "Monthly contribution", default = "0")),
            listOf(oNum("final", "Final balance"), oNum("contributed", "Total contributed"), oNum("interest", "Interest earned"), oChart("chart", "Balance by year"))) { a ->
            val per = when (a.text("frequency")) { "monthly" -> 12; "quarterly" -> 4; else -> 1 }
            val years = a.int("years")
            val series = CalcFunctions.compound(a.num("principal"), a.num("rate"), years, per, a.num("monthly"))
            val contributed = a.num("principal") + a.num("monthly") * 12 * years
            val fin = series.last()
            mapOf("final" to num(Math.round(fin * 100) / 100.0), "contributed" to num(contributed), "interest" to num(Math.round((fin - contributed) * 100) / 100.0),
                "chart" to Value.Chart(series.indices.map { "Y${it + 1}" }, series))
        },
        op("calc.unit", "Unit conversion", "Converters", "Convert between units",
            listOf(pChoice("category", Units.categories.keys.toList(), "Category"), pNum("value", "Value"), pText("from", "From"), pText("to", "To")),
            listOf(oNum(), oText("formatted", "Formatted"))) {
            val r = Units.convert(it.text("category"), it.num("value"), it.text("from"), it.text("to"))
            mapOf("result" to num(r), "formatted" to txt("${formatNumber(it.num("value"))} ${it.text("from")} = ${formatNumber(r)} ${it.text("to")}"))
        },
        op("calc.date_diff", "Date difference", "Calculators", "Time between two dates",
            listOf(pDate("start", "Start date"), pDate("end", "End date")), listOf(oNum("days", "Days"), oTable())) {
            val s = runCatching { LocalDate.parse(it.text("start")) }.getOrElse { throw OperationException("Start date must be YYYY-MM-DD") }
            val e = runCatching { LocalDate.parse(it.text("end")) }.getOrElse { throw OperationException("End date must be YYYY-MM-DD") }
            val days = ChronoUnit.DAYS.between(s, e); val p = Period.between(s, e)
            var workdays = 0L; var d = minOf(s, e); while (d.isBefore(maxOf(s, e))) { if (d.dayOfWeek.value <= 5) workdays++; d = d.plusDays(1) }
            mapOf("days" to num(days.toDouble()), "table" to Value.Table(listOf("Unit", "Value"), listOf(
                listOf("Days", days.toString()), listOf("Weeks", formatNumber(days / 7.0)), listOf("Weekdays (Mon–Fri)", workdays.toString()),
                listOf("Years, months, days", "${p.years} y, ${p.months} m, ${p.days} d"))))
        },
        op("calc.date_add", "Add to date", "Calculators", "Add or subtract days, months, years",
            listOf(pDate("date", "Date"), pNum("years", "Years", default = "0"), pNum("months", "Months", default = "0"), pNum("days", "Days", default = "0")),
            listOf(oText())) {
            val d = runCatching { LocalDate.parse(it.text("date")) }.getOrElse { throw OperationException("Date must be YYYY-MM-DD") }
            val r = d.plusYears(it.num("years").toLong()).plusMonths(it.num("months").toLong()).plusDays(it.num("days").toLong())
            mapOf("result" to txt("$r (${r.dayOfWeek.name.lowercase().replaceFirstChar { c -> c.uppercase() }})"))
        },
        op("calc.time", "Time calculator", "Calculators", "Add, subtract or measure between times (HH:MM[:SS])",
            listOf(pText("a", "Time A"), pChoice("mode", listOf("add", "subtract", "between"), "Operation"), pText("b", "Time B")), listOf(oText())) {
            val a = CalcFunctions.parseTime(it.text("a")); val b = CalcFunctions.parseTime(it.text("b"))
            val r = when (it.text("mode")) { "add" -> a + b; "subtract" -> a - b; else -> (b - a).let { d -> if (d < 0) d + 86400 else d } }
            val clock = if (it.text("mode") != "between") " (clock: ${LocalTime.ofSecondOfDay(((r % 86400) + 86400) % 86400)})" else ""
            mapOf("result" to txt(CalcFunctions.fmtDuration(r) + clock))
        },
        op("calc.filesize", "File size converter", "Converters", "Decimal (KB) and binary (KiB) sizes",
            listOf(pNum("value", "Size"), pChoice("unit", listOf("B", "KB", "MB", "GB", "TB", "KiB", "MiB", "GiB", "TiB"), "Unit", default = "MB")), listOf(oTable())) {
            val bytes = Units.convert("Data", it.num("value"), it.text("unit"), "B")
            mapOf("table" to Value.Table(listOf("Unit", "Value"), listOf("B", "KB", "MB", "GB", "TB", "KiB", "MiB", "GiB", "TiB").map { u ->
                listOf(u, formatNumber(Units.convert("Data", bytes, "B", u)))
            }))
        },
        op("calc.transfer", "Data transfer time", "Calculators", "How long a download or upload takes",
            listOf(pNum("size", "Size"), pChoice("sizeUnit", listOf("MB", "GB", "TB", "MiB", "GiB"), "Size unit", default = "GB"),
                pNum("speed", "Speed"), pChoice("speedUnit", listOf("Mbit/s", "Gbit/s", "MB/s", "kbit/s"), "Speed unit")), listOf(oText(), oNum("seconds", "Seconds"))) {
            val bytes = Units.convert("Data", it.num("size"), it.text("sizeUnit"), "B")
            val bps = when (it.text("speedUnit")) { "Mbit/s" -> it.num("speed") * 1e6 / 8; "Gbit/s" -> it.num("speed") * 1e9 / 8; "kbit/s" -> it.num("speed") * 1e3 / 8; else -> it.num("speed") * 1e6 }
            if (bps <= 0) throw OperationException("Speed must be above zero")
            val s = bytes / bps
            mapOf("result" to txt(CalcFunctions.fmtDuration(s.toLong())), "seconds" to num(Math.round(s * 10) / 10.0))
        },
        op("calc.currency", "Currency converter", "Converters", "Live reference rates from the European Central Bank via frankfurter.app",
            listOf(pNum("amount", "Amount"), pText("from", "From (ISO code)", default = "EUR"), pText("to", "To (ISO code)", default = "USD")),
            listOf(oNum(), oText("source", "Source")), setOf(Capability.NETWORK)) { a ->
            require(Capability.NETWORK)
            val from = a.text("from").uppercase().trim(); val to = a.text("to").uppercase().trim()
            if (!from.matches(Regex("[A-Z]{3}")) || !to.matches(Regex("[A-Z]{3}"))) throw OperationException("Use 3-letter currency codes")
            if (from == to) return@op mapOf("result" to num(a.num("amount")), "source" to txt("Same currency"))
            val req = Request.Builder().url("https://api.frankfurter.app/latest?from=$from&to=$to").build()
            val body = http.newCall(req).execute().use { r -> if (!r.isSuccessful) throw OperationException("Rate service returned ${r.code}"); r.body!!.string() }
            val o = Json.parseToJsonElement(body).jsonObject
            val rate = o["rates"]?.jsonObject?.get(to)?.jsonPrimitive?.double ?: throw OperationException("No rate for $to")
            mapOf("result" to num(Math.round(a.num("amount") * rate * 10000) / 10000.0),
                "source" to txt("LIVE · ECB reference rate ${formatNumber(rate)} on ${o["date"]?.jsonPrimitive?.content} (frankfurter.app)"))
        },
    )
}
