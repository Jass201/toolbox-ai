package com.toolboxai.app

import com.toolboxai.app.docs.Csv
import com.toolboxai.app.docs.FormulaEngine
import com.toolboxai.app.docs.Sheet
import com.toolboxai.app.engine.Expr
import com.toolboxai.app.engine.OperationException
import com.toolboxai.app.engine.ops.ArchiveSafety
import com.toolboxai.app.engine.ops.CalcFunctions
import com.toolboxai.app.engine.ops.DevFunctions
import com.toolboxai.app.engine.ops.PageRanges
import com.toolboxai.app.engine.ops.Units
import org.junit.Assert.*
import org.junit.Test

class ExprTest {
    private val e = Expr()
    @Test fun precedence() = assertEquals(50.0, e.eval("2+3*4^2"), 1e-9)
    @Test fun parentheses() = assertEquals(20.0, e.eval("(2+3)*4"), 1e-9)
    @Test fun unaryMinus() = assertEquals(-8.0, e.eval("-2^3"), 1e-9)
    @Test fun rightAssociativePower() = assertEquals(512.0, e.eval("2^3^2"), 1e-9)
    @Test fun functionsAndConstants() = assertEquals(1.0, Expr(degrees = true).eval("sin(90)"), 1e-9)
    @Test fun factorial() = assertEquals(120.0, e.eval("5!"), 1e-9)
    @Test fun aggregate() = assertEquals(2.5, e.eval("avg(1,2,3,4)"), 1e-9)
    @Test fun comparisonsAndIf() = assertEquals(7.0, e.eval("if(3>2, 7, 9)"), 1e-9)
    @Test(expected = Expr.ExprException::class) fun divisionByZero() { e.eval("1/0") }
    @Test(expected = Expr.ExprException::class) fun unknownName() { e.eval("foo + 1") }
    @Test(expected = Expr.ExprException::class) fun trailingGarbage() { e.eval("1 + 2 )") }
}

class FormulaTest {
    @Test fun sumRangeAndRefs() {
        val s = Sheet(cells = mapOf("A1" to "1", "A2" to "2", "A3" to "3", "B1" to "=SUM(A1:A3)", "B2" to "=B1*2"))
        val f = FormulaEngine(s)
        assertEquals("6", f.display("B1")); assertEquals("12", f.display("B2"))
    }
    @Test fun cycleDetected() {
        val f = FormulaEngine(Sheet(cells = mapOf("A1" to "=B1", "B1" to "=A1")))
        assertTrue(f.display("A1").startsWith("#CYCLE"))
    }
    @Test fun textInRangeIsSkipped() = assertEquals("4", FormulaEngine(Sheet(cells = mapOf("A1" to "x", "A2" to "4", "B1" to "=SUM(A1:A2)"))).display("B1"))
}

class CsvTest {
    @Test fun quotedFieldsRoundTrip() {
        val rows = listOf(listOf("a", "b,c", "say \"hi\""), listOf("1", "line\nbreak", ""))
        assertEquals(rows, Csv.parse(Csv.write(rows), ','))
    }
    @Test fun detectsSemicolon() = assertEquals(';', Csv.detect("a;b;c\n1;2;3"))
}

class DevFunctionsTest {
    @Test fun base64() { assertEquals("aGVsbG8=", DevFunctions.base64("hello", false, false)); assertEquals("hello", DevFunctions.base64("aGVsbG8=", true, false)) }
    @Test fun urlEncode() = assertEquals("a%20b%26c", DevFunctions.url("a b&c", false))
    @Test fun sha256() = assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", DevFunctions.hash("abc".toByteArray(), "SHA-256"))
    @Test fun jsonMinify() = assertEquals("{\"a\":[1,2]}", DevFunctions.formatJson("{ \"a\" : [1, 2] }", "minify"))
    @Test(expected = OperationException::class) fun invalidJson() { DevFunctions.parseJson("{nope") }
    @Test fun xmlFormatKeepsInlineText() {
        val out = DevFunctions.formatXml("<a><b>text</b><c/></a>")
        assertEquals("<a>\n  <b>text</b>\n  <c/>\n</a>\n", out)
    }
    @Test fun xmlRejectsDoctype() = assertNotNull(DevFunctions.validateXml("<!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><x>&e;</x>"))
    @Test fun jwtDecode() {
        // {"alg":"none"}.{"sub":"1","exp":1}
        val j = DevFunctions.decodeJwt("eyJhbGciOiJub25lIn0.eyJzdWIiOiIxIiwiZXhwIjoxfQ.")
        assertTrue(j.payload.contains("\"sub\""))
        assertTrue(j.claims.any { it.first == "status" && it.second == "expired" })
    }
    @Test fun color() = assertTrue(DevFunctions.color("#5b4bc4").any { it[1] == "rgb(91, 75, 196)" })
    @Test fun caseConversion() = assertEquals("hello_world_again", DevFunctions.changeCase("Hello World Again", "snake_case"))
    @Test fun markdownEscapesHtml() = assertFalse(DevFunctions.markdownToHtml("<script>x</script>").contains("<script>"))
}

class CalcTest {
    @Test fun loanPayment() = assertEquals(536.82, CalcFunctions.loanPayment(100_000.0, 5.0, 360), 0.01)
    @Test fun zeroRateLoan() = assertEquals(100.0, CalcFunctions.loanPayment(1200.0, 0.0, 12), 1e-9)
    @Test fun temperature() = assertEquals(212.0, Units.convert("Temperature", 100.0, "°C", "°F"), 1e-9)
    @Test fun length() = assertEquals(1.609344, Units.convert("Length", 1.0, "mi", "km"), 1e-9)
    @Test fun binaryData() = assertEquals(1024.0, Units.convert("Data", 1.0, "MiB", "KiB"), 1e-9)
    @Test fun timeParse() = assertEquals(5400L, CalcFunctions.parseTime("1:30"))
}

class SafetyTest {
    @Test fun zipSlipBlocked() {
        assertNull(ArchiveSafety.safeRelativePath("../../etc/passwd"))
        assertNull(ArchiveSafety.safeRelativePath("/abs"))
        assertNull(ArchiveSafety.safeRelativePath("C:\\win"))
        assertNull(ArchiveSafety.safeRelativePath("a/../../b"))
        assertEquals("a/b.txt", ArchiveSafety.safeRelativePath("./a//b.txt"))
    }
    @Test fun pageRanges() {
        assertEquals(listOf(0, 1, 2, 4), PageRanges.parse("1-3,5", 6))
        assertEquals(listOf(4, 5), PageRanges.parse("5-", 6))
        assertEquals(listOf(2, 1, 0), PageRanges.parse("3-1", 6))
    }
    @Test(expected = OperationException::class) fun pageOutOfRange() { PageRanges.parse("9", 3) }
}
