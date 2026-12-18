package com.toolboxai.app.miniapp

import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.OperationRegistry
import com.toolboxai.app.engine.ParamType
import com.toolboxai.app.engine.SupportLevel

data class ValidationResult(val errors: List<String>, val warnings: List<String>) {
    val ok get() = errors.isEmpty()
}

/**
 * Validates a mini-app definition before it is saved, imported or run. Rejects unknown components,
 * unknown operations, undeclared permissions, dangling bindings and oversized definitions.
 */
class Validator(private val registry: OperationRegistry) {
    private val idRe = Regex("^[a-z0-9][a-z0-9_.-]{1,63}$")
    private val fieldRe = Regex("^[A-Za-z][A-Za-z0-9_]{0,39}$")
    private val bindingRe = Regex("\\$(input|step)\\.([A-Za-z0-9_]+)(?:\\.([A-Za-z0-9_]+))?")

    fun validate(app: MiniApp): ValidationResult {
        val e = mutableListOf<String>(); val w = mutableListOf<String>()
        if (app.schemaVersion != 1) e += "Unsupported schemaVersion ${app.schemaVersion}"
        if (!idRe.matches(app.id)) e += "id must be lowercase letters, digits, '.', '_' or '-' (2–64 chars)"
        if (app.name.isBlank() || app.name.length > 60) e += "name must be 1–60 characters"
        if (app.description.length > 500) e += "description is longer than 500 characters"
        if (!Regex("^\\d+\\.\\d+\\.\\d+$").matches(app.version)) e += "version must look like 1.0.0"
        if (app.kind !in setOf("tool", "workflow")) e += "kind must be 'tool' or 'workflow'"
        if (app.inputs.size > 40) e += "At most 40 inputs"
        if (app.steps.isEmpty()) e += "At least one step is required"
        if (app.steps.size > 25) e += "At most 25 steps"
        if (app.outputs.isEmpty()) e += "At least one output view is required"
        if (app.outputs.size > 20) e += "At most 20 outputs"

        val declared = app.permissions.mapNotNull { p -> runCatching { Capability.valueOf(p) }.getOrElse { e += "Unknown permission '$p'"; null } }.toSet()

        // Inputs
        val fieldIds = HashSet<String>()
        app.inputs.forEach { f ->
            if (!fieldRe.matches(f.id)) e += "Input id '${f.id}' is invalid"
            if (!fieldIds.add(f.id)) e += "Duplicate input id '${f.id}'"
            if (f.component !in Components.inputs) e += "Input '${f.id}': unknown component '${f.component}'"
            if (f.component == "dropdown" && f.options.isEmpty()) e += "Dropdown '${f.id}' needs options"
            if (f.component == "slider" && (f.min == null || f.max == null)) e += "Slider '${f.id}' needs min and max"
            if (f.min != null && f.max != null && f.min > f.max) e += "Input '${f.id}': min > max"
            if (f.tab != null && f.tab !in app.tabs) e += "Input '${f.id}' uses undeclared tab '${f.tab}'"
            if (f.label.length > 80) e += "Input '${f.id}' label is too long"
        }
        if (app.inputs.any { it.component in Components.fileInputs } && Capability.READ_FILES !in declared)
            e += "File inputs require the READ_FILES permission"

        // Steps
        val stepOutputs = HashMap<String, Set<String>>()
        val needed = HashSet<Capability>()
        app.steps.forEach { s ->
            if (!fieldRe.matches(s.id)) e += "Step id '${s.id}' is invalid"
            if (stepOutputs.containsKey(s.id)) e += "Duplicate step id '${s.id}'"
            if (s.retries !in 0..3) e += "Step '${s.id}': retries must be 0–3"
            if (s.onError !in setOf("stop", "continue")) e += "Step '${s.id}': onError must be stop or continue"
            val op = registry[s.operation]
            if (op == null) { e += "Step '${s.id}': unknown operation '${s.operation}'"; stepOutputs[s.id] = emptySet(); return@forEach }
            if (op.support == SupportLevel.UNSUPPORTED) e += "Step '${s.id}': '${op.id}' is not available yet"
            if (op.support == SupportLevel.PARTIAL) w += "${op.title}: ${op.supportNote ?: "partial support"}"
            needed += op.capabilities
            val paramNames = op.inputs.map { it.name }.toSet()
            s.args.keys.filter { it !in paramNames }.forEach { e += "Step '${s.id}': '${op.id}' has no parameter '$it'" }
            op.inputs.filter { it.required && it.default == null && it.type != ParamType.BOOL && it.name !in s.args }
                .forEach { e += "Step '${s.id}': required parameter '${it.name}' is not bound" }
            s.args.values.forEach { checkBindings(it, fieldIds, stepOutputs, "Step '${s.id}'", e) }
            s.runIf?.let { checkBindings(it, fieldIds, stepOutputs, "Step '${s.id}' condition", e) }
            if (op.requiresConfirmation && !s.confirm) w += "Step '${s.id}' will ask for confirmation before ${op.title.lowercase()}"
            stepOutputs[s.id] = op.outputs.map { it.name }.toSet()
        }
        (needed - declared).forEach { e += "Operation(s) need the ${it.name} permission, which is not declared" }
        (declared - needed - (if (app.inputs.any { it.component in Components.fileInputs }) setOf(Capability.READ_FILES) else emptySet()))
            .forEach { w += "Permission ${it.name} is declared but not used" }

        // Outputs
        app.outputs.forEach { o ->
            if (o.component !in Components.outputs) e += "Output '${o.label}': unknown component '${o.component}'"
            checkBindings(o.source, fieldIds, stepOutputs, "Output '${o.label}'", e)
            if (!o.source.contains("$")) e += "Output '${o.label}' must reference a step or input"
            if (o.tab != null && o.tab !in app.tabs) e += "Output '${o.label}' uses undeclared tab '${o.tab}'"
        }

        // Tests
        app.tests.forEach { t ->
            t.inputs.keys.filter { it !in fieldIds }.forEach { e += "Test '${t.name}': unknown input '$it'" }
            t.expect.keys.forEach { checkBindings(it, fieldIds, stepOutputs, "Test '${t.name}'", e) }
        }
        return ValidationResult(e.distinct(), w.distinct())
    }

    private fun checkBindings(text: String, fields: Set<String>, steps: Map<String, Set<String>>, where: String, e: MutableList<String>) {
        bindingRe.findAll(text).forEach { m ->
            val (kind, a, b) = m.destructured
            when (kind) {
                "input" -> if (a !in fields) e += "$where references unknown input '$a'"
                "step" -> {
                    val outs = steps[a]
                    if (outs == null) e += "$where references step '$a' that doesn't run before it"
                    else if (b.isEmpty()) e += "$where must name an output of step '$a'"
                    else if (b !in outs) e += "$where: step '$a' has no output '$b' (has: ${outs.joinToString()})"
                }
            }
        }
    }
}
