package com.toolboxai.app.engine.ops

import android.net.Uri
import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.engine.OperationException
import com.toolboxai.app.engine.SupportLevel
import com.toolboxai.app.engine.Value
import com.toolboxai.app.engine.num
import com.toolboxai.app.engine.oFiles
import com.toolboxai.app.engine.oNum
import com.toolboxai.app.engine.oTable
import com.toolboxai.app.engine.op
import com.toolboxai.app.engine.pBool
import com.toolboxai.app.engine.pFile
import com.toolboxai.app.engine.pFiles
import com.toolboxai.app.engine.pText
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Zip-slip / zip-bomb protection. Pure functions, unit tested. */
object ArchiveSafety {
    const val MAX_ENTRIES = 5_000
    const val MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024
    const val MAX_RATIO = 200 // uncompressed : compressed

    /** Returns a normalised relative path, or null if the entry name is unsafe. */
    fun safeRelativePath(name: String): String? {
        if (name.isEmpty() || name.contains('\u0000')) return null
        val n = name.replace('\\', '/')
        if (n.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(n)) return null
        val parts = n.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        return parts.joinToString("/")
    }

    /** Verifies the resolved file stays inside [root] (defence in depth against symlinks/canonicalisation tricks). */
    fun resolveInside(root: File, rel: String): File {
        val f = File(root, rel)
        if (!f.canonicalPath.startsWith(root.canonicalPath + File.separator)) throw OperationException("Blocked unsafe path: $rel")
        return f
    }
}

private data class Entry(val name: String, val size: Long, val isDir: Boolean)

/** Minimal ustar/GNU tar reader (regular files and directories). */
private class TarReader(private val input: InputStream) {
    private val header = ByteArray(512)
    var current: Entry? = null; private var remaining = 0L; private var padding = 0L
    private var longName: String? = null

    fun next(): Entry? {
        skip(remaining + padding); remaining = 0; padding = 0
        while (true) {
            if (!readFully(header)) return null
            if (header.all { it == 0.toByte() }) return null
            val name = longName ?: (str(345, 155).let { p -> if (p.isNotEmpty()) "$p/" else "" } + str(0, 100))
            longName = null
            val size = str(124, 12).trim().ifEmpty { "0" }.toLong(8)
            val type = header[156].toInt().toChar()
            val pad = (512 - size % 512) % 512
            if (type == 'L') { val b = ByteArray(size.toInt()); readFully(b); skip(pad); longName = String(b).trimEnd('\u0000'); continue }
            if (type !in setOf('0', '\u0000', '5')) { skip(size + pad); continue } // skip links, devices, pax headers
            remaining = size; padding = pad
            return Entry(name, size, type == '5').also { current = it }
        }
    }

    fun copyEntry(out: java.io.OutputStream) {
        val b = ByteArray(65536)
        while (remaining > 0) { val n = input.read(b, 0, minOf(b.size.toLong(), remaining).toInt()); if (n < 0) throw OperationException("Truncated tar"); out.write(b, 0, n); remaining -= n }
    }

    private fun str(off: Int, len: Int) = String(header, off, len, Charsets.UTF_8).substringBefore('\u0000')
    private fun readFully(b: ByteArray): Boolean { var o = 0; while (o < b.size) { val n = input.read(b, o, b.size - o); if (n < 0) return false; o += n }; return true }
    private fun skip(n: Long) { var left = n; while (left > 0) { val s = input.skip(left); if (s <= 0) { if (input.read() < 0) return; left-- } else left -= s } }
}

object ArchiveOps {
    private fun kind(name: String) = when {
        name.endsWith(".zip", true) || name.endsWith(".jar", true) || name.endsWith(".apk", true) -> "zip"
        name.endsWith(".tar.gz", true) || name.endsWith(".tgz", true) -> "tgz"
        name.endsWith(".tar", true) -> "tar"
        name.endsWith(".gz", true) -> "gz"
        name.endsWith(".7z", true) -> throw OperationException("7z archives are not supported yet (no maintained, licence-compatible Android decoder is bundled).")
        name.endsWith(".rar", true) -> throw OperationException("RAR archives are not supported.")
        else -> throw OperationException("Unsupported archive type")
    }

    val all = listOf(
        op("archive.list", "List archive", "Utilities", "Show the contents of ZIP, TAR, TAR.GZ archives",
            listOf(pFile("file", "Archive")), listOf(oNum("count", "Entries"), oTable()), setOf(Capability.READ_FILES),
            support = SupportLevel.PARTIAL, supportNote = "ZIP, TAR, TGZ and GZ. 7z is not supported yet.") { a ->
            require(Capability.READ_FILES)
            val u = a.file("file"); val name = FileIO.info(app, u).name; val rows = mutableListOf<List<String>>()
            when (kind(name)) {
                "zip" -> ZipInputStream(FileIO.open(app, u).buffered()).use { z -> while (true) { val e = z.nextEntry ?: break; if (rows.size >= ArchiveSafety.MAX_ENTRIES) break
                    rows += listOf(e.name, if (e.isDirectory) "folder" else if (e.size >= 0) "${e.size / 1024} KB" else "?", if (ArchiveSafety.safeRelativePath(e.name) == null) "⚠ unsafe path" else "") } }
                "tar", "tgz" -> (if (kind(name) == "tgz") GZIPInputStream(FileIO.open(app, u).buffered()) else FileIO.open(app, u).buffered()).use { s ->
                    val t = TarReader(s); while (true) { val e = t.next() ?: break; if (rows.size >= ArchiveSafety.MAX_ENTRIES) break
                        rows += listOf(e.name, if (e.isDir) "folder" else "${e.size / 1024} KB", if (ArchiveSafety.safeRelativePath(e.name) == null) "⚠ unsafe path" else "") } }
                "gz" -> rows += listOf(name.removeSuffix(".gz").removeSuffix(".GZ"), "compressed file", "")
            }
            mapOf("count" to num(rows.size.toDouble()), "table" to Value.Table(listOf("Name", "Size", "Note"), rows))
        },
        op("archive.extract", "Extract archive", "Utilities", "Safely extract ZIP, TAR, TAR.GZ or GZ (blocks path traversal and zip bombs)",
            listOf(pFile("file", "Archive")), listOf(oFiles(), oNum("count", "Files extracted")), setOf(Capability.READ_FILES), heavy = true) { a ->
            require(Capability.READ_FILES)
            val u = a.file("file"); val info = FileIO.info(app, u)
            val root = File(outputs.dir, FileIO.baseName(info.name.removeSuffix(".tar.gz").removeSuffix(".tgz"))).apply { mkdirs() }
            val extracted = mutableListOf<Uri>(); var total = 0L; var entries = 0
            fun writeEntry(rawName: String, copy: (java.io.OutputStream) -> Unit) {
                if (++entries > ArchiveSafety.MAX_ENTRIES) throw OperationException("Archive has more than ${ArchiveSafety.MAX_ENTRIES} entries")
                val rel = ArchiveSafety.safeRelativePath(rawName) ?: throw OperationException("Blocked unsafe entry: $rawName")
                val f = ArchiveSafety.resolveInside(root, rel); f.parentFile?.mkdirs()
                val counting = object : java.io.FilterOutputStream(f.outputStream().buffered()) {
                    override fun write(b: ByteArray, off: Int, len: Int) { total += len; check(); out.write(b, off, len) }
                    override fun write(b: Int) { total++; check(); out.write(b) }
                    private fun check() {
                        if (total > ArchiveSafety.MAX_TOTAL_BYTES) throw OperationException("Archive expands beyond 2 GB — stopped")
                        if (info.size > 0 && total / info.size > ArchiveSafety.MAX_RATIO && total > 100L * 1024 * 1024) throw OperationException("Suspicious compression ratio (possible zip bomb) — stopped")
                    }
                }
                counting.use(copy)
                extracted += outputs.uriOf(f)
            }
            try {
                when (kind(info.name)) {
                    "zip" -> ZipInputStream(FileIO.open(app, u).buffered()).use { z -> while (true) { val e = z.nextEntry ?: break; if (!e.isDirectory) writeEntry(e.name) { z.copyTo(it) } } }
                    "tar", "tgz" -> (if (kind(info.name) == "tgz") GZIPInputStream(FileIO.open(app, u).buffered()) else FileIO.open(app, u).buffered()).use { s ->
                        val t = TarReader(s); while (true) { val e = t.next() ?: break; if (!e.isDir) writeEntry(e.name) { t.copyEntry(it) } } }
                    "gz" -> GZIPInputStream(FileIO.open(app, u).buffered()).use { g -> writeEntry(info.name.dropLast(3)) { g.copyTo(it) } }
                }
            } catch (e: OperationException) { root.deleteRecursively(); throw e }
            mapOf("files" to Value.Files(extracted), "count" to num(extracted.size.toDouble()))
        },
        op("archive.create_zip", "Create ZIP", "Utilities", "Compress selected files into a ZIP archive",
            listOf(pFiles("files", "Files"), pText("name", "Archive name", default = "archive.zip")), listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true) { a ->
            require(Capability.READ_FILES)
            val files = a.files("files"); if (files.isEmpty()) throw OperationException("Select files")
            val used = HashSet<String>()
            val uri = outputs.write(a.text("name").ifBlank { "archive" }.let { if (it.endsWith(".zip")) it else "$it.zip" }) { os ->
                ZipOutputStream(os).use { z ->
                    files.forEachIndexed { i, u ->
                        var n = FileIO.info(app, u).name; var k = 1
                        while (!used.add(n)) n = "${FileIO.baseName(n)} (${k++}).${FileIO.extension(n)}"
                        z.putNextEntry(ZipEntry(n)); FileIO.open(app, u).use { it.copyTo(z) }; z.closeEntry()
                        progress((i + 1f) / files.size)
                    }
                }
            }
            mapOf("files" to Value.Files(listOf(uri)))
        },
        op("files.save_to_folder", "Save to folder", "Utilities", "Copy result files into your default output folder (set in Settings → General)",
            listOf(pFiles("files", "Files"), pBool("overwrite", "Overwrite files with the same name")), listOf(oFiles()),
            setOf(Capability.WRITE_FILES), requiresConfirmation = true) { a ->
            require(Capability.WRITE_FILES)
            val folder = defaultFolder ?: throw OperationException("Choose a default output folder in Settings → General first")
            val out = a.files("files").mapIndexed { i, u -> FileIO.copyToTree(app, u, folder, a.bool("overwrite")).also { progress((i + 1f) / a.files("files").size) } }
            mapOf("files" to Value.Files(out))
        },
    )
}
