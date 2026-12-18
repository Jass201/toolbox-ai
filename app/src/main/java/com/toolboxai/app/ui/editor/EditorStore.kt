package com.toolboxai.app.ui.editor

import android.content.Context
import android.net.Uri
import com.toolboxai.app.di.AppJson
import com.toolboxai.app.engine.FileIO
import kotlinx.serialization.KSerializer
import java.io.File

/**
 * Autosave + version history for the editors. Working copies live in app storage;
 * the user's original file is never touched unless they explicitly choose "Overwrite original".
 */
class EditorStore<T>(private val ctx: Context, private val kind: String, private val serializer: KSerializer<T>) {
    private val root = File(ctx.filesDir, "editor/$kind").apply { mkdirs() }

    fun idFor(source: Uri?): String = source?.toString()?.hashCode()?.toUInt()?.toString(16) ?: "new-${System.currentTimeMillis()}"

    fun load(id: String): T? = File(root, "$id.json").takeIf { it.exists() }?.let { runCatching { AppJson.decodeFromString(serializer, it.readText()) }.getOrNull() }

    fun save(id: String, value: T) {
        val f = File(root, "$id.json")
        val json = AppJson.encodeToString(serializer, value)
        if (f.exists() && f.readText() == json) return
        // keep a history snapshot at most every 2 minutes, last 20
        val hist = File(root, "$id.history").apply { mkdirs() }
        val last = hist.listFiles()?.maxByOrNull { it.lastModified() }
        if (f.exists() && (last == null || System.currentTimeMillis() - last.lastModified() > 120_000)) {
            f.copyTo(File(hist, "${System.currentTimeMillis()}.json"), overwrite = true)
            hist.listFiles()?.sortedByDescending { it.lastModified() }?.drop(20)?.forEach { it.delete() }
        }
        f.writeText(json)
    }

    fun history(id: String): List<Pair<Long, () -> T?>> = File(root, "$id.history").listFiles()?.sortedByDescending { it.name }?.map { file ->
        (file.nameWithoutExtension.toLongOrNull() ?: file.lastModified()) to { runCatching { AppJson.decodeFromString(serializer, file.readText()) }.getOrNull() }
    } ?: emptyList()

    fun outputFile(name: String): File = File(ctx.filesDir, "outputs/editor").apply { mkdirs() }.let { File(it, name) }
    fun share(f: File): Uri = FileIO.shareableUri(ctx, f)
}
