package com.toolboxai.app.miniapp

import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.Operation
import com.toolboxai.app.engine.OperationRegistry
import com.toolboxai.app.engine.OutputType
import com.toolboxai.app.engine.ParamType
import com.toolboxai.app.engine.ops.Units

/**
 * The built-in toolbox is itself made of mini-app definitions running on the same runtime as
 * AI-generated tools, so every built-in exercises (and proves) the engine.
 */
object BuiltinTools {
    private val longText = setOf("text", "json", "expression", "values", "headers", "body", "token", "pattern")

    private val discoverCategory = mapOf(
        "Developer" to "Developer tools", "Documents" to "Documents", "Images" to "Images", "Media" to "Media",
        "Utilities" to "Utilities", "Converters" to "Utilities", "Calculators" to "Productivity",
    )
    private val finance = setOf("calc.vat", "calc.salary", "calc.loan", "calc.compound", "calc.currency", "calc.percentage")

    private val icons = mapOf(
        "Developer" to "code", "Documents" to "description", "Images" to "image", "Media" to "movie",
        "Utilities" to "handyman", "Converters" to "swap_horiz", "Calculators" to "calculate",
    )

    /** Self-tests for pure operations — run in CI (unit tests) and before publishing edits. */
    private val tests: Map<String, List<ToolTest>> = mapOf(
        "dev.base64" to listOf(ToolTest("encode", mapOf("text" to "hello", "mode" to "encode"), mapOf("\$step.main.result" to "aGVsbG8="))),
        "dev.url" to listOf(ToolTest("encode", mapOf("text" to "a b&c", "mode" to "encode"), mapOf("\$step.main.result" to "a%20b%26c"))),
        "dev.hash" to listOf(ToolTest("sha256", mapOf("text" to "abc", "algorithm" to "SHA-256"), mapOf("\$step.main.result" to "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"))),
        "dev.json_format" to listOf(ToolTest("minify", mapOf("text" to "{ \"a\" : [1, 2] }", "style" to "minify"), mapOf("\$step.main.result" to "{\"a\":[1,2]}"))),
        "dev.regex" to listOf(ToolTest("count", mapOf("pattern" to "\\d+", "text" to "a1 b22 c333"), mapOf("\$step.main.count" to "3"))),
        "calc.vat" to listOf(ToolTest("add 21%", mapOf("amount" to "100", "rate" to "21", "mode" to "add VAT to net"), mapOf("\$step.main.gross" to "121"))),
        "calc.percentage" to listOf(ToolTest("of", mapOf("mode" to "X% of Y", "x" to "15", "y" to "200"), mapOf("\$step.main.result" to "30"))),
        "calc.evaluate" to listOf(ToolTest("precedence", mapOf("expression" to "2+3*4^2", "angle" to "rad"), mapOf("\$step.main.result" to "50"))),
        "calc.date_diff" to listOf(ToolTest("leap", mapOf("start" to "2024-02-01", "end" to "2024-03-01"), mapOf("\$step.main.days" to "29"))),
        "dev.color" to listOf(ToolTest("hex", mapOf("color" to "#5b4bc4"), mapOf("\$step.main.table" to "~rgb(91, 75, 196)"))),
        "text.case" to listOf(ToolTest("snake", mapOf("text" to "Hello World Again", "mode" to "snake_case"), mapOf("\$step.main.result" to "hello_world_again"))),
    )

    fun fromOperation(op: Operation): MiniApp {
        val inputs = op.inputs.map { p ->
            Field(
                id = p.name,
                component = when (p.type) {
                    ParamType.TEXT -> if (p.name in longText) "multiline" else "text"
                    ParamType.NUMBER -> "number"; ParamType.BOOL -> "switch"; ParamType.CHOICE -> "dropdown"; ParamType.DATE -> "date"
                    ParamType.FILE -> "file"; ParamType.FILES -> "files"; ParamType.IMAGE -> "image"; ParamType.IMAGES -> "images"
                },
                label = p.label, required = p.required && p.type != ParamType.BOOL, default = p.default, options = p.choices,
                min = p.min, max = p.max, accept = p.accept,
                setting = p.type in setOf(ParamType.CHOICE, ParamType.BOOL) || (p.type == ParamType.NUMBER && p.default != null),
            )
        }
        val perms = (op.capabilities + if (op.inputs.any { it.type in setOf(ParamType.FILE, ParamType.FILES, ParamType.IMAGE, ParamType.IMAGES) }) setOf(Capability.READ_FILES) else emptySet())
        val outputs = op.outputs.map { o ->
            OutputView(
                component = when (o.type) {
                    OutputType.TEXT -> if (o.name == "html") "html" else if (op.category == "Developer") "code" else "text"
                    OutputType.NUMBER -> "number"; OutputType.BOOL -> "text"; OutputType.FILES -> "files"
                    OutputType.TABLE -> "table"; OutputType.CHART -> "chart"; OutputType.IMAGE -> "image"
                },
                label = o.label, source = "\$step.main.${o.name}",
            )
        }
        val pureAuto = op.capabilities.isEmpty() && op.inputs.none { it.type in setOf(ParamType.FILE, ParamType.FILES, ParamType.IMAGE, ParamType.IMAGES) } && op.id.startsWith("calc.")
        return MiniApp(
            id = "builtin.${op.id}", name = op.title, description = op.description, icon = icons[op.category] ?: "build",
            category = if (op.id in finance) "Finance" else discoverCategory[op.category] ?: op.category,
            permissions = perms.map { it.name }.sorted(), inputs = inputs,
            steps = listOf(Step("main", op.id, op.inputs.associate { it.name to "\$input.${it.name}" })),
            outputs = outputs, tests = tests[op.id] ?: emptyList(), autoRun = pureAuto, runLabel = if (op.heavy) "Start" else "Run",
        )
    }

    private fun calculators(): List<MiniApp> = listOf(
        MiniApp(
            id = "builtin.calc.standard", name = "Calculator", description = "Standard calculator: + − × ÷ %, parentheses", icon = "calculate", category = "Productivity",
            inputs = listOf(Field("expression", "text", "Expression", placeholder = "12.5 * (3 + 4)")),
            steps = listOf(Step("main", "calc.evaluate", mapOf("expression" to "\$input.expression", "angle" to "rad"))),
            outputs = listOf(OutputView("number", "Result", "\$step.main.result")), autoRun = true,
            tests = listOf(ToolTest("basic", mapOf("expression" to "(1+2)*3"), mapOf("\$step.main.result" to "9"))),
        ),
        MiniApp(
            id = "builtin.calc.scientific", name = "Scientific calculator", description = "sin cos tan, log ln, √, x^y, n!, π, e, min/max/avg", icon = "functions", category = "Productivity",
            inputs = listOf(Field("expression", "text", "Expression", placeholder = "sin(30) + sqrt(2)^2 + 5!"), Field("angle", "dropdown", "Angles", options = listOf("deg", "rad"), default = "deg", setting = true)),
            steps = listOf(Step("main", "calc.evaluate", mapOf("expression" to "\$input.expression", "angle" to "\$input.angle"))),
            outputs = listOf(OutputView("number", "Result", "\$step.main.result")), autoRun = true,
            tests = listOf(ToolTest("trig", mapOf("expression" to "sin(30)*2", "angle" to "deg"), mapOf("\$step.main.result" to "1"))),
        ),
    ) + Units.categories.map { (cat, units) ->
        val names = units.keys.toList()
        MiniApp(
            id = "builtin.unit.${cat.lowercase()}", name = "$cat converter", description = "Convert ${cat.lowercase()} units", icon = "swap_horiz", category = "Utilities",
            inputs = listOf(Field("value", "number", "Value", default = "1"), Field("from", "dropdown", "From", options = names, default = names.first(), setting = true),
                Field("to", "dropdown", "To", options = names, default = names.getOrElse(1) { names.first() }, setting = true)),
            steps = listOf(Step("main", "calc.unit", mapOf("category" to cat, "value" to "\$input.value", "from" to "\$input.from", "to" to "\$input.to"))),
            outputs = listOf(OutputView("number", "Result", "\$step.main.result"), OutputView("text", "", "\$step.main.formatted")), autoRun = true,
        )
    }

    /** Ready-made workflow templates (also examples for the AI). */
    fun workflowTemplates(): List<MiniApp> = listOf(
        MiniApp(
            id = "template.images_to_pdf_pipeline", name = "Photos → compressed PDF", kind = "workflow", icon = "auto_awesome", category = "Documents",
            description = "Compress selected images, rename them sequentially, combine into a PDF, preview, then save to your output folder.",
            permissions = listOf("READ_FILES", "WRITE_FILES"),
            inputs = listOf(Field("images", "images", "Images", accept = listOf("image/")), Field("name", "text", "PDF name", default = "photos", setting = true),
                Field("quality", "slider", "JPEG quality", default = "75", min = 30.0, max = 95.0, step = 5.0, setting = true)),
            steps = listOf(
                Step("compress", "image.compress", mapOf("images" to "\$input.images", "quality" to "\$input.quality", "format" to "jpg", "maxSide" to "2000"), "Compress images"),
                Step("rename", "files.rename_sequence", mapOf("files" to "\$step.compress.files", "pattern" to "{{\$input.name}}_{n:3}"), "Rename sequentially"),
                Step("pdf", "pdf.images_to_pdf", mapOf("images" to "\$step.rename.files", "pageSize" to "A4", "name" to "\$input.name"), "Create PDF"),
                Step("save", "files.save_to_folder", mapOf("files" to "\$step.pdf.files"), "Save PDF", confirm = true, confirmMessage = "Save the PDF to your output folder?"),
            ),
            outputs = listOf(OutputView("table", "Compression", "\$step.compress.report"), OutputView("files", "PDF", "\$step.pdf.files"), OutputView("files", "Saved", "\$step.save.files")),
        ),
        MiniApp(
            id = "template.merge_compress_pdf", name = "Merge & compress PDFs", kind = "workflow", icon = "picture_as_pdf", category = "Documents",
            description = "Merge PDFs in order, optionally re-order pages, then compress images.",
            permissions = listOf("READ_FILES"),
            inputs = listOf(Field("files", "files", "PDF files", accept = listOf("application/pdf")), Field("order", "text", "Page order (optional, e.g. 3,1,2-)", required = false),
                Field("compress", "switch", "Compress", default = "true", setting = true)),
            steps = listOf(
                Step("merge", "pdf.merge", mapOf("files" to "\$input.files"), "Merge"),
                Step("reorder", "pdf.reorder", mapOf("file" to "\$step.merge.files", "order" to "\$input.order"), "Reorder pages", runIf = "\$input.order"),
                Step("compressA", "pdf.compress", mapOf("file" to "\$step.reorder.files || \$step.merge.files"), "Compress", runIf = "\$input.compress"),
            ),
            outputs = listOf(OutputView("files", "Merged", "\$step.merge.files"), OutputView("files", "Reordered", "\$step.reorder.files"),
                OutputView("files", "Compressed", "\$step.compressA.files"), OutputView("text", "Report", "\$step.compressA.report")),
        ),
        MiniApp(
            id = "template.ocr_to_docx", name = "Scan → editable document", kind = "workflow", icon = "document_scanner", category = "Documents",
            description = "Recognise text in photos of pages and save it as a Word document.",
            permissions = listOf("READ_FILES"),
            inputs = listOf(Field("images", "images", "Page photos"), Field("name", "text", "File name", default = "scan.md")),
            steps = listOf(
                Step("ocr", "image.ocr", mapOf("images" to "\$input.images"), "Recognise text"),
                Step("txt", "doc.text_to_file", mapOf("text" to "\$step.ocr.text", "name" to "\$input.name"), "Save text"),
                Step("docx", "doc.to_docx", mapOf("files" to "\$step.txt.files"), "Convert to DOCX"),
            ),
            outputs = listOf(OutputView("text", "Recognised text", "\$step.ocr.text"), OutputView("files", "Document", "\$step.docx.files")),
        ),
    )

    fun all(registry: OperationRegistry): List<MiniApp> =
        calculators() + registry.all().filter { it.id != "files.save_to_folder" }.map { fromOperation(it) } + workflowTemplates()
}
