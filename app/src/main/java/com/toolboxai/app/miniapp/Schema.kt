package com.toolboxai.app.miniapp

import kotlinx.serialization.Serializable

/**
 * Declarative mini-app definition (schemaVersion 1). Mini-apps and workflows share this schema:
 * a workflow is a mini-app whose steps chain several operations, with optional confirmation gates.
 *
 * Bindings (used in step args, conditions and outputs):
 *   "$input.<fieldId>"          value of an input component
 *   "$step.<stepId>.<output>"   output of an earlier step
 *   anything else               a literal string (coerced to the parameter type)
 *   "{{$input.a}} and {{$input.b}}"  template text with embedded bindings
 */
@Serializable
data class MiniApp(
    val schemaVersion: Int = 1,
    val id: String,
    val name: String,
    val description: String = "",
    val icon: String = "build",
    val version: String = "1.0.0",
    val category: String = "Custom",
    val kind: String = "tool", // tool | workflow
    val permissions: List<String> = emptyList(),
    val tabs: List<String> = emptyList(),
    val inputs: List<Field> = emptyList(),
    val steps: List<Step> = emptyList(),
    val outputs: List<OutputView> = emptyList(),
    val tests: List<ToolTest> = emptyList(),
    val autoRun: Boolean = false,
    val runLabel: String = "Run",
)

@Serializable
data class Field(
    val id: String,
    val component: String, // text | multiline | number | file | files | image | images | dropdown | checkbox | switch | slider | date
    val label: String,
    val required: Boolean = true,
    val default: String? = null,
    val options: List<String> = emptyList(),
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
    val accept: List<String> = emptyList(),
    val help: String? = null,
    val tab: String? = null,
    val setting: Boolean = false, // remembered between runs ("saved configuration")
    val placeholder: String? = null,
)

@Serializable
data class Step(
    val id: String,
    val operation: String,
    val args: Map<String, String> = emptyMap(),
    val label: String? = null,
    val runIf: String? = null,       // "$input.flag", "$input.mode == pdf", "$step.s1.count > 0"
    val retries: Int = 0,            // 0..3
    val onError: String = "stop",    // stop | continue
    val confirm: Boolean = false,    // pause and show a preview of earlier outputs before running
    val confirmMessage: String? = null,
)

@Serializable
data class OutputView(
    val component: String, // text | code | number | table | chart | files | image | html | card
    val label: String,
    val source: String,
    val tab: String? = null,
    val suffix: String? = null,
)

@Serializable
data class ToolTest(
    val name: String,
    val inputs: Map<String, String>,
    val expect: Map<String, String>,   // binding -> expected text (exact) or "~substring" or "re:<regex>"
)

object Components {
    val inputs = setOf("text", "multiline", "number", "file", "files", "image", "images", "dropdown", "checkbox", "switch", "slider", "date")
    val outputs = setOf("text", "code", "number", "table", "chart", "files", "image", "html", "card")
    val fileInputs = setOf("file", "files", "image", "images")
}
