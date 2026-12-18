package com.toolboxai.app.engine.ops

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.engine.OpContext
import com.toolboxai.app.engine.OperationException
import com.toolboxai.app.engine.Value
import com.toolboxai.app.engine.num
import com.toolboxai.app.engine.oFiles
import com.toolboxai.app.engine.oNum
import com.toolboxai.app.engine.oTable
import com.toolboxai.app.engine.oText
import com.toolboxai.app.engine.op
import com.toolboxai.app.engine.pChoice
import com.toolboxai.app.engine.pFile
import com.toolboxai.app.engine.pFiles
import com.toolboxai.app.engine.pImages
import com.toolboxai.app.engine.pNum
import com.toolboxai.app.engine.pText
import com.toolboxai.app.engine.txt

object PageRanges {
    /** Parses "1-3, 5, 8-" (1-based) into 0-based indices, preserving order and allowing repeats for reordering. */
    fun parse(spec: String, pageCount: Int): List<Int> {
        if (spec.isBlank() || spec.trim().equals("all", true)) return (0 until pageCount).toList()
        val out = mutableListOf<Int>()
        for (part in spec.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            val m = Regex("^(\\d*)\\s*-\\s*(\\d*)$").find(part)
            if (m != null) {
                val a = m.groupValues[1].ifEmpty { "1" }.toInt(); val b = m.groupValues[2].ifEmpty { pageCount.toString() }.toInt()
                check(a, pageCount); check(b, pageCount)
                if (a <= b) (a..b).forEach { out += it - 1 } else (a downTo b).forEach { out += it - 1 }
            } else {
                val n = part.toIntOrNull() ?: throw OperationException("'$part' is not a page number")
                check(n, pageCount); out += n - 1
            }
        }
        return out
    }
    private fun check(n: Int, count: Int) { if (n < 1 || n > count) throw OperationException("Page $n is outside 1–$count") }
}

object Pdf {
    fun load(ctx: OpContext, uri: Uri): PDDocument {
        ctx.require(Capability.READ_FILES)
        val info = FileIO.info(ctx.app, uri)
        if (info.size > ctx.limits.maxFileBytes) throw OperationException("${info.name} is larger than the size limit")
        return try {
            FileIO.open(ctx.app, uri).use { PDDocument.load(it, MemoryUsageSetting.setupMixed(64L * 1024 * 1024)) }
        } catch (e: com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException) {
            throw OperationException("${info.name} is password-protected")
        } catch (e: Exception) { throw OperationException("${info.name} is not a readable PDF: ${e.message}") }
    }

    fun save(ctx: OpContext, doc: PDDocument, name: String): Uri = doc.use { d -> ctx.outputs.write(name) { d.save(it) } }

    fun baseName(ctx: OpContext, uri: Uri) = FileIO.baseName(FileIO.info(ctx.app, uri).name)

    fun pageSize(name: String): PDRectangle = when (name) { "Letter" -> PDRectangle.LETTER; "A5" -> PDRectangle.A5; "Legal" -> PDRectangle.LEGAL; else -> PDRectangle.A4 }

    /** Copy selected pages (in order) into a new document. Source must stay open until saved. */
    fun subset(src: PDDocument, indices: List<Int>): PDDocument {
        val out = PDDocument()
        indices.forEach { out.importPage(src.getPage(it)).also { p -> p.rotation = src.getPage(it).rotation } }
        return out
    }
}

object PdfOps {
    val all = listOf(
        op("pdf.merge", "Merge PDFs", "Documents", "Combine PDFs in the order selected",
            listOf(pFiles("files", "PDF files", listOf("application/pdf"))), listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true) { a ->
            require(Capability.READ_FILES)
            val files = a.files("files"); if (files.size < 2) throw OperationException("Select two or more PDFs")
            val merger = PDFMergerUtility()
            val f = outputs.file("merged.pdf"); merger.destinationFileName = f.absolutePath
            val streams = files.map { u -> FileIO.info(app, u).also { if (it.size > limits.maxFileBytes) throw OperationException("${it.name} is too large") }; FileIO.open(app, u) }
            try { streams.forEach { merger.addSource(it) }; merger.mergeDocuments(MemoryUsageSetting.setupMixed(64L * 1024 * 1024)) }
            finally { streams.forEach { runCatching { it.close() } } }
            mapOf("files" to Value.Files(listOf(outputs.uriOf(f))))
        },
        op("pdf.extract_pages", "Extract pages", "Documents", "Create a new PDF from selected pages, e.g. 1-3,7",
            listOf(pFile("file", "PDF", listOf("application/pdf")), pText("pages", "Pages", default = "1")), listOf(oFiles()), setOf(Capability.READ_FILES)) { a ->
            Pdf.load(this, a.file("file")).use { src ->
                val idx = PageRanges.parse(a.text("pages"), src.numberOfPages)
                mapOf("files" to Value.Files(listOf(Pdf.save(this, Pdf.subset(src, idx), "${Pdf.baseName(this, a.file("file"))}_pages.pdf"))))
            }
        },
        op("pdf.split", "Split PDF", "Documents", "One PDF per page, or per N pages",
            listOf(pFile("file", "PDF", listOf("application/pdf")), pNum("every", "Pages per file", default = "1", min = 1.0)), listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true) { a ->
            Pdf.load(this, a.file("file")).use { src ->
                val n = a.int("every"); val base = Pdf.baseName(this, a.file("file"))
                val out = (0 until src.numberOfPages).chunked(n).mapIndexed { i, chunk ->
                    progress((i + 1f) * n / src.numberOfPages)
                    Pdf.save(this, Pdf.subset(src, chunk), "${base}_part${i + 1}.pdf")
                }
                mapOf("files" to Value.Files(out))
            }
        },
        op("pdf.delete_pages", "Delete pages", "Documents", "Remove pages (saved as a new file)",
            listOf(pFile("file", "PDF", listOf("application/pdf")), pText("pages", "Pages to delete")), listOf(oFiles()), setOf(Capability.READ_FILES)) { a ->
            Pdf.load(this, a.file("file")).use { src ->
                val del = PageRanges.parse(a.text("pages"), src.numberOfPages).toSet()
                val keep = (0 until src.numberOfPages).filter { it !in del }
                if (keep.isEmpty()) throw OperationException("That would delete every page")
                mapOf("files" to Value.Files(listOf(Pdf.save(this, Pdf.subset(src, keep), "${Pdf.baseName(this, a.file("file"))}_edited.pdf"))))
            }
        },
        op("pdf.reorder", "Reorder pages", "Documents", "New page order, e.g. 3,1,2,4-",
            listOf(pFile("file", "PDF", listOf("application/pdf")), pText("order", "New order")), listOf(oFiles()), setOf(Capability.READ_FILES)) { a ->
            Pdf.load(this, a.file("file")).use { src ->
                mapOf("files" to Value.Files(listOf(Pdf.save(this, Pdf.subset(src, PageRanges.parse(a.text("order"), src.numberOfPages)), "${Pdf.baseName(this, a.file("file"))}_reordered.pdf"))))
            }
        },
        op("pdf.rotate", "Rotate pages", "Documents", "Rotate selected pages",
            listOf(pFile("file", "PDF", listOf("application/pdf")), pText("pages", "Pages", default = "all"), pChoice("angle", listOf("90", "180", "270"), "Clockwise degrees")),
            listOf(oFiles()), setOf(Capability.READ_FILES)) { a ->
            val doc = Pdf.load(this, a.file("file"))
            PageRanges.parse(a.text("pages"), doc.numberOfPages).toSet().forEach { i -> doc.getPage(i).let { p -> p.rotation = (p.rotation + a.int("angle")) % 360 } }
            mapOf("files" to Value.Files(listOf(Pdf.save(this, doc, "${Pdf.baseName(this, a.file("file"))}_rotated.pdf"))))
        },
        op("pdf.compress", "Compress PDF", "Documents", "Re-encode embedded images as JPEG. Text and vectors are kept; already-optimised PDFs may not shrink.",
            listOf(pFile("file", "PDF", listOf("application/pdf")), pNum("quality", "Image quality", default = "60", min = 10.0, max = 95.0),
                pNum("maxSide", "Max image side (px)", default = "1600", min = 200.0, max = 8000.0)),
            listOf(oFiles(), oText("report", "Report")), setOf(Capability.READ_FILES), heavy = true) { a ->
            val doc = Pdf.load(this, a.file("file")); var count = 0
            doc.pages.forEachIndexed { i, page ->
                val res = page.resources ?: return@forEachIndexed
                for (name in res.xObjectNames.toList()) {
                    val x = res.getXObject(name) as? PDImageXObject ?: continue
                    val bmp = runCatching { x.image }.getOrNull() ?: continue
                    val scaled = ImageIO.scaleToFit(bmp, a.int("maxSide"), a.int("maxSide"))
                    val flat = if (scaled.hasAlpha()) Bitmap.createBitmap(scaled.width, scaled.height, Bitmap.Config.ARGB_8888).also { b -> Canvas(b).apply { drawColor(Color.WHITE); drawBitmap(scaled, 0f, 0f, null) } } else scaled
                    res.put(name, JPEGFactory.createFromImage(doc, flat, a.num("quality").toFloat() / 100f)); count++
                }
                progress((i + 1f) / doc.numberOfPages)
            }
            val before = FileIO.info(app, a.file("file")).size
            val out = Pdf.save(this, doc, "${Pdf.baseName(this, a.file("file"))}_compressed.pdf")
            val after = FileIO.info(app, out).size
            mapOf("files" to Value.Files(listOf(out)), "report" to txt("Re-encoded $count image(s): ${before / 1024} KB → ${after / 1024} KB"))
        },
        op("pdf.images_to_pdf", "Images to PDF", "Documents", "One image per page",
            listOf(pImages("images", "Images"), pChoice("pageSize", listOf("fit image", "A4", "Letter", "A5"), "Page size"), pNum("margin", "Margin (pt)", default = "24", min = 0.0, max = 144.0),
                pNum("quality", "JPEG quality", default = "88", min = 10.0, max = 100.0), pText("name", "File name", required = false, default = "images")),
            listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true) { a ->
            require(Capability.READ_FILES)
            val imgs = a.files("images"); if (imgs.isEmpty()) throw OperationException("Select images")
            val doc = PDDocument(); val margin = a.num("margin").toFloat()
            imgs.forEachIndexed { i, u ->
                val bmp = ImageIO.decode(app, u, 3000)
                val x = if (ImageIO.extOf(app, u) == "png") LosslessFactory.createFromImage(doc, bmp) else JPEGFactory.createFromImage(doc, bmp, a.num("quality").toFloat() / 100f)
                val rect = if (a.text("pageSize") == "fit image") PDRectangle(bmp.width * 0.75f + 2 * margin, bmp.height * 0.75f + 2 * margin)
                    else Pdf.pageSize(a.text("pageSize")).let { r -> if (bmp.width > bmp.height) PDRectangle(r.height, r.width) else r }
                val page = PDPage(rect); doc.addPage(page)
                val s = minOf((rect.width - 2 * margin) / bmp.width, (rect.height - 2 * margin) / bmp.height)
                val w = bmp.width * s; val h = bmp.height * s
                PDPageContentStream(doc, page).use { cs -> cs.drawImage(x, (rect.width - w) / 2, (rect.height - h) / 2, w, h) }
                progress((i + 1f) / imgs.size)
            }
            mapOf("files" to Value.Files(listOf(Pdf.save(this, doc, "${a.text("name").ifBlank { "images" }}.pdf"))))
        },
        op("pdf.to_images", "PDF to images", "Documents", "Render pages as PNG or JPG",
            listOf(pFile("file", "PDF", listOf("application/pdf")), pText("pages", "Pages", default = "all"), pNum("dpi", "Resolution (DPI)", default = "150", min = 36.0, max = 400.0),
                pChoice("format", listOf("png", "jpg"), "Format")), listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true) { a ->
            require(Capability.READ_FILES)
            val base = Pdf.baseName(this, a.file("file")); val out = mutableListOf<Uri>()
            (app.contentResolver.openFileDescriptor(a.file("file"), "r") ?: throw OperationException("Cannot open PDF")).use { pfd ->
                PdfRenderer(pfd).use { r ->
                    val pages = PageRanges.parse(a.text("pages"), r.pageCount)
                    pages.forEachIndexed { n, i ->
                        r.openPage(i).use { p ->
                            val scale = a.num("dpi") / 72.0
                            val w = (p.width * scale).toInt().coerceAtMost(8000); val h = (p.height * scale).toInt().coerceAtMost(8000)
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
                            p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                            out += ImageIO.save(this, bmp, "${base}_page${i + 1}", a.text("format"), 92)
                        }
                        progress((n + 1f) / pages.size)
                    }
                }
            }
            mapOf("files" to Value.Files(out))
        },
        op("pdf.to_text", "PDF to text", "Documents", "Extract the text layer (scanned PDFs need OCR)",
            listOf(pFile("file", "PDF", listOf("application/pdf")), pText("pages", "Pages", required = false, default = "all")),
            listOf(oText("text", "Text"), oFiles()), setOf(Capability.READ_FILES)) { a ->
            Pdf.load(this, a.file("file")).use { doc ->
                val idx = PageRanges.parse(a.text("pages"), doc.numberOfPages)
                val stripper = PDFTextStripper().apply { sortByPosition = true }
                val sb = StringBuilder()
                if (idx == (0 until doc.numberOfPages).toList()) sb.append(stripper.getText(doc))
                else idx.forEach { i -> stripper.startPage = i + 1; stripper.endPage = i + 1; sb.append(stripper.getText(doc)) }
                val text = sb.toString()
                mapOf("text" to txt(text), "files" to Value.Files(listOf(outputs.write("${Pdf.baseName(this, a.file("file"))}.txt") { it.write(text.toByteArray()) })))
            }
        },
        op("pdf.info", "PDF information", "Documents", "Page count, metadata and form fields",
            listOf(pFile("file", "PDF", listOf("application/pdf"))), listOf(oNum("pages", "Pages"), oTable()), setOf(Capability.READ_FILES)) { a ->
            Pdf.load(this, a.file("file")).use { d ->
                val i = d.documentInformation
                val form = d.documentCatalog.acroForm
                val rows = listOf(
                    listOf("Pages", d.numberOfPages.toString()), listOf("Title", i.title ?: ""), listOf("Author", i.author ?: ""),
                    listOf("Producer", i.producer ?: ""), listOf("Created", i.creationDate?.time?.toString() ?: ""),
                    listOf("PDF version", d.version.toString()), listOf("Form fields", (form?.fieldTree?.count() ?: 0).toString()),
                    listOf("First page size", d.getPage(0).mediaBox.let { "%.0f × %.0f pt".format(it.width, it.height) }))
                mapOf("pages" to num(d.numberOfPages.toDouble()), "table" to Value.Table(listOf("Property", "Value"), rows))
            }
        },
        op("pdf.form_fields", "List form fields", "Documents", "Show fillable fields and their values",
            listOf(pFile("file", "PDF", listOf("application/pdf"))), listOf(oTable()), setOf(Capability.READ_FILES)) { a ->
            Pdf.load(this, a.file("file")).use { d ->
                val rows = d.documentCatalog.acroForm?.fieldTree?.map { f -> listOf(f.fullyQualifiedName, f.fieldType ?: "", f.valueAsString ?: "") } ?: emptyList()
                mapOf("table" to Value.Table(listOf("Field", "Type", "Value"), rows))
            }
        },
        op("pdf.fill_form", "Fill PDF form", "Documents", "Set field values (one 'Field name = value' per line)",
            listOf(pFile("file", "PDF", listOf("application/pdf")), pText("values", "Values"), pChoice("flatten", listOf("no", "yes"), "Flatten (make non-editable)")),
            listOf(oFiles()), setOf(Capability.READ_FILES)) { a ->
            val d = Pdf.load(this, a.file("file"))
            val form = d.documentCatalog.acroForm ?: run { d.close(); throw OperationException("This PDF has no form fields") }
            a.text("values").lines().filter { it.contains('=') }.forEach { l ->
                val name = l.substringBefore('=').trim(); val v = l.substringAfter('=').trim()
                val f = form.getField(name) ?: run { d.close(); throw OperationException("No field named '$name'") }
                f.setValue(v)
            }
            if (a.text("flatten") == "yes") form.flatten()
            mapOf("files" to Value.Files(listOf(Pdf.save(this, d, "${Pdf.baseName(this, a.file("file"))}_filled.pdf"))))
        },
        op("pdf.add_text", "Add text note", "Documents", "Stamp a text note onto a page",
            listOf(pFile("file", "PDF", listOf("application/pdf")), pNum("page", "Page", default = "1", min = 1.0), pText("text", "Text"),
                pNum("x", "X position %", default = "10", min = 0.0, max = 100.0), pNum("y", "Y position % (from top)", default = "10", min = 0.0, max = 100.0),
                pNum("size", "Font size", default = "14", min = 4.0, max = 96.0), pChoice("color", listOf("black", "red", "blue", "highlight yellow"), "Style")),
            listOf(oFiles()), setOf(Capability.READ_FILES)) { a ->
            val d = Pdf.load(this, a.file("file"))
            val page = d.getPage((a.int("page") - 1).coerceIn(0, d.numberOfPages - 1)); val box = page.mediaBox
            val x = box.width * a.num("x").toFloat() / 100; val y = box.height * (1 - a.num("y").toFloat() / 100)
            val font = PDType1Font.HELVETICA; val size = a.num("size").toFloat()
            PDPageContentStream(d, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                val lines = a.text("text").lines()
                if (a.text("color") == "highlight yellow") {
                    val w = lines.maxOf { font.getStringWidth(it.filter { c -> c.code < 256 }) / 1000 * size }
                    cs.setNonStrokingColor(1f, 0.95f, 0.3f); cs.addRect(x - 2, y - size * (lines.size - 1) - size * 0.3f, w + 4, size * lines.size + 2); cs.fill()
                }
                when (a.text("color")) { "red" -> cs.setNonStrokingColor(0.8f, 0.1f, 0.1f); "blue" -> cs.setNonStrokingColor(0.1f, 0.2f, 0.8f); else -> cs.setNonStrokingColor(0f, 0f, 0f) }
                cs.beginText(); cs.setFont(font, size); cs.setLeading(size * 1.2f); cs.newLineAtOffset(x, y)
                // Standard 14 fonts only cover WinAnsi; replace other characters.
                lines.forEach { cs.showText(it.map { c -> if (c.code in 32..255) c else '?' }.joinToString("")); cs.newLine() }
                cs.endText()
            }
            mapOf("files" to Value.Files(listOf(Pdf.save(this, d, "${Pdf.baseName(this, a.file("file"))}_annotated.pdf"))))
        },
        op("pdf.stamp_image", "Sign / stamp image", "Documents", "Place a signature or stamp image on a page",
            listOf(pFile("file", "PDF", listOf("application/pdf")), pImages("image", "Signature image (PNG)"), pNum("page", "Page", default = "1", min = 1.0),
                pNum("x", "X %", default = "60", min = 0.0, max = 100.0), pNum("y", "Y % from top", default = "85", min = 0.0, max = 100.0), pNum("width", "Width %", default = "30", min = 2.0, max = 100.0)),
            listOf(oFiles()), setOf(Capability.READ_FILES)) { a ->
            val d = Pdf.load(this, a.file("file"))
            val page = d.getPage((a.int("page") - 1).coerceIn(0, d.numberOfPages - 1)); val box = page.mediaBox
            val bmp = ImageIO.decode(app, a.file("image"), 2000)
            val img = LosslessFactory.createFromImage(d, bmp)
            val w = box.width * a.num("width").toFloat() / 100; val h = w * bmp.height / bmp.width
            val x = box.width * a.num("x").toFloat() / 100; val yTop = box.height * (1 - a.num("y").toFloat() / 100)
            PDPageContentStream(d, page, PDPageContentStream.AppendMode.APPEND, true, true).use { it.drawImage(img, x, yTop - h / 2, w, h) }
            mapOf("files" to Value.Files(listOf(Pdf.save(this, d, "${Pdf.baseName(this, a.file("file"))}_signed.pdf"))))
        },
    )

}
