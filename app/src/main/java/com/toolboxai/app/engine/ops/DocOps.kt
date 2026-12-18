package com.toolboxai.app.engine.ops

import android.content.Context
import android.net.Uri
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.toolboxai.app.docs.Block
import com.toolboxai.app.docs.BlockType
import com.toolboxai.app.docs.Csv
import com.toolboxai.app.docs.OfficeReader
import com.toolboxai.app.docs.OfficeWriter
import com.toolboxai.app.docs.Presentation
import com.toolboxai.app.docs.RichDocument
import com.toolboxai.app.docs.Run
import com.toolboxai.app.docs.Workbook
import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.engine.OpContext
import com.toolboxai.app.engine.OperationException
import com.toolboxai.app.engine.SupportLevel
import com.toolboxai.app.engine.Value
import com.toolboxai.app.engine.oFiles
import com.toolboxai.app.engine.oTable
import com.toolboxai.app.engine.oText
import com.toolboxai.app.engine.op
import com.toolboxai.app.engine.pChoice
import com.toolboxai.app.engine.pFile
import com.toolboxai.app.engine.pFiles
import com.toolboxai.app.engine.pText
import com.toolboxai.app.engine.txt

/** Loads any supported document into the internal models. Shared by viewers, editors and converters. */
object DocLoader {
    fun document(ctx: Context, uri: Uri, maxBytes: Long = 200L * 1024 * 1024): RichDocument {
        val info = FileIO.info(ctx, uri)
        if (info.size > maxBytes) throw OperationException("${info.name} is larger than the size limit")
        val title = FileIO.baseName(info.name)
        return when (FileIO.extension(info.name)) {
            "docx" -> FileIO.open(ctx, uri).use { OfficeReader.readDocx(it, title) }
            "odt" -> FileIO.open(ctx, uri).use { OfficeReader.readOdt(it, title) }
            "rtf" -> OfficeReader.readRtf(FileIO.readText(ctx, uri), title)
            "txt", "md", "markdown", "text", "log" -> RichDocument(title, FileIO.readText(ctx, uri).split('\n').map { Block(runs = listOf(Run(it.trimEnd('\r')))) })
            "pdf" -> FileIO.open(ctx, uri).use { s ->
                com.tom_roush.pdfbox.pdmodel.PDDocument.load(s).use { d ->
                    val paras = PDFTextStripper().apply { sortByPosition = true; paragraphStart = "\u0001" }.getText(d)
                    RichDocument(title, paras.split('\u0001').map { it.replace('\n', ' ').trim() }.filter { it.isNotEmpty() }.map { Block(runs = listOf(Run(it))) })
                }
            }
            "doc" -> throw OperationException("Legacy .doc (Word 97-2003) files are not supported yet. Open it in another app and save as .docx.")
            else -> throw OperationException("${info.name} is not a supported document type")
        }
    }

    fun workbook(ctx: Context, uri: Uri): Workbook {
        val info = FileIO.info(ctx, uri); val title = FileIO.baseName(info.name)
        return when (FileIO.extension(info.name)) {
            "xlsx", "xlsm" -> FileIO.open(ctx, uri).use { OfficeReader.readXlsx(it, title) }
            "ods" -> FileIO.open(ctx, uri).use { OfficeReader.readOds(it, title) }
            "csv", "tsv", "txt" -> Workbook(title, listOf(Csv.toSheet(Csv.parse(FileIO.readText(ctx, uri)))))
            "xls" -> throw OperationException("Legacy .xls (Excel 97-2003) files are not supported yet. Save as .xlsx first.")
            else -> throw OperationException("${info.name} is not a supported spreadsheet type")
        }
    }

    fun presentation(ctx: Context, uri: Uri): Presentation {
        val info = FileIO.info(ctx, uri); val title = FileIO.baseName(info.name)
        return when (FileIO.extension(info.name)) {
            "pptx" -> FileIO.open(ctx, uri).use { OfficeReader.readPptx(it, title) }
            "odp" -> FileIO.open(ctx, uri).use { OfficeReader.readOdp(it, title) }
            "ppt" -> throw OperationException("Legacy .ppt files are not supported yet. Save as .pptx first.")
            else -> throw OperationException("${info.name} is not a supported presentation type")
        }
    }
}

private suspend fun OpContext.batch(files: List<Uri>, block: suspend (Uri, String) -> Uri): Value.Files {
    require(Capability.READ_FILES)
    if (files.isEmpty()) throw OperationException("Select at least one file")
    if (files.size > limits.maxFiles) throw OperationException("At most ${limits.maxFiles} files per run")
    return Value.Files(files.mapIndexed { i, u -> block(u, FileIO.baseName(FileIO.info(app, u).name)).also { progress((i + 1f) / files.size) } })
}

object DocOps {
    private const val LAYOUT_WARNING = "Layout, fonts, images and embedded objects may change."

    val all = listOf(
        op("doc.to_pdf", "Document to PDF", "Documents", "DOCX, ODT, RTF, TXT or Markdown to PDF. $LAYOUT_WARNING",
            listOf(pFiles("files", "Documents"), pChoice("pageSize", listOf("A4", "Letter", "A5"), "Page size")), listOf(oFiles()), setOf(Capability.READ_FILES),
            support = SupportLevel.PARTIAL, supportNote = "Text, headings, lists and tables are kept. Images and exact layout are not.", heavy = true) { a ->
            mapOf("files" to batch(a.files("files")) { u, base ->
                val d = DocLoader.document(app, u, limits.maxFileBytes).let { it.copy(page = it.page.copy(size = a.text("pageSize"))) }
                outputs.write("$base.pdf") { OfficeWriter.writeDocumentPdf(app, d, it) }
            })
        },
        op("doc.to_txt", "Document to text", "Documents", "Extract plain text from DOCX, ODT, RTF or PDF",
            listOf(pFiles("files", "Documents")), listOf(oFiles(), oText("text", "Text")), setOf(Capability.READ_FILES)) { a ->
            var last = ""
            val files = batch(a.files("files")) { u, base -> val t = OfficeReader.plainText(DocLoader.document(app, u, limits.maxFileBytes)); last = t; outputs.write("$base.txt") { it.write(t.toByteArray()) } }
            mapOf("files" to files, "text" to txt(last.take(200_000)))
        },
        op("doc.to_docx", "Convert to DOCX", "Documents", "PDF, ODT, RTF, TXT or Markdown to Word. From PDF only the text is recovered; $LAYOUT_WARNING",
            listOf(pFiles("files", "Documents")), listOf(oFiles()), setOf(Capability.READ_FILES),
            support = SupportLevel.PARTIAL, supportNote = "PDF → DOCX recovers paragraphs of text only.", heavy = true) { a ->
            mapOf("files" to batch(a.files("files")) { u, base ->
                var d = DocLoader.document(app, u, limits.maxFileBytes)
                if (FileIO.extension(FileIO.info(app, u).name) in setOf("md", "markdown")) d = markdownToDoc(d)
                outputs.write("$base.docx") { OfficeWriter.writeDocx(d, it) }
            })
        },
        op("doc.xlsx_to_csv", "Spreadsheet to CSV", "Documents", "XLSX/ODS sheets to CSV (formulas exported as their computed values)",
            listOf(pFiles("files", "Spreadsheets"), pChoice("delimiter", listOf("comma", "semicolon", "tab"), "Delimiter"), pChoice("sheets", listOf("first sheet", "all sheets"), "Sheets")),
            listOf(oFiles()), setOf(Capability.READ_FILES)) { a ->
            require(Capability.READ_FILES)
            val d = when (a.text("delimiter")) { "semicolon" -> ';'; "tab" -> '\t'; else -> ',' }
            val out = mutableListOf<Uri>()
            a.files("files").forEachIndexed { i, u ->
                val wb = DocLoader.workbook(app, u)
                val sheets = if (a.text("sheets") == "all sheets") wb.sheets else wb.sheets.take(1)
                sheets.forEach { s -> out += outputs.write("${wb.title}${if (sheets.size > 1) "_" + s.name else ""}.csv") { it.write(Csv.write(Csv.fromSheet(s), d).toByteArray()) } }
                progress((i + 1f) / a.files("files").size)
            }
            mapOf("files" to Value.Files(out))
        },
        op("doc.csv_to_xlsx", "CSV to XLSX", "Documents", "Convert CSV files to Excel workbooks",
            listOf(pFiles("files", "CSV files")), listOf(oFiles()), setOf(Capability.READ_FILES)) { a ->
            mapOf("files" to batch(a.files("files")) { u, base ->
                val wb = Workbook(base, listOf(Csv.toSheet(Csv.parse(FileIO.readText(app, u, limits.maxTextChars)), base.take(31))))
                outputs.write("$base.xlsx") { OfficeWriter.writeXlsx(wb, it) }
            })
        },
        op("doc.sheet_preview", "Read spreadsheet", "Documents", "Show the first sheet of a CSV/XLSX/ODS as a table",
            listOf(pFile("file", "Spreadsheet")), listOf(oTable()), setOf(Capability.READ_FILES)) { a ->
            require(Capability.READ_FILES)
            val rows = Csv.fromSheet(DocLoader.workbook(app, a.file("file")).sheets.first()).take(500)
            mapOf("table" to Value.Table(rows.firstOrNull() ?: emptyList(), rows.drop(1)))
        },
        op("doc.pptx_to_pdf", "Presentation to PDF", "Documents", "PPTX/ODP slide text to 16:9 PDF pages. $LAYOUT_WARNING",
            listOf(pFiles("files", "Presentations")), listOf(oFiles()), setOf(Capability.READ_FILES),
            support = SupportLevel.PARTIAL, supportNote = "Slide titles and text are rendered on a clean template; original design, images and animations are not.", heavy = true) { a ->
            mapOf("files" to batch(a.files("files")) { u, base -> val p = DocLoader.presentation(app, u); outputs.write("$base.pdf") { OfficeWriter.writePresentationPdf(app, p, it) } })
        },
        op("doc.text_to_file", "Save text as file", "Utilities", "Write text to a TXT, MD, JSON, CSV or HTML file",
            listOf(pText("text", "Text"), pText("name", "File name", default = "note.txt")), listOf(oFiles())) { a ->
            mapOf("files" to Value.Files(listOf(outputs.write(a.text("name").ifBlank { "note.txt" }) { it.write(a.text("text").toByteArray()) })))
        },
        op("doc.read_text", "Read text file", "Utilities", "Load the contents of a text file",
            listOf(pFile("file", "Text file")), listOf(oText("text", "Text")), setOf(Capability.READ_FILES)) { a ->
            require(Capability.READ_FILES); mapOf("text" to txt(FileIO.readText(app, a.file("file"), limits.maxTextChars)))
        },
    )

    /** Minimal Markdown → block mapping (headings, lists, quotes, code fences, **bold**, *italic*). */
    fun markdownToDoc(d: RichDocument): RichDocument {
        val out = mutableListOf<Block>(); var inCode = false; val code = StringBuilder()
        for (line in d.blocks.map { it.text }) {
            if (line.trimStart().startsWith("```")) { if (inCode) { out += Block(type = BlockType.CODE, runs = listOf(Run(code.toString().trimEnd()))); code.clear() }; inCode = !inCode; continue }
            if (inCode) { code.append(line).append('\n'); continue }
            val t = line.trim()
            out += when {
                t.startsWith("### ") -> Block(type = BlockType.H3, runs = inline(t.drop(4)))
                t.startsWith("## ") -> Block(type = BlockType.H2, runs = inline(t.drop(3)))
                t.startsWith("# ") -> Block(type = BlockType.H1, runs = inline(t.drop(2)))
                t.startsWith("- ") || t.startsWith("* ") -> Block(type = BlockType.BULLET, runs = inline(t.drop(2)))
                t.matches(Regex("^\\d+[.)] .*")) -> Block(type = BlockType.NUMBERED, runs = inline(t.substringAfter(' ')))
                t.startsWith("> ") -> Block(type = BlockType.QUOTE, runs = inline(t.drop(2)))
                t.isEmpty() -> continue
                else -> Block(runs = inline(t))
            }
        }
        return d.copy(blocks = out.ifEmpty { listOf(Block()) })
    }

    fun inline(s: String): List<Run> {
        val out = mutableListOf<Run>()
        Regex("(\\*\\*[^*]+\\*\\*|\\*[^*]+\\*|\\[[^]]+]\\([^)]+\\)|[^*\\[]+|[*\\[])").findAll(s).forEach { m ->
            val v = m.value
            out += when {
                v.startsWith("**") && v.endsWith("**") && v.length > 4 -> Run(v.substring(2, v.length - 2), bold = true)
                v.startsWith("*") && v.endsWith("*") && v.length > 2 -> Run(v.substring(1, v.length - 1), italic = true)
                v.startsWith("[") && v.contains("](") -> Run(v.substringAfter('[').substringBefore(']'), link = v.substringAfter("](").removeSuffix(")"))
                else -> Run(v)
            }
        }
        return out.ifEmpty { listOf(Run("")) }
    }
}
