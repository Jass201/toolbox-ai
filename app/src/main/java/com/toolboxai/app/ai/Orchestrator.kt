package com.toolboxai.app.ai

import com.toolboxai.app.data.ToolRepository
import com.toolboxai.app.di.AppJson
import com.toolboxai.app.miniapp.MiniApp
import com.toolboxai.app.miniapp.TestResult
import com.toolboxai.app.miniapp.ValidationResult
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class RunRequest(val toolId: String? = null, val operation: String? = null, val args: Map<String, String> = emptyMap())

@Serializable
data class AppSpecDraft(val appName: String = "", val description: String = "", val features: List<String> = emptyList())

@Serializable
data class AssistantReply(
    val type: String = "message", // message | question | tool | run | app_spec
    val text: String = "",
    val tool: MiniApp? = null,
    val run: RunRequest? = null,
    val appSpec: AppSpecDraft? = null,
    val suggestions: List<String> = emptyList(),
)

/** A generated tool plus what we verified about it. */
@Serializable
data class ToolDraft(
    val definition: MiniApp,
    val errors: List<String>,
    val warnings: List<String>,
    val tests: List<String>,
    val testsPassed: Int,
    val testsTotal: Int,
    val repairRounds: Int,
) {
    val valid get() = errors.isEmpty()
    val testStatus get() = when { !valid -> "failed"; testsTotal == 0 -> "manual"; testsPassed == testsTotal -> "passed"; else -> "failed" }
}

data class Attachment(val name: String, val mime: String, val sizeBytes: Long, val text: String? = null, val imageBase64: String? = null)

/**
 * Turns natural-language requests into structured, validated results:
 * understand → (ask) → specify → choose registered operations → generate definition → validate → test → hand back for publishing.
 */
@Singleton
class Orchestrator @Inject constructor(
    private val ai: AiClient,
    private val tools: ToolRepository,
) {
    private fun systemPrompt(currentTool: MiniApp?): String = """
You are the assistant inside TOOLBOX AI, an Android app that builds working tools from plain-language requests.
You never invent capabilities. Tools can ONLY call the registered operations listed below. If a request needs something not
listed, say so plainly and offer the closest real option. Never present a prototype as finished.

Always reply with ONE JSON object and nothing else:
{"type":"message","text":"…","suggestions":["…"]}                      — answers, explanations, code (markdown allowed in text)
{"type":"question","text":"…"}                                          — ask ONE clarifying question when the request is genuinely ambiguous
{"type":"tool","text":"short summary of what you built","tool":{MiniApp}} — create a new tool/workflow, or modify the current one
{"type":"run","text":"…","run":{"operation":"op.id","args":{"param":"literal"}}} — run one operation now on text the user gave (no files)
{"type":"app_spec","text":"…","appSpec":{"appName":"…","description":"…","features":["…"]}} — user wants a standalone Android app/APK

MiniApp schema (schemaVersion 1):
{"schemaVersion":1,"id":"kebab-or-dotted-lowercase","name":"…","description":"…","icon":"material icon name","version":"1.0.0",
 "category":"Documents|Productivity|Media|Images|Developer tools|Finance|Utilities|Custom","kind":"tool|workflow",
 "permissions":["READ_FILES","WRITE_FILES","NETWORK"], "tabs":[],
 "inputs":[{"id":"camelCase","component":"text|multiline|number|file|files|image|images|dropdown|checkbox|switch|slider|date","label":"…",
            "required":true,"default":"…","options":["…"],"min":0,"max":100,"step":1,"accept":["image/","application/pdf"],"help":"…","setting":false}],
 "steps":[{"id":"s1","operation":"op.id","args":{"param":"${'$'}input.fieldId | ${'$'}step.s0.outputName | literal | text {{${'$'}input.x}}"},"label":"…","runIf":"${'$'}input.flag | ${'$'}input.mode == pdf","retries":0,"onError":"stop","confirm":false}],
 "outputs":[{"component":"text|code|number|table|chart|files|image|html|card","label":"…","source":"${'$'}step.s1.outputName"}],
 "tests":[{"name":"…","inputs":{"fieldId":"value"},"expect":{"${'$'}step.s1.result":"exact | ~substring | re:regex"}}],
 "autoRun":false,"runLabel":"Run"}
Rules: declare every permission the steps need (file inputs need READ_FILES; files.save_to_folder needs WRITE_FILES and set confirm:true).
Steps may only bind to inputs or to EARLIER steps. An arg may be "A || B" to fall back to B when A is empty (e.g. after a skipped step). Use only parameter names listed for each operation. Add 1–3 tests whenever the tool
works without files. When modifying the current tool keep its id and bump the version (1.0.0 → 1.1.0). Prefer one clear tool over many.
Destructive, overwriting or uploading steps must have "confirm":true. Keep processing on-device; never add NETWORK unless required.

Registered operations (id (title) in: params → out: outputs):
${tools.registry.catalogue()}
${currentTool?.let { "\nCURRENT TOOL being edited:\n" + tools.toJson(it) } ?: ""}
""".trimIndent()

    suspend fun reply(history: List<Turn>, currentTool: MiniApp?): Pair<AssistantReply, ToolDraft?> {
        val raw = ai.complete(systemPrompt(currentTool), history)
        val reply = parseReply(raw)
        if (reply.type != "tool" || reply.tool == null) return reply to null
        return reply to verify(reply.tool, history, currentTool)
    }

    /** Validate → repair (≤2) → self-test → repair on failure (≤1). */
    private suspend fun verify(initial: MiniApp, history: List<Turn>, currentTool: MiniApp?): ToolDraft {
        var def = initial
        var rounds = 0
        var v: ValidationResult = tools.validate(def)
        while (!v.ok && rounds < 2) {
            rounds++
            def = repair(def, history, currentTool, "The definition failed validation:\n- " + v.errors.joinToString("\n- ")) ?: break
            v = tools.validate(def)
        }
        var tests: List<TestResult> = emptyList()
        if (v.ok && def.tests.isNotEmpty()) {
            tests = tools.runtime.runTests(def, tools.limits())
            if (tests.any { !it.passed } && rounds < 3) {
                rounds++
                repair(def, history, currentTool, "Self-tests failed:\n- " + tests.filter { !it.passed }.joinToString("\n- ") { "${it.name}: ${it.detail}" } +
                    "\nFix the tool (not the tests) unless the test expectation itself is wrong.")?.let { fixed ->
                    val fv = tools.validate(fixed)
                    if (fv.ok) { def = fixed; v = fv; tests = tools.runtime.runTests(def, tools.limits()) }
                }
            }
        }
        return ToolDraft(def, v.errors, v.warnings, tests.map { "${if (it.passed) "✓" else "✗"} ${it.name}: ${it.detail}" },
            tests.count { it.passed }, tests.size, rounds)
    }

    private suspend fun repair(def: MiniApp, history: List<Turn>, currentTool: MiniApp?, problem: String): MiniApp? {
        val turns = history + Turn.text("assistant", """{"type":"tool","tool":${tools.toJson(def)}}""") +
            Turn.text("user", "$problem\nReturn the corrected full JSON reply with type \"tool\".")
        return runCatching { parseReply(ai.complete(systemPrompt(currentTool), turns)).tool }.getOrNull()
    }

    fun parseReply(raw: String): AssistantReply {
        val json = extractJson(raw) ?: return AssistantReply("message", raw.trim())
        return try {
            val el = AppJson.parseToJsonElement(json).jsonObject
            AppJson.decodeFromJsonElement<AssistantReply>(el)
        } catch (e: Exception) {
            // Fall back to showing the text if the model didn't follow the format
            runCatching { AppJson.parseToJsonElement(json).jsonObject["text"]?.jsonPrimitive?.content }.getOrNull()
                ?.let { AssistantReply("message", it) } ?: AssistantReply("message", raw.trim())
        }
    }

    companion object {
        /** Finds the outermost JSON object, tolerating code fences and leading prose. */
        fun extractJson(s: String): String? {
            val start = s.indexOf('{'); if (start < 0) return null
            var depth = 0; var inStr = false; var esc = false
            for (i in start until s.length) {
                val c = s[i]
                if (inStr) { if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false; continue }
                when (c) { '"' -> inStr = true; '{' -> depth++; '}' -> { depth--; if (depth == 0) return s.substring(start, i + 1) } }
            }
            return null
        }
    }

    @Suppress("unused") private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content
}
