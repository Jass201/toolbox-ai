package com.toolboxai.app

import com.toolboxai.app.ai.Orchestrator
import com.toolboxai.app.engine.OperationRegistry
import com.toolboxai.app.engine.Value
import com.toolboxai.app.miniapp.*
import org.junit.Assert.*
import org.junit.Test

class ValidatorTest {
    private val registry = OperationRegistry()
    private val validator = Validator(registry)

    private fun app(vararg steps: Step, inputs: List<Field> = listOf(Field("text", "text", "Text")), perms: List<String> = emptyList(),
                    outputs: List<OutputView> = listOf(OutputView("text", "Out", "\$step.s1.result"))) =
        MiniApp(id = "test.tool", name = "Test", permissions = perms, inputs = inputs, steps = steps.toList(), outputs = outputs)

    @Test fun validToolPasses() {
        val r = validator.validate(app(Step("s1", "dev.base64", mapOf("text" to "\$input.text", "mode" to "encode"))))
        assertTrue(r.errors.toString(), r.ok)
    }
    @Test fun unknownOperationRejected() =
        assertFalse(validator.validate(app(Step("s1", "shell.exec", mapOf("cmd" to "rm -rf /")))).ok)
    @Test fun unknownParameterRejected() =
        assertTrue(validator.validate(app(Step("s1", "dev.base64", mapOf("text" to "\$input.text", "evil" to "1")))).errors.any { it.contains("no parameter 'evil'") })
    @Test fun missingRequiredParameter() =
        assertTrue(validator.validate(app(Step("s1", "dev.base64", emptyMap()))).errors.any { it.contains("required parameter 'text'") })
    @Test fun undeclaredNetworkPermissionRejected() {
        val r = validator.validate(app(Step("s1", "net.http", mapOf("url" to "\$input.text")), outputs = listOf(OutputView("text", "Body", "\$step.s1.body"))))
        assertTrue(r.errors.any { it.contains("NETWORK") })
    }
    @Test fun fileInputNeedsReadPermission() {
        val r = validator.validate(app(Step("s1", "pdf.info", mapOf("file" to "\$input.f")), inputs = listOf(Field("f", "file", "PDF")),
            outputs = listOf(OutputView("number", "Pages", "\$step.s1.pages"))))
        assertTrue(r.errors.any { it.contains("READ_FILES") })
    }
    @Test fun forwardReferenceRejected() {
        val r = validator.validate(app(
            Step("s1", "dev.base64", mapOf("text" to "\$step.s2.result")),
            Step("s2", "dev.url", mapOf("text" to "\$input.text"))))
        assertTrue(r.errors.any { it.contains("doesn't run before") })
    }
    @Test fun unknownComponentRejected() =
        assertFalse(validator.validate(app(Step("s1", "dev.base64", mapOf("text" to "\$input.text")), inputs = listOf(Field("text", "iframe", "X")))).ok)

    @Test fun allBuiltinsValidate() {
        BuiltinTools.all(registry).forEach { a -> val r = validator.validate(a); assertTrue("${a.id}: ${r.errors}", r.ok) }
    }
}

class BindingsTest {
    private val inputs = mapOf("name" to Value.Text("Ada"), "flag" to Value.Bool(true), "n" to Value.Number(5.0), "empty" to Value.Text(""))
    private val steps = mapOf("s1" to mapOf("result" to Value.Text("done") as Value))

    @Test fun inputAndStep() {
        assertEquals("Ada", Bindings.resolve("\$input.name", inputs, steps)?.asText())
        assertEquals("done", Bindings.resolve("\$step.s1.result", inputs, steps)?.asText())
    }
    @Test fun template() = assertEquals("Hi Ada!", Bindings.resolve("Hi {{\$input.name}}!", inputs, steps)?.asText())
    @Test fun literal() = assertEquals("plain", Bindings.resolve("plain", inputs, steps)?.asText())
    @Test fun fallback() = assertEquals("Ada", Bindings.resolve("\$input.empty || \$input.name", inputs, steps)?.asText())
    @Test fun conditions() {
        assertTrue(Bindings.condition("\$input.flag", inputs, steps))
        assertTrue(Bindings.condition("\$input.n > 3", inputs, steps))
        assertFalse(Bindings.condition("\$input.name == Bob", inputs, steps))
        assertTrue(Bindings.condition("!\$input.empty", inputs, steps))
    }
}

class OrchestratorParsingTest {
    @Test fun extractsJsonFromProse() {
        val raw = "Sure! ```json\n{\"type\":\"message\",\"text\":\"a {brace} \\\"quoted\\\"\"}\n``` done"
        assertEquals("{\"type\":\"message\",\"text\":\"a {brace} \\\"quoted\\\"\"}", Orchestrator.extractJson(raw))
    }
    @Test fun noJson() = assertNull(Orchestrator.extractJson("no json here"))
}
