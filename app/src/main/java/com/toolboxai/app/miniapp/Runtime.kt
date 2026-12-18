package com.toolboxai.app.miniapp

import android.content.Context
import android.net.Uri
import com.toolboxai.app.engine.Args
import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.engine.Limits
import com.toolboxai.app.engine.OpContext
import com.toolboxai.app.engine.OperationException
import com.toolboxai.app.engine.OperationRegistry
import com.toolboxai.app.engine.OutputStore
import com.toolboxai.app.engine.ParamSpec
import com.toolboxai.app.engine.ParamType
import com.toolboxai.app.engine.Value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient

enum class StepStatus { PENDING, RUNNING, DONE, SKIPPED, FAILED, WAITING_CONFIRMATION }

data class StepLog(val stepId: String, val title: String, val status: StepStatus, val message: String? = null, val attempts: Int = 0, val ms: Long = 0)

data class RunResult(
    val outputs: List<Pair<OutputView, Value?>>,
    val steps: List<StepLog>,
    val error: String? = null,
    val producedFiles: List<Uri> = emptyList(),
    val values: Map<String, Map<String, Value>> = emptyMap(),
) { val ok get() = error == null }

data class TestResult(val name: String, val passed: Boolean, val detail: String)

/** Pure binding helpers (unit tested). */
object Bindings {
    private val single = Regex("^\\$(input|step)\\.([A-Za-z0-9_]+)(?:\\.([A-Za-z0-9_]+))?$")
    private val template = Regex("\\{\\{\\s*(\\$[A-Za-z0-9_.]+)\\s*}}")

    fun resolve(expr: String, inputs: Map<String, Value>, steps: Map<String, Map<String, Value>>): Value? {
        // "a || b": first alternative that resolves to a non-empty value
        if (expr.contains("||")) {
            return expr.split("||").map { it.trim() }.firstNotNullOfOrNull { alt -> resolve(alt, inputs, steps)?.takeIf { truthy(it) || it is Value.Number || it is Value.Bool } }
        }
        val t = expr.trim()
        single.find(t)?.let { m ->
            val (kind, a, b) = m.destructured
            return if (kind == "input") inputs[a] else steps[a]?.get(b)
        }
        if (template.containsMatchIn(expr)) return Value.Text(template.replace(expr) { mr -> resolve(mr.groupValues[1], inputs, steps)?.asText() ?: "" })
        return Value.Text(expr)
    }

    /** "$x", "$x == lit", "$x != lit", "$x > n", "$x < n", "!$x" */
    fun condition(cond: String, inputs: Map<String, Value>, steps: Map<String, Map<String, Value>>): Boolean {
        val c = cond.trim()
        if (c.startsWith("!")) return !condition(c.substring(1), inputs, steps)
        val m = Regex("^(\\S+)\\s*(==|!=|>=|<=|>|<|contains)\\s*(.*)$").find(c)
        if (m == null) return truthy(resolve(c, inputs, steps))
        val (l, op, r) = m.destructured
        val lv = resolve(l, inputs, steps)?.asText() ?: ""
        val rv = (resolve(r.trim().removeSurrounding("\"").removeSurrounding("'"), inputs, steps)?.asText() ?: "")
        val ln = lv.toDoubleOrNull(); val rn = rv.toDoubleOrNull()
        return when (op) {
            "==" -> if (ln != null && rn != null) ln == rn else lv.equals(rv, ignoreCase = true)
            "!=" -> if (ln != null && rn != null) ln != rn else !lv.equals(rv, ignoreCase = true)
            "contains" -> lv.contains(rv, ignoreCase = true)
            else -> { if (ln == null || rn == null) false else when (op) { ">" -> ln > rn; "<" -> ln < rn; ">=" -> ln >= rn; else -> ln <= rn } }
        }
    }

    fun truthy(v: Value?): Boolean = when (v) {
        null -> false
        is Value.Bool -> v.value
        is Value.Number -> v.value != 0.0
        is Value.Files -> v.uris.isNotEmpty()
        is Value.Table -> v.rows.isNotEmpty()
        is Value.Chart -> v.values.isNotEmpty()
        is Value.Text -> v.value.isNotBlank() && v.value.lowercase() !in setOf("false", "0", "no", "off")
    }

    fun coerce(v: Value?, p: ParamSpec): Value? {
        val value = v ?: p.default?.let { Value.Text(it) } ?: return null
        return when (p.type) {
            ParamType.NUMBER -> when (value) {
                is Value.Number -> value
                else -> value.asText().trim().replace(',', '.').takeIf { it.isNotEmpty() }?.let { s ->
                    Value.Number(s.toDoubleOrNull() ?: throw OperationException("'${p.label}' must be a number (got \"$s\")"))
                }
            }?.also { n -> val d = (n as Value.Number).value
                p.min?.let { if (d < it) throw OperationException("'${p.label}' must be at least ${com.toolboxai.app.engine.formatNumber(it)}") }
                p.max?.let { if (d > it) throw OperationException("'${p.label}' must be at most ${com.toolboxai.app.engine.formatNumber(it)}") } }
            ParamType.BOOL -> if (value is Value.Bool) value else Value.Bool(truthy(value))
            ParamType.CHOICE -> value.asText().let { s ->
                if (p.choices.isNotEmpty() && p.choices.none { it == s }) {
                    p.choices.firstOrNull { it.equals(s, true) }?.let { Value.Text(it) } ?: throw OperationException("'${p.label}' must be one of ${p.choices.joinToString()}")
                } else Value.Text(s)
            }
            ParamType.FILE, ParamType.FILES, ParamType.IMAGE, ParamType.IMAGES -> when (value) {
                is Value.Files -> value
                is Value.Text -> if (value.value.isBlank()) null else throw OperationException("'${p.label}' needs a selected file")
                else -> throw OperationException("'${p.label}' needs a selected file")
            }
            else -> if (value is Value.Text) value else Value.Text(value.asText())
        }
    }
}

/**
 * Executes validated mini-apps/workflows: resolves bindings, validates inputs, enforces permissions,
 * file-size/batch limits and timeouts, supports retries, conditional steps, confirmation gates and
 * cancellation (through coroutine cancellation).
 */
class MiniAppRuntime(
    private val ctx: Context,
    private val registry: OperationRegistry,
    private val http: OkHttpClient,
) {
    suspend fun run(
        app: MiniApp,
        inputs: Map<String, Value>,
        granted: Set<Capability>,
        limits: Limits,
        jobId: String,
        defaultFolder: Uri? = null,
        confirm: suspend (message: String, preview: List<Pair<String, Value>>) -> Boolean = { _, _ -> false },
        onStep: (List<StepLog>) -> Unit = {},
        onProgress: (Float) -> Unit = {},
    ): RunResult {
        val validation = Validator(registry).validate(app)
        if (!validation.ok) return RunResult(emptyList(), emptyList(), "Tool definition is invalid: ${validation.errors.first()}")

        // Input validation
        for (f in app.inputs) {
            val v = inputs[f.id]
            val empty = v == null || (v is Value.Text && v.value.isBlank()) || (v is Value.Files && v.uris.isEmpty())
            if (f.required && empty && f.default == null && f.component !in setOf("checkbox", "switch")) return RunResult(emptyList(), emptyList(), "'${f.label}' is required")
            if (v is Value.Files) {
                if (v.uris.size > limits.maxFiles) return RunResult(emptyList(), emptyList(), "'${f.label}': at most ${limits.maxFiles} files")
                for (u in v.uris) {
                    val info = runCatching { FileIO.info(ctx, u) }.getOrNull() ?: return RunResult(emptyList(), emptyList(), "A selected file is no longer accessible")
                    if (info.size > limits.maxFileBytes) return RunResult(emptyList(), emptyList(), "${info.name} exceeds the ${limits.maxFileBytes / 1_048_576} MB limit")
                    if (f.accept.isNotEmpty() && info.mime != null && f.accept.none { a -> info.mime.startsWith(a) || FileIO.extension(info.name) == a.removePrefix(".") })
                        return RunResult(emptyList(), emptyList(), "${info.name} is not an accepted file type for '${f.label}'")
                }
            }
        }
        val effectiveInputs = HashMap<String, Value>()
        app.inputs.forEach { f -> (inputs[f.id] ?: f.default?.let { Value.Text(it) })?.let { effectiveInputs[f.id] = it } }

        val missing = app.permissions.mapNotNull { runCatching { Capability.valueOf(it) }.getOrNull() }.filter { it !in granted }
        if (missing.isNotEmpty()) return RunResult(emptyList(), emptyList(), "Permission needed: ${missing.joinToString { it.label }}")

        val outputs = OutputStore(ctx, jobId)
        val stepResults = LinkedHashMap<String, Map<String, Value>>()
        val logs = app.steps.map { s -> StepLog(s.id, s.label ?: registry[s.operation]?.title ?: s.operation, StepStatus.PENDING) }.toMutableList()
        onStep(logs.toList())
        val produced = mutableListOf<Uri>()
        var error: String? = null

        for ((i, step) in app.steps.withIndex()) {
            val op = registry[step.operation]!!
            if (step.runIf != null && !Bindings.condition(step.runIf, effectiveInputs, stepResults)) {
                logs[i] = logs[i].copy(status = StepStatus.SKIPPED, message = "Condition not met"); onStep(logs.toList()); continue
            }
            if (step.confirm || op.requiresConfirmation) {
                logs[i] = logs[i].copy(status = StepStatus.WAITING_CONFIRMATION); onStep(logs.toList())
                val preview = stepResults.entries.lastOrNull()?.value?.entries?.map { it.key to it.value } ?: emptyList()
                val msg = step.confirmMessage ?: "Run “${logs[i].title}”?" + if (op.requiresConfirmation) " This saves files outside the app." else ""
                if (!confirm(msg, preview)) {
                    logs[i] = logs[i].copy(status = StepStatus.SKIPPED, message = "Cancelled by you"); onStep(logs.toList())
                    error = "Stopped: you declined “${logs[i].title}”"; break
                }
            }
            val args = HashMap<String, Value>()
            try {
                for (p in op.inputs) {
                    val bound = step.args[p.name]?.let { Bindings.resolve(it, effectiveInputs, stepResults) }
                    Bindings.coerce(bound, p)?.let { args[p.name] = it }
                }
            } catch (e: OperationException) {
                logs[i] = logs[i].copy(status = StepStatus.FAILED, message = e.message); onStep(logs.toList()); error = e.message; break
            }

            var attempt = 0
            val t0 = System.currentTimeMillis()
            while (true) {
                attempt++
                logs[i] = logs[i].copy(status = StepStatus.RUNNING, attempts = attempt); onStep(logs.toList())
                try {
                    val opCtx = OpContext(ctx, granted, limits, http, outputs, defaultFolder) { p -> onProgress((i + p.coerceIn(0f, 1f)) / app.steps.size) }
                    val result = withTimeout(limits.timeoutMs) { op.execute(opCtx, Args(args)) }
                    stepResults[step.id] = result
                    result.values.filterIsInstance<Value.Files>().forEach { produced += it.uris }
                    logs[i] = logs[i].copy(status = StepStatus.DONE, ms = System.currentTimeMillis() - t0); onStep(logs.toList())
                    break
                } catch (e: TimeoutCancellationException) {
                    logs[i] = logs[i].copy(status = StepStatus.FAILED, message = "Timed out"); error = "“${logs[i].title}” timed out"; break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    val msg = (e as? OperationException)?.message ?: (e.message ?: e.javaClass.simpleName)
                    if (attempt <= step.retries && e !is OperationException) { delay(500L * attempt); continue }
                    logs[i] = logs[i].copy(status = StepStatus.FAILED, message = msg, ms = System.currentTimeMillis() - t0)
                    if (step.onError == "continue") { onStep(logs.toList()); break }
                    error = msg; break
                }
            }
            onStep(logs.toList())
            if (error != null) break
            onProgress((i + 1f) / app.steps.size)
        }

        val views = app.outputs.map { o -> o to Bindings.resolve(o.source, effectiveInputs, stepResults).takeIf { o.source.contains("$") } }
        return RunResult(views, logs.toList(), error, produced, stepResults)
    }

    /** Runs the definition's self-tests (those that need no files). Used before publishing AI-generated tools. */
    suspend fun runTests(app: MiniApp, limits: Limits): List<TestResult> = app.tests.map { t ->
        val inputs = t.inputs.mapValues { Value.Text(it.value) as Value }
        val granted = app.permissions.mapNotNull { runCatching { Capability.valueOf(it) }.getOrNull() }.toSet() - Capability.WRITE_FILES
        val r = run(app, inputs, granted, limits, "test-${System.nanoTime()}")
        if (!r.ok) return@map TestResult(t.name, false, r.error ?: "failed")
        val failures = t.expect.mapNotNull { (binding, expected) ->
            val actual = Bindings.resolve(binding, inputs, r.values)?.asText() ?: ""
            val pass = when {
                expected.startsWith("~") -> actual.contains(expected.substring(1))
                expected.startsWith("re:") -> Regex(expected.substring(3)).containsMatchIn(actual)
                else -> actual.trim() == expected.trim()
            }
            if (pass) null else "$binding: expected “$expected”, got “${actual.take(120)}”"
        }
        TestResult(t.name, failures.isEmpty(), failures.joinToString("; ").ifEmpty { "passed" })
    }
}
