package com.toolboxai.app.engine

import com.toolboxai.app.engine.ops.ArchiveOps
import com.toolboxai.app.engine.ops.CalcOps
import com.toolboxai.app.engine.ops.DevOps
import com.toolboxai.app.engine.ops.DocOps
import com.toolboxai.app.engine.ops.ImageOps
import com.toolboxai.app.engine.ops.MediaOps
import com.toolboxai.app.engine.ops.PdfOps
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The only operations generated tools and workflows may call. AI output can reference these ids
 * but can never add code: every capability is implemented and reviewed here.
 */
@Singleton
class OperationRegistry @Inject constructor() {
    private val ops: Map<String, Operation> =
        (DevOps.all + CalcOps.all + ImageOps.all + PdfOps.all + DocOps.all + MediaOps.all + ArchiveOps.all)
            .also { list -> val dup = list.groupBy { it.id }.filterValues { it.size > 1 }.keys; require(dup.isEmpty()) { "Duplicate op ids: $dup" } }
            .associateBy { it.id }

    operator fun get(id: String): Operation? = ops[id]
    fun all(): Collection<Operation> = ops.values
    fun byCategory(): Map<String, List<Operation>> = ops.values.groupBy { it.category }.toSortedMap()

    /** Compact catalogue injected into the AI system prompt. */
    fun catalogue(): String = ops.values.filter { it.support != SupportLevel.UNSUPPORTED }.joinToString("\n") { o ->
        val ins = o.inputs.joinToString(", ") { p ->
            buildString {
                append(p.name).append(':').append(p.type.name.lowercase())
                if (p.choices.isNotEmpty()) append(p.choices.joinToString("|", "[", "]"))
                if (!p.required) append('?')
            }
        }
        val outs = o.outputs.joinToString(", ") { "${it.name}:${it.type.name.lowercase()}" }
        val caps = if (o.capabilities.isEmpty()) "" else " caps=" + o.capabilities.joinToString(",") { it.name }
        "- ${o.id} (${o.title}) in: $ins → out: $outs$caps${o.supportNote?.let { " note: $it" } ?: ""}"
    }
}
