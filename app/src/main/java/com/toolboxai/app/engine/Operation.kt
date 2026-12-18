package com.toolboxai.app.engine

import android.content.Context
import android.net.Uri
import okhttp3.OkHttpClient

/** Every capability a registered operation can require. Generated tools must declare each one they use. */
enum class Capability(val label: String, val description: String) {
    READ_FILES("Read selected files", "Read files the user explicitly picks"),
    WRITE_FILES("Save files", "Save results to a folder the user chose"),
    NETWORK("Internet access", "Send requests to the internet"),
    CAMERA("Camera", "Scan codes with the camera"),
}

enum class SupportLevel { SUPPORTED, PARTIAL, UNSUPPORTED }

enum class ParamType { TEXT, NUMBER, BOOL, CHOICE, DATE, FILE, FILES, IMAGE, IMAGES }

enum class OutputType { TEXT, NUMBER, BOOL, FILES, TABLE, CHART, IMAGE }

data class ParamSpec(
    val name: String,
    val type: ParamType,
    val label: String = name,
    val required: Boolean = true,
    val default: String? = null,
    val choices: List<String> = emptyList(),
    val min: Double? = null,
    val max: Double? = null,
    val accept: List<String> = emptyList(), // mime prefixes, e.g. "image/", "application/pdf"
)

data class OutputSpec(val name: String, val type: OutputType, val label: String = name)

/** Runtime values flowing between components and operations. */
sealed interface Value {
    data class Text(val value: String) : Value
    data class Number(val value: Double) : Value
    data class Bool(val value: Boolean) : Value
    data class Files(val uris: List<Uri>) : Value
    data class Table(val headers: List<String>, val rows: List<List<String>>) : Value
    data class Chart(val labels: List<String>, val values: List<Double>) : Value

    fun asText(): String = when (this) {
        is Text -> value
        is Number -> formatNumber(value)
        is Bool -> value.toString()
        is Files -> uris.joinToString("\n")
        is Table -> (listOf(headers) + rows).joinToString("\n") { it.joinToString(",") }
        is Chart -> labels.zip(values).joinToString("\n") { "${it.first}: ${formatNumber(it.second)}" }
    }
}

fun formatNumber(d: Double): String =
    if (d.isNaN() || d.isInfinite()) d.toString()
    else if (d == Math.rint(d) && kotlin.math.abs(d) < 1e15) d.toLong().toString()
    else "%.10g".format(java.util.Locale.ROOT, d).let { s ->
        if (s.contains('e')) s else if (s.contains('.')) s.trimEnd('0').trimEnd('.') else s
    }

data class Limits(
    val maxFileBytes: Long = 200L * 1024 * 1024,
    val maxFiles: Int = 100,
    val timeoutMs: Long = 10 * 60 * 1000L,
    val maxTextChars: Int = 5_000_000,
)

class OperationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Everything an operation may touch. Operations never receive raw Context access beyond what's here. */
class OpContext(
    val app: Context,
    val granted: Set<Capability>,
    val limits: Limits,
    val http: OkHttpClient,
    val outputs: OutputStore,
    val defaultFolder: Uri? = null,
    val progress: (Float) -> Unit = {},
) {
    fun require(cap: Capability) {
        if (cap !in granted) throw OperationException("Permission '${cap.label}' was not granted to this tool")
    }
}

class Args(private val map: Map<String, Value>) {
    operator fun contains(k: String) = map.containsKey(k)
    fun raw(k: String): Value? = map[k]
    fun text(k: String): String = map[k]?.asText() ?: ""
    fun textOrNull(k: String): String? = map[k]?.asText()?.takeIf { it.isNotEmpty() }
    fun num(k: String): Double = when (val v = map[k]) {
        is Value.Number -> v.value
        null -> throw OperationException("Missing number '$k'")
        else -> v.asText().trim().replace(',', '.').toDoubleOrNull() ?: throw OperationException("'$k' must be a number")
    }
    fun numOr(k: String, d: Double) = if (map[k] == null || text(k).isBlank()) d else num(k)
    fun int(k: String) = num(k).toInt()
    fun intOr(k: String, d: Int) = numOr(k, d.toDouble()).toInt()
    fun bool(k: String): Boolean = when (val v = map[k]) {
        is Value.Bool -> v.value
        null -> false
        else -> v.asText().lowercase() in setOf("true", "1", "yes", "on")
    }
    fun files(k: String): List<Uri> = when (val v = map[k]) {
        is Value.Files -> v.uris
        null -> emptyList()
        else -> v.asText().lines().filter { it.isNotBlank() }.map { Uri.parse(it.trim()) }
    }
    fun file(k: String): Uri = files(k).firstOrNull() ?: throw OperationException("No file selected for '$k'")
}

interface Operation {
    val id: String
    val title: String
    val description: String
    val category: String
    val inputs: List<ParamSpec>
    val outputs: List<OutputSpec>
    val capabilities: Set<Capability>
    /** Writes outside the app sandbox, overwrites or uploads — the runtime asks the user first. */
    val requiresConfirmation: Boolean
    val support: SupportLevel
    val supportNote: String?
    /** Long-running operations are offered "Run in background" (WorkManager). */
    val heavy: Boolean
    suspend fun execute(ctx: OpContext, args: Args): Map<String, Value>
}

/** Concise definition helper used by all op catalogues. */
fun op(
    id: String,
    title: String,
    category: String,
    description: String,
    inputs: List<ParamSpec>,
    outputs: List<OutputSpec>,
    capabilities: Set<Capability> = emptySet(),
    requiresConfirmation: Boolean = false,
    support: SupportLevel = SupportLevel.SUPPORTED,
    supportNote: String? = null,
    heavy: Boolean = false,
    block: suspend OpContext.(Args) -> Map<String, Value>,
): Operation = object : Operation {
    override val id = id
    override val title = title
    override val description = description
    override val category = category
    override val inputs = inputs
    override val outputs = outputs
    override val capabilities = capabilities
    override val requiresConfirmation = requiresConfirmation
    override val support = support
    override val supportNote = supportNote
    override val heavy = heavy
    override suspend fun execute(ctx: OpContext, args: Args) = ctx.block(args)
}

// Short constructors for specs
fun pText(n: String, label: String = n, required: Boolean = true, default: String? = null) = ParamSpec(n, ParamType.TEXT, label, required, default)
fun pNum(n: String, label: String = n, required: Boolean = true, default: String? = null, min: Double? = null, max: Double? = null) = ParamSpec(n, ParamType.NUMBER, label, required, default, min = min, max = max)
fun pBool(n: String, label: String = n, default: String = "false") = ParamSpec(n, ParamType.BOOL, label, false, default)
fun pChoice(n: String, choices: List<String>, label: String = n, default: String? = choices.firstOrNull()) = ParamSpec(n, ParamType.CHOICE, label, true, default, choices)
fun pDate(n: String, label: String = n, required: Boolean = true) = ParamSpec(n, ParamType.DATE, label, required)
fun pFile(n: String, label: String = n, accept: List<String> = emptyList()) = ParamSpec(n, ParamType.FILE, label, accept = accept)
fun pFiles(n: String, label: String = n, accept: List<String> = emptyList()) = ParamSpec(n, ParamType.FILES, label, accept = accept)
fun pImages(n: String, label: String = n) = ParamSpec(n, ParamType.IMAGES, label, accept = listOf("image/"))
fun oText(n: String = "result", label: String = "Result") = OutputSpec(n, OutputType.TEXT, label)
fun oNum(n: String = "result", label: String = "Result") = OutputSpec(n, OutputType.NUMBER, label)
fun oBool(n: String = "result", label: String = "Result") = OutputSpec(n, OutputType.BOOL, label)
fun oFiles(n: String = "files", label: String = "Files") = OutputSpec(n, OutputType.FILES, label)
fun oTable(n: String = "table", label: String = "Table") = OutputSpec(n, OutputType.TABLE, label)
fun oChart(n: String = "chart", label: String = "Chart") = OutputSpec(n, OutputType.CHART, label)
fun oImage(n: String = "image", label: String = "Image") = OutputSpec(n, OutputType.IMAGE, label)

fun txt(s: String) = Value.Text(s)
fun num(d: Double) = Value.Number(d)
