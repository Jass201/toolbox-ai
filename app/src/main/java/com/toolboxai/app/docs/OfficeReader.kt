package com.toolboxai.app.docs

import android.util.Xml
import com.toolboxai.app.engine.OperationException
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Reads OOXML (DOCX/XLSX/PPTX) and ODF (ODT/ODS/ODP) packages into the internal models.
 * Text, headings, lists, basic bold/italic/underline and tables are preserved. Images,
 * embedded objects, tracked changes, comments and exact layout are not.
 */
object OfficeReader {
    private const val MAX_TOTAL = 150L * 1024 * 1024
    private const val MAX_ENTRIES = 10_000

    /** Reads only the XML parts we need, with zip-bomb limits. */
    fun unzipXml(input: InputStream, wanted: (String) -> Boolean): Map<String, ByteArray> {
        val out = HashMap<String, ByteArray>()
        var total = 0L; var entries = 0
        ZipInputStream(input.buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (++entries > MAX_ENTRIES) throw OperationException("Archive has too many entries")
                if (e.isDirectory || !wanted(e.name)) continue
                val buf = java.io.ByteArrayOutputStream(); val b = ByteArray(16384)
                while (true) { val n = z.read(b); if (n < 0) break; total += n; if (total > MAX_TOTAL) throw OperationException("Document expands beyond the safety limit"); buf.write(b, 0, n) }
                out[e.name] = buf.toByteArray()
            }
        }
        return out
    }

    private fun parser(bytes: ByteArray): XmlPullParser = Xml.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        setInput(bytes.inputStream(), "UTF-8")
    }

    private fun XmlPullParser.attr(name: String): String? = getAttributeValue(null, name)

    // ---------------- DOCX ----------------
    fun readDocx(input: InputStream, title: String): RichDocument {
        val parts = unzipXml(input) { it == "word/document.xml" || it == "word/_rels/document.xml.rels" || it == "word/numbering.xml" }
        val doc = parts["word/document.xml"] ?: throw OperationException("Not a Word document (word/document.xml missing)")
        val rels = parts["word/_rels/document.xml.rels"]?.let { relMap(it) } ?: emptyMap()
        val blocks = mutableListOf<Block>()
        val p = parser(doc)
        var runs = mutableListOf<Run>(); var style: String? = null; var numbered = false; var align = Align.START
        var b = false; var i = false; var u = false; var link: String? = null
        var inTable = 0; var rows = mutableListOf<List<String>>(); var row = mutableListOf<String>(); var cell = StringBuilder()
        var inRPr = false
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "w:tbl" -> { inTable++; if (inTable == 1) rows = mutableListOf() }
                    "w:tr" -> if (inTable == 1) row = mutableListOf()
                    "w:tc" -> if (inTable == 1) cell = StringBuilder()
                    "w:p" -> { runs = mutableListOf(); style = null; numbered = false; align = Align.START }
                    "w:pStyle" -> style = p.attr("w:val")
                    "w:numPr" -> numbered = true
                    "w:jc" -> align = when (p.attr("w:val")) { "center" -> Align.CENTER; "right", "end" -> Align.END; "both", "distribute" -> Align.JUSTIFY; else -> Align.START }
                    "w:r" -> { b = false; i = false; u = false }
                    "w:rPr" -> inRPr = true
                    "w:b" -> if (inRPr) b = p.attr("w:val")?.let { it != "0" && it != "false" } ?: true
                    "w:i" -> if (inRPr) i = p.attr("w:val")?.let { it != "0" && it != "false" } ?: true
                    "w:u" -> if (inRPr) u = p.attr("w:val") != "none"
                    "w:hyperlink" -> link = p.attr("r:id")?.let { rels[it] } ?: p.attr("w:anchor")?.let { "#$it" }
                    "w:t" -> { val t = p.nextText(); if (inTable > 0) cell.append(t) else runs += Run(t, b, i, u, link) }
                    "w:tab" -> if (inTable > 0) cell.append('\t') else runs += Run("\t", b, i, u, link)
                    "w:br" -> if (p.attr("w:type") == "page" && inTable == 0) { flushPara(blocks, runs, style, numbered, align); runs = mutableListOf(); blocks += Block(type = BlockType.PAGE_BREAK) }
                              else if (inTable > 0) cell.append('\n') else runs += Run("\n", b, i, u, link)
                    "w:drawing", "w:pict" -> if (inTable == 0) runs += Run("[image]", italic = true)
                }
                XmlPullParser.END_TAG -> when (p.name) {
                    "w:rPr" -> inRPr = false
                    "w:hyperlink" -> link = null
                    "w:p" -> if (inTable > 0) { if (cell.isNotEmpty()) cell.append('\n') } else flushPara(blocks, runs, style, numbered, align)
                    "w:tc" -> if (inTable == 1) row += cell.toString().trimEnd('\n')
                    "w:tr" -> if (inTable == 1) rows += row
                    "w:tbl" -> { if (inTable == 1) blocks += Block(type = BlockType.TABLE, runs = emptyList(), rows = rows.toList()); inTable-- }
                }
            }
        }
        return RichDocument(title = title, blocks = blocks.ifEmpty { listOf(Block()) })
    }

    private fun flushPara(blocks: MutableList<Block>, runs: List<Run>, style: String?, numbered: Boolean, align: Align) {
        val s = style?.lowercase() ?: ""
        val type = when {
            s == "title" || s.endsWith("heading1") || s == "heading1" || s == "1" -> BlockType.H1
            s.endsWith("heading2") || s == "subtitle" || s == "2" -> BlockType.H2
            s.matches(Regex(".*heading[3-9]")) -> BlockType.H3
            s.contains("quote") -> BlockType.QUOTE
            s.contains("code") -> BlockType.CODE
            numbered && s.contains("number") -> BlockType.NUMBERED
            numbered || s.contains("list") -> BlockType.BULLET
            else -> BlockType.PARAGRAPH
        }
        blocks += Block(type = type, runs = mergeRuns(runs).ifEmpty { listOf(Run("")) }, align = align)
    }

    private fun mergeRuns(runs: List<Run>): List<Run> {
        val out = mutableListOf<Run>()
        for (r in runs) {
            val last = out.lastOrNull()
            if (last != null && last.bold == r.bold && last.italic == r.italic && last.underline == r.underline && last.link == r.link) out[out.size - 1] = last.copy(text = last.text + r.text)
            else out += r
        }
        return out
    }

    private fun relMap(bytes: ByteArray): Map<String, String> {
        val m = HashMap<String, String>(); val p = parser(bytes)
        while (p.next() != XmlPullParser.END_DOCUMENT) if (p.eventType == XmlPullParser.START_TAG && p.name == "Relationship") {
            val id = p.attr("Id"); val t = p.attr("Target"); if (id != null && t != null) m[id] = t
        }
        return m
    }

    // ---------------- XLSX ----------------
    fun readXlsx(input: InputStream, title: String): Workbook {
        val parts = unzipXml(input) { it == "xl/workbook.xml" || it == "xl/sharedStrings.xml" || it == "xl/_rels/workbook.xml.rels" || it.startsWith("xl/worksheets/sheet") }
        val wb = parts["xl/workbook.xml"] ?: throw OperationException("Not an Excel workbook")
        val shared = mutableListOf<String>()
        parts["xl/sharedStrings.xml"]?.let { b ->
            val p = parser(b); var cur: StringBuilder? = null
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name == "si") cur = StringBuilder()
                else if (p.eventType == XmlPullParser.START_TAG && p.name == "t") cur?.append(p.nextText())
                else if (p.eventType == XmlPullParser.END_TAG && p.name == "si") { shared += cur.toString(); cur = null }
            }
        }
        val rels = parts["xl/_rels/workbook.xml.rels"]?.let { relMap(it) } ?: emptyMap()
        val sheetsMeta = mutableListOf<Pair<String, String>>() // name -> path
        val p = parser(wb)
        while (p.next() != XmlPullParser.END_DOCUMENT) if (p.eventType == XmlPullParser.START_TAG && p.name == "sheet") {
            val name = p.attr("name") ?: "Sheet"
            val target = p.attr("r:id")?.let { rels[it] } ?: "worksheets/sheet${sheetsMeta.size + 1}.xml"
            sheetsMeta += name to ("xl/" + target.removePrefix("/xl/").removePrefix("/"))
        }
        val sheets = sheetsMeta.map { (name, path) ->
            val bytes = parts[path] ?: return@map Sheet(name)
            val cells = LinkedHashMap<String, String>(); val bold = HashSet<String>()
            val sp = parser(bytes); var ref = ""; var type: String? = null; var v: String? = null; var f: String? = null; var inline = StringBuilder()
            while (sp.next() != XmlPullParser.END_DOCUMENT) {
                when (sp.eventType) {
                    XmlPullParser.START_TAG -> when (sp.name) {
                        "c" -> { ref = sp.attr("r") ?: ""; type = sp.attr("t"); v = null; f = null; inline = StringBuilder() }
                        "v" -> v = sp.nextText()
                        "f" -> f = sp.nextText()
                        "t" -> inline.append(sp.nextText())
                    }
                    XmlPullParser.END_TAG -> if (sp.name == "c" && ref.isNotEmpty()) {
                        val value = when {
                            !f.isNullOrEmpty() -> "=" + f
                            type == "s" -> v?.toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
                            type == "inlineStr" -> inline.toString()
                            type == "b" -> if (v == "1") "TRUE" else "FALSE"
                            else -> v ?: ""
                        }
                        if (value.isNotEmpty()) cells[ref] = value
                    }
                }
            }
            Sheet(name, cells, bold)
        }
        return Workbook(title, sheets.ifEmpty { listOf(Sheet()) })
    }

    // ---------------- PPTX ----------------
    fun readPptx(input: InputStream, title: String): Presentation {
        val parts = unzipXml(input) { it.matches(Regex("ppt/slides/slide\\d+\\.xml")) }
        if (parts.isEmpty()) throw OperationException("No slides found")
        val slides = parts.entries.sortedBy { it.key.filter(Char::isDigit).toInt() }.map { (_, bytes) ->
            val paras = mutableListOf<String>(); val p = parser(bytes); var cur = StringBuilder(); var isTitle = false; var titleText = ""
            var inSp = false; var spIsTitle = false; val spParas = mutableListOf<String>()
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.name) {
                        "p:sp" -> { inSp = true; spIsTitle = false; spParas.clear() }
                        "p:ph" -> { val t = p.attr("type"); if (t == "title" || t == "ctrTitle") spIsTitle = true }
                        "a:p" -> cur = StringBuilder()
                        "a:t" -> cur.append(p.nextText())
                    }
                    XmlPullParser.END_TAG -> when (p.name) {
                        "a:p" -> if (cur.isNotBlank()) (if (inSp) spParas else paras) += cur.toString()
                        "p:sp" -> { inSp = false; if (spIsTitle && titleText.isEmpty()) { titleText = spParas.joinToString(" "); isTitle = true } else paras += spParas }
                    }
                }
            }
            Slide(layout = SlideLayout.TITLE_BODY, title = titleText.ifEmpty { paras.firstOrNull() ?: "" },
                body = (if (isTitle) paras else paras.drop(1)).joinToString("\n"))
        }
        return Presentation(title, slides)
    }

    // ---------------- ODF ----------------
    fun readOdt(input: InputStream, title: String): RichDocument {
        val content = unzipXml(input) { it == "content.xml" }["content.xml"] ?: throw OperationException("Not an OpenDocument file")
        val blocks = mutableListOf<Block>(); val p = parser(content)
        var sb = StringBuilder(); var level = 0; var inList = 0; var inTable = 0
        var rows = mutableListOf<List<String>>(); var row = mutableListOf<String>(); var cell = StringBuilder()
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "text:h" -> { sb = StringBuilder(); level = p.attr("text:outline-level")?.toIntOrNull() ?: 1 }
                    "text:p" -> { sb = StringBuilder(); level = 0 }
                    "text:list" -> inList++
                    "table:table" -> { inTable++; rows = mutableListOf() }
                    "table:table-row" -> row = mutableListOf()
                    "table:table-cell" -> cell = StringBuilder()
                    "text:tab" -> sb.append('\t')
                    "text:line-break" -> sb.append('\n')
                    "text:s" -> sb.append(" ".repeat(p.attr("text:c")?.toIntOrNull() ?: 1))
                }
                XmlPullParser.TEXT -> sb.append(p.text)
                XmlPullParser.END_TAG -> when (p.name) {
                    "text:h", "text:p" -> if (inTable > 0) { if (cell.isNotEmpty()) cell.append('\n'); cell.append(sb) } else {
                        val type = when { p.name == "text:h" && level <= 1 -> BlockType.H1; p.name == "text:h" && level == 2 -> BlockType.H2; p.name == "text:h" -> BlockType.H3; inList > 0 -> BlockType.BULLET; else -> BlockType.PARAGRAPH }
                        blocks += Block(type = type, runs = listOf(Run(sb.toString())))
                    }
                    "text:list" -> inList--
                    "table:table-cell" -> row += cell.toString()
                    "table:table-row" -> rows += row
                    "table:table" -> { inTable--; blocks += Block(type = BlockType.TABLE, runs = emptyList(), rows = rows.toList()) }
                }
            }
        }
        return RichDocument(title, blocks.ifEmpty { listOf(Block()) })
    }

    fun readOds(input: InputStream, title: String): Workbook {
        val content = unzipXml(input) { it == "content.xml" }["content.xml"] ?: throw OperationException("Not an OpenDocument spreadsheet")
        val sheets = mutableListOf<Sheet>(); val p = parser(content)
        var name = ""; var cells = LinkedHashMap<String, String>(); var r = -1; var c = 0; var rowRepeat = 1
        var cellText = StringBuilder(); var repeat = 1; var formula: String? = null; var value: String? = null
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "table:table" -> { name = p.attr("table:name") ?: "Sheet${sheets.size + 1}"; cells = LinkedHashMap(); r = -1 }
                    "table:table-row" -> { r++; c = 0; rowRepeat = p.attr("table:number-rows-repeated")?.toIntOrNull() ?: 1 }
                    "table:table-cell", "table:covered-table-cell" -> {
                        cellText = StringBuilder(); repeat = (p.attr("table:number-columns-repeated")?.toIntOrNull() ?: 1).coerceAtMost(1024)
                        formula = p.attr("table:formula")?.substringAfter(":")?.let { f -> "=" + f.removePrefix("=").replace(Regex("\\[\\.([A-Z]+\\d+)(?::\\.([A-Z]+\\d+))?]")) { m -> if (m.groupValues[2].isNotEmpty()) "${m.groupValues[1]}:${m.groupValues[2]}" else m.groupValues[1] }.replace(';', ',') }
                        value = p.attr("office:value")
                    }
                    "text:p" -> if (cellText.isNotEmpty()) cellText.append('\n')
                }
                XmlPullParser.TEXT -> cellText.append(p.text)
                XmlPullParser.END_TAG -> when (p.name) {
                    "table:table-cell", "table:covered-table-cell" -> {
                        val v = formula ?: value ?: cellText.toString()
                        if (v.isNotEmpty() && r < 100_000) repeat(repeat) { k -> cells[CellRef.of(c + k, r)] = v }
                        c += repeat
                    }
                    "table:table-row" -> if (rowRepeat > 1 && rowRepeat < 1000) r += rowRepeat - 1
                    "table:table" -> sheets += Sheet(name, cells)
                }
            }
        }
        return Workbook(title, sheets.ifEmpty { listOf(Sheet()) })
    }

    fun readOdp(input: InputStream, title: String): Presentation {
        val content = unzipXml(input) { it == "content.xml" }["content.xml"] ?: throw OperationException("Not an OpenDocument presentation")
        val slides = mutableListOf<Slide>(); val p = parser(content)
        var paras = mutableListOf<String>(); var sb = StringBuilder()
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.name) { "draw:page" -> paras = mutableListOf(); "text:p" -> sb = StringBuilder() }
                XmlPullParser.TEXT -> sb.append(p.text)
                XmlPullParser.END_TAG -> when (p.name) {
                    "text:p" -> if (sb.isNotBlank()) paras += sb.toString()
                    "draw:page" -> slides += Slide(title = paras.firstOrNull() ?: "", body = paras.drop(1).joinToString("\n"))
                }
            }
        }
        return Presentation(title, slides.ifEmpty { listOf(Slide()) })
    }

    // ---------------- RTF (basic) ----------------
    fun readRtf(text: String, title: String): RichDocument {
        if (!text.trimStart().startsWith("{\\rtf")) throw OperationException("Not an RTF file")
        val sb = StringBuilder(); var i = 0; var depth = 0; var skipDepth = -1
        while (i < text.length) {
            val ch = text[i]
            when {
                ch == '{' -> { depth++; i++ }
                ch == '}' -> { if (depth == skipDepth) skipDepth = -1; depth--; i++ }
                ch == '\\' -> {
                    i++
                    if (i < text.length && text[i] in "\\{}") { if (skipDepth < 0) sb.append(text[i]); i++; continue }
                    if (i < text.length && text[i] == '\'') { if (skipDepth < 0) text.substring(i + 1, (i + 3).coerceAtMost(text.length)).toIntOrNull(16)?.let { sb.append(it.toChar()) }; i += 3; continue }
                    if (i < text.length && text[i] == '*') { skipDepth = depth; i++; continue }
                    val start = i
                    while (i < text.length && text[i].isLetter()) i++
                    val word = text.substring(start, i)
                    val numStart = i
                    while (i < text.length && (text[i].isDigit() || text[i] == '-')) i++
                    val param = text.substring(numStart, i).toIntOrNull()
                    if (i < text.length && text[i] == ' ') i++
                    if (word in setOf("fonttbl", "colortbl", "stylesheet", "info", "pict", "header", "footer")) skipDepth = depth
                    if (skipDepth < 0) when (word) { "par", "line" -> sb.append('\n'); "tab" -> sb.append('\t'); "u" -> param?.let { sb.append((if (it < 0) it + 65536 else it).toChar()); if (i < text.length && text[i] == '?') i++ } }
                }
                ch == '\r' || ch == '\n' -> i++
                else -> { if (skipDepth < 0) sb.append(ch); i++ }
            }
        }
        return RichDocument(title, sb.toString().split('\n').map { Block(runs = listOf(Run(it))) })
    }

    fun plainText(doc: RichDocument): String = doc.blocks.joinToString("\n") { b ->
        when (b.type) {
            BlockType.TABLE -> b.rows.joinToString("\n") { it.joinToString("\t") }
            BlockType.BULLET -> "• " + b.text
            BlockType.PAGE_BREAK -> "\u000C"
            BlockType.IMAGE -> "[image]"
            else -> b.text
        }
    }
}
