package com.toolboxai.app.engine

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

data class FileInfo(val uri: Uri, val name: String, val size: Long, val mime: String?)

object FileIO {
    fun info(ctx: Context, uri: Uri): FileInfo {
        var name = uri.lastPathSegment ?: "file"
        var size = -1L
        if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
            runCatching {
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { c.getString(it)?.let { n -> name = n } }
                        c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                    }
                }
            }
        } else if (uri.scheme == ContentResolver.SCHEME_FILE) {
            File(uri.path!!).let { name = it.name; size = it.length() }
        }
        val mime = ctx.contentResolver.getType(uri) ?: mimeFromName(name)
        return FileInfo(uri, name, size, mime)
    }

    fun extension(name: String) = name.substringAfterLast('.', "").lowercase()
    fun baseName(name: String) = name.substringBeforeLast('.')

    fun mimeFromName(name: String): String? = when (val ext = extension(name)) {
        "md", "markdown" -> "text/markdown"
        "kt", "kts", "py", "ts", "tsx", "java", "gradle", "yml", "yaml", "toml", "ini", "log" -> "text/plain"
        "7z" -> "application/x-7z-compressed"
        "mkv" -> "video/x-matroska"
        "odt" -> "application/vnd.oasis.opendocument.text"
        "ods" -> "application/vnd.oasis.opendocument.spreadsheet"
        "odp" -> "application/vnd.oasis.opendocument.presentation"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    }

    fun open(ctx: Context, uri: Uri): InputStream =
        ctx.contentResolver.openInputStream(uri) ?: throw OperationException("Cannot open ${uri.lastPathSegment}")

    fun readText(ctx: Context, uri: Uri, maxChars: Int = 5_000_000): String =
        open(ctx, uri).bufferedReader().use { r ->
            val buf = CharArray(maxChars + 1)
            val n = r.read(buf).coerceAtLeast(0)
            if (n > maxChars) throw OperationException("File is too large to open as text")
            String(buf, 0, n)
        }

    fun readBytes(ctx: Context, uri: Uri, maxBytes: Long): ByteArray {
        val i = info(ctx, uri)
        if (i.size > maxBytes) throw OperationException("${i.name} exceeds the ${maxBytes / 1_048_576} MB limit")
        return open(ctx, uri).use { it.readBytes() }.also {
            if (it.size > maxBytes) throw OperationException("${i.name} exceeds the size limit")
        }
    }

    fun shareableUri(ctx: Context, file: File): Uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)

    /** Copy a document into a user-chosen tree; never overwrites unless [overwrite]. */
    fun copyToTree(ctx: Context, src: Uri, treeUri: Uri, overwrite: Boolean): Uri {
        val tree = DocumentFile.fromTreeUri(ctx, treeUri) ?: throw OperationException("Folder not accessible")
        val i = info(ctx, src)
        val existing = tree.findFile(i.name)
        val target = when {
            existing != null && overwrite -> existing
            existing != null -> tree.createFile(i.mime ?: "application/octet-stream", uniqueName(tree, i.name))
            else -> tree.createFile(i.mime ?: "application/octet-stream", i.name)
        } ?: throw OperationException("Could not create ${i.name}")
        open(ctx, src).use { input ->
            (ctx.contentResolver.openOutputStream(target.uri, "wt") ?: throw OperationException("Cannot write")).use { input.copyTo(it) }
        }
        return target.uri
    }

    fun uniqueName(tree: DocumentFile, name: String): String {
        val base = baseName(name); val ext = extension(name).let { if (it.isEmpty()) "" else ".$it" }
        var n = 1
        var candidate = name
        while (tree.findFile(candidate) != null) candidate = "$base (${n++})$ext"
        return candidate
    }
}

/**
 * Operations write results into the app's private outputs directory. Originals are never modified.
 * The user then chooses to open, share or save results elsewhere.
 */
class OutputStore(private val ctx: Context, jobId: String = UUID.randomUUID().toString()) {
    val dir: File = File(ctx.filesDir, "outputs/$jobId").apply { mkdirs() }

    fun file(name: String): File {
        val safe = name.replace(Regex("[\\\\/:*?\"<>|\\u0000]"), "_").take(120).ifBlank { "output" }
        var f = File(dir, safe)
        var n = 1
        while (f.exists()) f = File(dir, "${FileIO.baseName(safe)} ($n).${FileIO.extension(safe)}".removeSuffix(".")).also { n++ }
        return f
    }

    fun write(name: String, block: (OutputStream) -> Unit): Uri {
        val f = file(name)
        f.outputStream().use(block)
        return FileIO.shareableUri(ctx, f)
    }

    fun uriOf(f: File): Uri = FileIO.shareableUri(ctx, f)
}
