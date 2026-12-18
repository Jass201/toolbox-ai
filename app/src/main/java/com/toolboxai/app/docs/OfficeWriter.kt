package com.toolboxai.app.docs

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object Csv {
    fun parse(text: String, delimiter: Char = detect(text)): List<List<String>> {
        val rows = mutableListOf<List<String>>(); var row = mutableListOf<String>(); val f = StringBuilder()
        var q = false; var i = 0
        while (i < text.length) {
            val c = text[i]
            if (q) {
                if (c == '"') { if (i + 1 < text.length && text[i + 1] == '"') { f.append('"'); i++ } else q = false } else f.append(c)
            } else when (c) {
                '"' -> q = true
                delimiter -> { row += f.toString(); f.clear() }
                '\r' -> {}
                '\n' -> { row += f.toString(); f.clear(); rows += row; row = mutableListOf() }
                else -> f.append(c)
            }
            i++
        }
        if (f.isNotEmpty() || row.isNotEmpty()) { row += f.toString(); rows += row }
        return rows
    }

    fun detect(text: String): Char {
        val line = text.lineSequence().firstOrNull() ?: return ','
        return listOf(',', ';', '\t', '|').maxBy { d -> line.count { it == d } }
    }

    fun write(rows: List<List<String>>, delimiter: Char = ','): String = rows.joinToString("\r\n") { r ->
        r.joinToString(delimiter.toString()) { v -> if (v.any { it == delimiter || it == '"' || it == '\n' || it == '\r' }) "\"" + v.replace("\"", "\"\"") + "\"" else v }
    }

    fun toSheet(rows: List<List<String>>, name: String = "Sheet1"): Sheet {
        val cells = LinkedHashMap<String, String>()
        rows.forEachIndexed { r, row -> row.forEachIndexed { c, v -> if (v.isNotEmpty()) cells[CellRef.of(c, r)] = v } }
        return Sheet(name, cells)
    }

    /** Values (formulas evaluated) as a dense grid. */
    fun fromSheet(sheet: Sheet): List<List<String>> {
        if (sheet.cells.isEmpty()) return emptyList()
        val refs = sheet.cells.keys.mapNotNull { CellRef.parse(it) }
        val maxC = refs.maxOf { it.first }; val maxR = refs.maxOf { it.second }
        val eng = FormulaEngine(sheet)
        return (0..maxR).map { r -> (0..maxC).map { c -> eng.display(CellRef.of(c, r)) } }
    }
}

private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    .filter { it == '\t' || it == '\n' || it == '\r' || it.code >= 0x20 }

object OfficeWriter {
    private fun zip(out: OutputStream, files: Map<String, String>) {
        ZipOutputStream(out).use { z ->
            files.forEach { (name, content) -> z.putNextEntry(ZipEntry(name)); z.write(content.toByteArray(Charsets.UTF_8)); z.closeEntry() }
        }
    }

    // ---------------- DOCX ----------------
    fun writeDocx(doc: RichDocument, out: OutputStream) {
        val links = mutableListOf<String>()
        fun runXml(r: Run): String {
            val rpr = buildString {
                if (r.bold) append("<w:b/>"); if (r.italic) append("<w:i/>"); if (r.underline || r.link != null) append("<w:u w:val=\"single\"/>")
                if (r.link != null) append("<w:color w:val=\"1F5FBF\"/>")
            }
            val parts = r.text.split('\n').map { line -> line.split('\t').joinToString("<w:tab/>") { "<w:t xml:space=\"preserve\">${esc(it)}</w:t>" } }
            val inner = "<w:r>${if (rpr.isNotEmpty()) "<w:rPr>$rpr</w:rPr>" else ""}${parts.joinToString("<w:br/>")}</w:r>"
            return if (r.link != null) { links += r.link; "<w:hyperlink r:id=\"rIdL${links.size}\">$inner</w:hyperlink>" } else inner
        }
        val body = StringBuilder()
        for (b in doc.blocks) {
            val jc = when (b.align) { Align.CENTER -> "center"; Align.END -> "right"; Align.JUSTIFY -> "both"; else -> null }
            fun ppr(style: String?, extra: String = "") = "<w:pPr>${style?.let { "<w:pStyle w:val=\"$it\"/>" } ?: ""}$extra${jc?.let { "<w:jc w:val=\"$it\"/>" } ?: ""}</w:pPr>"
            when (b.type) {
                BlockType.TABLE -> {
                    val cols = b.rows.maxOfOrNull { it.size } ?: 0
                    body.append("<w:tbl><w:tblPr><w:tblStyle w:val=\"TableGrid\"/><w:tblW w:w=\"5000\" w:type=\"pct\"/><w:tblBorders>")
                    listOf("top", "left", "bottom", "right", "insideH", "insideV").forEach { body.append("<w:$it w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"999999\"/>") }
                    body.append("</w:tblBorders></w:tblPr><w:tblGrid>"); repeat(cols) { body.append("<w:gridCol/>") }; body.append("</w:tblGrid>")
                    b.rows.forEach { row -> body.append("<w:tr>"); (0 until cols).forEach { c -> body.append("<w:tc><w:p>${runXml(Run(row.getOrElse(c) { "" }))}</w:p></w:tc>") }; body.append("</w:tr>") }
                    body.append("</w:tbl><w:p/>")
                }
                BlockType.PAGE_BREAK -> body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
                BlockType.IMAGE -> body.append("<w:p>${ppr(null)}${runXml(Run("[Image: ${b.imageUri?.substringAfterLast('/') ?: ""}]", italic = true))}</w:p>")
                else -> {
                    val style = when (b.type) { BlockType.H1 -> "Heading1"; BlockType.H2 -> "Heading2"; BlockType.H3 -> "Heading3"; BlockType.QUOTE -> "Quote"; BlockType.CODE -> "Code"; BlockType.BULLET, BlockType.NUMBERED -> "ListParagraph"; else -> null }
                    val num = when (b.type) { BlockType.BULLET -> "<w:numPr><w:ilvl w:val=\"0\"/><w:numId w:val=\"1\"/></w:numPr>"; BlockType.NUMBERED -> "<w:numPr><w:ilvl w:val=\"0\"/><w:numId w:val=\"2\"/></w:numPr>"; else -> "" }
                    body.append("<w:p>${ppr(style, num)}${b.runs.joinToString("") { runXml(it) }}</w:p>")
                }
            }
        }
        val p = doc.page; val tw = { pt: Int -> pt * 20 }
        val sect = "<w:sectPr><w:pgSz w:w=\"${tw(p.widthPt)}\" w:h=\"${tw(p.heightPt)}\"${if (p.landscape) " w:orient=\"landscape\"" else ""}/>" +
            "<w:pgMar w:top=\"${tw(p.marginPt)}\" w:right=\"${tw(p.marginPt)}\" w:bottom=\"${tw(p.marginPt)}\" w:left=\"${tw(p.marginPt)}\" w:header=\"708\" w:footer=\"708\" w:gutter=\"0\"/></w:sectPr>"
        val document = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><w:body>$body$sect</w:body></w:document>"""
        val heading = { id: String, name: String, size: Int -> """<w:style w:type="paragraph" w:styleId="$id"><w:name w:val="$name"/><w:basedOn w:val="Normal"/><w:next w:val="Normal"/><w:qFormat/><w:pPr><w:keepNext/><w:spacing w:before="240" w:after="120"/><w:outlineLvl w:val="${id.last() - '1'}"/></w:pPr><w:rPr><w:b/><w:sz w:val="$size"/></w:rPr></w:style>""" }
        val styles = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:cs="Calibri"/><w:sz w:val="22"/></w:rPr></w:rPrDefault><w:pPrDefault><w:pPr><w:spacing w:after="160" w:line="276" w:lineRule="auto"/></w:pPr></w:pPrDefault></w:docDefaults>
<w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/><w:qFormat/></w:style>
${heading("Heading1", "heading 1", 36)}${heading("Heading2", "heading 2", 30)}${heading("Heading3", "heading 3", 26)}
<w:style w:type="paragraph" w:styleId="Quote"><w:name w:val="Quote"/><w:basedOn w:val="Normal"/><w:pPr><w:ind w:left="720"/></w:pPr><w:rPr><w:i/><w:color w:val="555555"/></w:rPr></w:style>
<w:style w:type="paragraph" w:styleId="Code"><w:name w:val="Code"/><w:basedOn w:val="Normal"/><w:rPr><w:rFonts w:ascii="Consolas" w:hAnsi="Consolas"/><w:sz w:val="20"/></w:rPr></w:style>
<w:style w:type="paragraph" w:styleId="ListParagraph"><w:name w:val="List Paragraph"/><w:basedOn w:val="Normal"/><w:pPr><w:ind w:left="720"/></w:pPr></w:style>
<w:style w:type="table" w:styleId="TableGrid"><w:name w:val="Table Grid"/></w:style></w:styles>"""
        val numbering = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
<w:abstractNum w:abstractNumId="0"><w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="bullet"/><w:lvlText w:val="•"/><w:lvlJc w:val="left"/><w:pPr><w:ind w:left="720" w:hanging="360"/></w:pPr></w:lvl></w:abstractNum>
<w:abstractNum w:abstractNumId="1"><w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/><w:lvlJc w:val="left"/><w:pPr><w:ind w:left="720" w:hanging="360"/></w:pPr></w:lvl></w:abstractNum>
<w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num><w:num w:numId="2"><w:abstractNumId w:val="1"/></w:num></w:numbering>"""
        val docRels = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
            append("""<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>""")
            append("""<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/numbering" Target="numbering.xml"/>""")
            links.forEachIndexed { i, l -> append("""<Relationship Id="rIdL${i + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink" Target="${esc(l)}" TargetMode="External"/>""") }
            append("</Relationships>")
        }
        zip(out, linkedMapOf(
            "[Content_Types].xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/><Override PartName="/word/numbering.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.numbering+xml"/><Override PartName="/docProps/core.xml" ContentType="application/vnd.openxmlformats-package.core-properties+xml"/></Types>""",
            "_rels/.rels" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties" Target="docProps/core.xml"/></Relationships>""",
            "docProps/core.xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties" xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>${esc(doc.title)}</dc:title><dc:creator>TOOLBOX AI</dc:creator></cp:coreProperties>""",
            "word/document.xml" to document,
            "word/styles.xml" to styles,
            "word/numbering.xml" to numbering,
            "word/_rels/document.xml.rels" to docRels,
        ))
    }

    // ---------------- XLSX ----------------
    fun writeXlsx(wb: Workbook, out: OutputStream) {
        val files = linkedMapOf<String, String>()
        val sheetOverrides = wb.sheets.indices.joinToString("") { """<Override PartName="/xl/worksheets/sheet${it + 1}.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""" }
        files["[Content_Types].xml"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>$sheetOverrides</Types>"""
        files["_rels/.rels"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>"""
        val usedNames = HashSet<String>()
        val sheetsXml = wb.sheets.mapIndexed { i, s ->
            var n = s.name.replace(Regex("[\\\\/?*\\[\\]:]"), "_").take(31).ifBlank { "Sheet${i + 1}" }
            while (!usedNames.add(n.lowercase())) n = n.take(28) + "_${i + 1}"
            """<sheet name="${esc(n)}" sheetId="${i + 1}" r:id="rId${i + 1}"/>"""
        }.joinToString("")
        files["xl/workbook.xml"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets>$sheetsXml</sheets></workbook>"""
        files["xl/_rels/workbook.xml.rels"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
            wb.sheets.indices.joinToString("") { """<Relationship Id="rId${it + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${it + 1}.xml"/>""" } +
            """<Relationship Id="rId${wb.sheets.size + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>"""
        files["xl/styles.xml"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="2"><font><sz val="11"/><name val="Calibri"/></font><font><b/><sz val="11"/><name val="Calibri"/></font></fonts><fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills><borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders><cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs><cellXfs count="2"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/><xf numFmtId="0" fontId="1" fillId="0" borderId="0" xfId="0" applyFont="1"/></cellXfs></styleSheet>"""
        wb.sheets.forEachIndexed { i, s ->
            val eng = FormulaEngine(s)
            val byRow = s.cells.keys.mapNotNull { k -> CellRef.parse(k)?.let { k to it } }.groupBy { it.second.second }.toSortedMap()
            val rows = StringBuilder()
            byRow.forEach { (r, list) ->
                rows.append("<row r=\"${r + 1}\">")
                list.sortedBy { it.second.first }.forEach { (ref, _) ->
                    val v = s.cells[ref] ?: ""
                    val style = if (ref in s.bold) " s=\"1\"" else ""
                    when {
                        v.startsWith("=") -> {
                            val cached = eng.display(ref)
                            val f = esc(v.substring(1))
                            if (cached.toDoubleOrNull() != null) rows.append("<c r=\"$ref\"$style><f>$f</f><v>$cached</v></c>")
                            else rows.append("<c r=\"$ref\"$style t=\"str\"><f>$f</f><v>${esc(cached)}</v></c>")
                        }
                        v.toDoubleOrNull() != null && !v.startsWith("0") || v == "0" || v.matches(Regex("0\\.\\d+")) -> rows.append("<c r=\"$ref\"$style><v>$v</v></c>")
                        v == "TRUE" || v == "FALSE" -> rows.append("<c r=\"$ref\"$style t=\"b\"><v>${if (v == "TRUE") 1 else 0}</v></c>")
                        else -> rows.append("<c r=\"$ref\"$style t=\"inlineStr\"><is><t xml:space=\"preserve\">${esc(v)}</t></is></c>")
                    }
                }
                rows.append("</row>")
            }
            files["xl/worksheets/sheet${i + 1}.xml"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>$rows</sheetData></worksheet>"""
        }
        zip(out, files)
    }

    // ---------------- PDF (rich document) ----------------
    fun writeDocumentPdf(ctx: Context, doc: RichDocument, out: OutputStream) {
        val setup = doc.page; val pdf = PdfDocument()
        val contentW = setup.widthPt - 2 * setup.marginPt
        var pageNo = 0
        var page: PdfDocument.Page? = null
        var y = 0f
        fun newPage() { page?.let { pdf.finishPage(it) }; pageNo++; page = pdf.startPage(PdfDocument.PageInfo.Builder(setup.widthPt, setup.heightPt, pageNo).create()); y = setup.marginPt.toFloat() }
        fun ensure(h: Float) { if (page == null || y + h > setup.heightPt - setup.marginPt) newPage() }
        newPage()
        var number = 0
        for (b in doc.blocks) {
            if (b.type != BlockType.NUMBERED) number = 0
            when (b.type) {
                BlockType.PAGE_BREAK -> newPage()
                BlockType.TABLE -> {
                    val cols = (b.rows.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1); val cw = contentW.toFloat() / cols
                    val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10f; color = Color.BLACK }
                    val border = Paint().apply { style = Paint.Style.STROKE; color = Color.GRAY; strokeWidth = 0.5f }
                    b.rows.forEach { row ->
                        val layouts = (0 until cols).map { c -> layout(row.getOrElse(c) { "" }, tp, (cw - 8).toInt().coerceAtLeast(10), Layout.Alignment.ALIGN_NORMAL) }
                        val h = (layouts.maxOf { it.height } + 8).toFloat()
                        ensure(h)
                        layouts.forEachIndexed { c, l ->
                            val x = setup.marginPt + c * cw
                            page!!.canvas.drawRect(RectF(x, y, x + cw, y + h), border)
                            page!!.canvas.save(); page!!.canvas.translate(x + 4, y + 4); l.draw(page!!.canvas); page!!.canvas.restore()
                        }
                        y += h
                    }
                    y += 8
                }
                BlockType.IMAGE -> {
                    val bmp = b.imageUri?.let { u -> runCatching { ctx.contentResolver.openInputStream(Uri.parse(u))?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 2 }) } }.getOrNull() }
                    if (bmp != null) {
                        val w = contentW * b.imageWidthPct / 100f; val h = w * bmp.height / bmp.width
                        ensure(h + 8)
                        val x = setup.marginPt + (contentW - w) / 2
                        page!!.canvas.drawBitmap(bmp, null, RectF(x, y, x + w, y + h), Paint(Paint.FILTER_BITMAP_FLAG)); y += h + 8
                    }
                }
                else -> {
                    val (size, bold) = when (b.type) { BlockType.H1 -> 22f to true; BlockType.H2 -> 17f to true; BlockType.H3 -> 14f to true; BlockType.CODE -> 9.5f to false; else -> 11f to false }
                    val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                        textSize = size; color = if (b.type == BlockType.QUOTE) Color.DKGRAY else Color.BLACK
                        typeface = when { b.type == BlockType.CODE -> Typeface.MONOSPACE; bold -> Typeface.DEFAULT_BOLD; b.type == BlockType.QUOTE -> Typeface.create(Typeface.DEFAULT, Typeface.ITALIC); else -> Typeface.DEFAULT }
                    }
                    if (b.type == BlockType.NUMBERED) number++
                    val prefix = when (b.type) { BlockType.BULLET -> "•  "; BlockType.NUMBERED -> "$number.  "; else -> "" }
                    val indent = if (prefix.isNotEmpty() || b.type == BlockType.QUOTE) 18 else 0
                    val ssb = SpannableStringBuilder(prefix)
                    b.runs.forEach { r ->
                        val s = ssb.length; ssb.append(r.text)
                        val style = (if (r.bold) Typeface.BOLD else 0) or (if (r.italic) Typeface.ITALIC else 0)
                        if (style != 0) ssb.setSpan(StyleSpan(style), s, ssb.length, 0)
                        if (r.underline || r.link != null) ssb.setSpan(UnderlineSpan(), s, ssb.length, 0)
                    }
                    val align = when (b.align) { Align.CENTER -> Layout.Alignment.ALIGN_CENTER; Align.END -> Layout.Alignment.ALIGN_OPPOSITE; else -> Layout.Alignment.ALIGN_NORMAL }
                    val l = layout(ssb, tp, contentW - indent, align, b.align == Align.JUSTIFY)
                    val before = if (b.type in setOf(BlockType.H1, BlockType.H2, BlockType.H3)) size * 0.6f else 0f
                    // split long paragraphs across pages line by line
                    var line = 0
                    y += before
                    while (line < l.lineCount) {
                        val avail = setup.heightPt - setup.marginPt - y
                        var last = line
                        while (last < l.lineCount && l.getLineBottom(last) - l.getLineTop(line) <= avail) last++
                        if (last == line) { newPage(); continue }
                        val top = l.getLineTop(line); val bottom = l.getLineBottom(last - 1)
                        page!!.canvas.save(); page!!.canvas.translate((setup.marginPt + indent).toFloat(), y - top)
                        page!!.canvas.clipRect(0f, top.toFloat(), (contentW - indent).toFloat(), bottom.toFloat()); l.draw(page!!.canvas); page!!.canvas.restore()
                        y += bottom - top; line = last
                        if (line < l.lineCount) newPage()
                    }
                    y += size * 0.55f
                }
            }
        }
        page?.let { pdf.finishPage(it) }
        pdf.writeTo(out); pdf.close()
    }

    private fun layout(text: CharSequence, paint: TextPaint, width: Int, align: Layout.Alignment, justify: Boolean = false): StaticLayout {
        val b = StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(10)).setAlignment(align).setLineSpacing(0f, 1.15f).setIncludePad(false)
        if (justify && android.os.Build.VERSION.SDK_INT >= 26) b.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
        return b.build()
    }

    // ---------------- PDF (presentation, 16:9) ----------------
    fun writePresentationPdf(ctx: Context, p: Presentation, out: OutputStream) {
        val w = 960; val h = 540; val pdf = PdfDocument()
        p.slides.forEachIndexed { i, s ->
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(w, h, i + 1).create())
            drawSlide(ctx, s, page.canvas, w.toFloat(), h.toFloat())
            pdf.finishPage(page)
        }
        pdf.writeTo(out); pdf.close()
    }

    fun drawSlide(ctx: Context, s: Slide, c: android.graphics.Canvas, w: Float, h: Float) {
        c.drawColor(s.background.toInt())
        s.shapes.forEach { sh ->
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = sh.color.toInt() }
            val r = RectF(w * sh.xPct / 100, h * sh.yPct / 100, w * (sh.xPct + sh.wPct) / 100, h * (sh.yPct + sh.hPct) / 100)
            when (sh.kind) { "ellipse" -> c.drawOval(r, paint); "line" -> c.drawLine(r.left, r.centerY(), r.right, r.centerY(), paint.apply { strokeWidth = h / 150 }); else -> c.drawRoundRect(r, h / 60, h / 60, paint) }
        }
        val dark = Color.luminance(s.background.toInt()) < 0.4f
        val fg = if (dark) Color.WHITE else Color.rgb(28, 27, 32)
        val title = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = fg; typeface = Typeface.DEFAULT_BOLD; textSize = h / (if (s.layout == SlideLayout.TITLE) 9f else 13f) }
        val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = fg; textSize = h / 24f }
        val pad = w * 0.07f
        fun draw(text: CharSequence, paint: TextPaint, x: Float, y: Float, width: Float, align: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL): Float {
            val l = layout(text, paint, width.toInt(), align); c.save(); c.translate(x, y); l.draw(c); c.restore(); return l.height.toFloat()
        }
        when (s.layout) {
            SlideLayout.TITLE -> { val th = draw(s.title, title, pad, h * 0.36f, w - 2 * pad, Layout.Alignment.ALIGN_CENTER); draw(s.body, body, pad, h * 0.36f + th + h * 0.04f, w - 2 * pad, Layout.Alignment.ALIGN_CENTER) }
            SlideLayout.TITLE_BODY -> { val th = draw(s.title, title, pad, h * 0.08f, w - 2 * pad)
                val bullets = s.body.lines().filter { it.isNotBlank() }.joinToString("\n") { "•  " + it.trimStart('-', '*', ' ') }
                draw(bullets, body, pad, h * 0.08f + th + h * 0.06f, w - 2 * pad) }
            SlideLayout.IMAGE_CAPTION -> {
                val bmp = s.imageUri?.let { u -> runCatching { ctx.contentResolver.openInputStream(Uri.parse(u))?.use { BitmapFactory.decodeStream(it) } }.getOrNull() }
                if (bmp != null) { val maxW = w - 2 * pad; val maxH = h * 0.62f; val sc = minOf(maxW / bmp.width, maxH / bmp.height); val iw = bmp.width * sc; val ih = bmp.height * sc
                    c.drawBitmap(bmp, null, RectF((w - iw) / 2, h * 0.08f, (w + iw) / 2, h * 0.08f + ih), Paint(Paint.FILTER_BITMAP_FLAG)) }
                draw(s.title, title.apply { textSize = h / 18f }, pad, h * 0.76f, w - 2 * pad, Layout.Alignment.ALIGN_CENTER)
            }
            SlideLayout.BLANK -> {}
        }
    }
}
