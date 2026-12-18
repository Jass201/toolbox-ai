package com.toolboxai.app.ui.editor

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.ui.Nav
import com.toolboxai.app.ui.common.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private data class PageState(val src: Int, val rotation: Int = 0, val notes: List<Note> = emptyList(), val signature: Sig? = null)
private data class Note(val text: String, val xPct: Float, val yPct: Float, val highlight: Boolean)
private data class Sig(val png: ByteArray, val xPct: Float, val yPct: Float, val widthPct: Float)

/** PDF page organiser + annotations + signatures + form filling. Always saves a new copy. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfEditorScreen(nav: Nav, uri: Uri) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val name = remember(uri) { runCatching { FileIO.info(ctx, uri).name }.getOrDefault("document.pdf") }
    val thumbs = remember { mutableStateMapOf<Int, Bitmap>() }
    val pages = remember { mutableStateListOf<PageState>() }
    val selected = remember { mutableStateListOf<Int>() }
    var tab by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var noteFor by remember { mutableStateOf<Int?>(null) }
    var signFor by remember { mutableStateOf<Int?>(null) }
    val fields = remember { mutableStateListOf<Triple<String, String, String>>() } // name, type, value
    var result by remember { mutableStateOf<Uri?>(null) }
    val saveAs = rememberSaveAs()

    LaunchedEffect(uri) {
        withContext(Dispatchers.IO) {
            runCatching {
                ctx.contentResolver.openFileDescriptor(uri, "r")!!.use { fd -> PdfRenderer(fd).use { r ->
                    withContext(Dispatchers.Main) { pages.clear(); pages.addAll((0 until r.pageCount).map { PageState(it) }) }
                    for (i in 0 until r.pageCount) r.openPage(i).use { p ->
                        val w = 300; val b = Bitmap.createBitmap(w, (w.toFloat() * p.height / p.width).toInt(), Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE) }
                        p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY); thumbs[i] = b
                    }
                } }
                FileIO.open(ctx, uri).use { s -> PDDocument.load(s).use { d -> d.documentCatalog.acroForm?.fieldTree?.forEach { f -> fields += Triple(f.fullyQualifiedName, f.fieldType ?: "", f.valueAsString ?: "") } } }
            }.onFailure { error = it.message }
        }
    }

    fun save(formsOnly: Boolean) = scope.launch {
        busy = true
        val out = withContext(Dispatchers.IO) {
            runCatching {
                FileIO.open(ctx, uri).use { s ->
                    PDDocument.load(s).use { src ->
                        val f = File(ctx.filesDir, "outputs/editor").apply { mkdirs() }.let { File(it, FileIO.baseName(name) + if (formsOnly) "_filled.pdf" else "_edited.pdf") }
                        if (formsOnly) {
                            val form = src.documentCatalog.acroForm ?: error("No form")
                            fields.forEach { (n, _, v) -> form.getField(n)?.let { fld -> if (fld.valueAsString != v) fld.setValue(v) } }
                            src.save(f)
                        } else PDDocument().use { dst ->
                            pages.forEach { ps ->
                                val page = dst.importPage(src.getPage(ps.src)); page.rotation = (src.getPage(ps.src).rotation + ps.rotation) % 360
                                val box = page.mediaBox
                                if (ps.notes.isNotEmpty() || ps.signature != null) PDPageContentStream(dst, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                                    ps.notes.forEach { n ->
                                        val x = box.width * n.xPct; val y = box.height * (1 - n.yPct); val size = 12f
                                        val text = n.text.map { c -> if (c.code in 32..255) c else '?' }.joinToString("")
                                        if (n.highlight) { cs.setNonStrokingColor(1f, 0.93f, 0.3f); cs.addRect(x - 2, y - 3, PDType1Font.HELVETICA.getStringWidth(text) / 1000 * size + 4, size + 4); cs.fill() }
                                        cs.setNonStrokingColor(0f, 0f, 0f); cs.beginText(); cs.setFont(PDType1Font.HELVETICA, size); cs.newLineAtOffset(x, y); cs.showText(text); cs.endText()
                                    }
                                    ps.signature?.let { sg ->
                                        val bmp = android.graphics.BitmapFactory.decodeByteArray(sg.png, 0, sg.png.size)
                                        val img = LosslessFactory.createFromImage(dst, bmp)
                                        val w = box.width * sg.widthPct; val h = w * bmp.height / bmp.width
                                        cs.drawImage(img, box.width * sg.xPct, box.height * (1 - sg.yPct) - h, w, h)
                                    }
                                }
                            }
                            dst.save(f)
                        }
                        FileIO.shareableUri(ctx, f)
                    }
                }
            }
        }
        busy = false
        out.onSuccess { result = it }.onFailure { error = it.message }
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text(name, maxLines = 1) }, navigationIcon = { IconButton(onClick = { nav.back() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
            actions = { TextButton(enabled = !busy, onClick = { save(formsOnly = tab == 1) }) { Text("Save copy") } })
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            PrimaryTabRow(selectedTabIndex = tab) { Tab(tab == 0, { tab = 0 }, text = { Text("Pages") }); Tab(tab == 1, { tab = 1 }, text = { Text("Form (${fields.size})") }) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp)) }
            result?.let { r -> Card(Modifier.padding(12.dp)) { Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Saved a new copy. Your original is unchanged.", Modifier.weight(1f))
                TextButton(onClick = { nav.view(r) }) { Text("Open") }; TextButton(onClick = { saveAs(r) }) { Text("Save as…") }; TextButton(onClick = { shareFiles(ctx, listOf(r)) }) { Text("Share") }
            } } }
            if (tab == 0) {
                Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (selected.isEmpty()) "Tap pages to select" else "${selected.size} selected", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                    IconButton(enabled = selected.isNotEmpty(), onClick = { selected.forEach { i -> pages[i] = pages[i].copy(rotation = (pages[i].rotation + 90) % 360) } }) { Icon(Icons.Outlined.RotateRight, "Rotate") }
                    IconButton(enabled = selected.size == 1 && selected[0] > 0, onClick = { val i = selected[0]; pages.add(i - 1, pages.removeAt(i)); selected[0] = i - 1 }) { Icon(Icons.Outlined.ArrowBack, "Move earlier") }
                    IconButton(enabled = selected.size == 1 && selected[0] < pages.lastIndex, onClick = { val i = selected[0]; pages.add(i + 1, pages.removeAt(i)); selected[0] = i + 1 }) { Icon(Icons.Outlined.ArrowForward, "Move later") }
                    IconButton(enabled = selected.size == 1, onClick = { noteFor = selected[0] }) { Icon(Icons.Outlined.NoteAdd, "Add note") }
                    IconButton(enabled = selected.size == 1, onClick = { signFor = selected[0] }) { Icon(Icons.Outlined.Draw, "Sign") }
                    IconButton(enabled = selected.isNotEmpty(), onClick = { // extract: keep only selected pages
                        val keep = selected.sorted().map { pages[it] }; pages.clear(); pages.addAll(keep); selected.clear() }) { Icon(Icons.Outlined.ContentCut, "Extract selected") }
                    IconButton(enabled = selected.isNotEmpty() && selected.size < pages.size, onClick = { selected.sortedDescending().forEach { pages.removeAt(it) }; selected.clear() }) { Icon(Icons.Outlined.Delete, "Delete pages") }
                }
                LazyVerticalGrid(GridCells.Adaptive(110.dp), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    itemsIndexed(pages) { i, ps ->
                        val isSel = i in selected
                        OutlinedCard(Modifier.clickable { if (isSel) selected.remove(i) else selected.add(i) }, border = BorderStroke(if (isSel) 3.dp else 1.dp, if (isSel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                thumbs[ps.src]?.let { Image(it.asImageBitmap(), "Page", Modifier.padding(6.dp).height(130.dp).rotate(ps.rotation.toFloat())) } ?: Box(Modifier.height(130.dp))
                                Text("${i + 1}" + (if (ps.src != i) " (was ${ps.src + 1})" else "") + (if (ps.notes.isNotEmpty()) " ✎" else "") + (if (ps.signature != null) " ✍" else ""), style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(4.dp))
                            }
                        }
                    }
                }
            } else {
                if (fields.isEmpty()) EmptyState(Icons.Outlined.Feed, "No fillable fields", "This PDF has no form fields.")
                LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(fields.size) { i ->
                        val (n, t, v) = fields[i]
                        if (t == "Btn") Row(verticalAlignment = Alignment.CenterVertically) { Text(n, Modifier.weight(1f)); Switch(v != "Off" && v.isNotEmpty(), { on -> fields[i] = Triple(n, t, if (on) "Yes" else "Off") }) }
                        else OutlinedTextField(v, { fields[i] = Triple(n, t, it) }, label = { Text(n) }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }

    noteFor?.let { i ->
        var text by remember { mutableStateOf("") }; var x by remember { mutableFloatStateOf(0.1f) }; var y by remember { mutableFloatStateOf(0.1f) }; var hl by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { noteFor = null }, title = { Text("Text note on page ${i + 1}") }, text = {
            Column { OutlinedTextField(text, { text = it }, label = { Text("Text") })
                Text("Horizontal position"); Slider(x, { x = it }, valueRange = 0f..0.9f)
                Text("Vertical position (from top)"); Slider(y, { y = it }, valueRange = 0.02f..0.98f)
                Row(verticalAlignment = Alignment.CenterVertically) { Text("Highlight", Modifier.weight(1f)); Switch(hl, { hl = it }) } }
        }, confirmButton = { TextButton(onClick = { if (text.isNotBlank()) pages[i] = pages[i].copy(notes = pages[i].notes + Note(text, x, y, hl)); noteFor = null }) { Text("Add") } },
            dismissButton = { TextButton(onClick = { noteFor = null }) { Text("Cancel") } })
    }
    signFor?.let { i -> SignatureDialog(onDone = { png, x, y, w -> pages[i] = pages[i].copy(signature = Sig(png, x, y, w)); signFor = null }, onDismiss = { signFor = null }) }
}

@Composable
private fun SignatureDialog(onDone: (ByteArray, Float, Float, Float) -> Unit, onDismiss: () -> Unit) {
    val strokes = remember { mutableStateListOf<List<Offset>>() }
    var current by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var size by remember { mutableStateOf(androidx.compose.ui.unit.IntSize(1, 1)) }
    var x by remember { mutableFloatStateOf(0.6f) }; var y by remember { mutableFloatStateOf(0.85f) }; var w by remember { mutableFloatStateOf(0.3f) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Draw your signature") }, text = {
        Column {
            Canvas(Modifier.fillMaxWidth().height(160.dp).background(Color.White).onSizeChangedCompat { size = it }.pointerInput(Unit) {
                detectDragGestures(onDragStart = { current = listOf(it) }, onDragEnd = { strokes += current; current = emptyList() }) { ch, _ -> current = current + ch.position }
            }) {
                (strokes + listOf(current)).forEach { s -> for (k in 1 until s.size) drawLine(Color.Black, s[k - 1], s[k], 4f, StrokeCap.Round) }
                drawRect(Color.LightGray, style = Stroke(1f))
            }
            TextButton(onClick = { strokes.clear() }) { Text("Clear") }
            Text("Position across"); Slider(x, { x = it }, valueRange = 0f..0.8f)
            Text("Position down"); Slider(y, { y = it }, valueRange = 0.1f..1f)
            Text("Width"); Slider(w, { w = it }, valueRange = 0.1f..0.6f)
        }
    }, confirmButton = { TextButton(enabled = strokes.isNotEmpty(), onClick = {
        val bmp = Bitmap.createBitmap(size.width.coerceAtLeast(1), size.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp); val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.BLACK; strokeWidth = 4f; strokeCap = android.graphics.Paint.Cap.ROUND }
        strokes.forEach { s -> for (k in 1 until s.size) c.drawLine(s[k - 1].x, s[k - 1].y, s[k].x, s[k].y, p) }
        val out = java.io.ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.PNG, 100, out); onDone(out.toByteArray(), x, y, w)
    }) { Text("Place signature") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

private fun Modifier.onSizeChangedCompat(block: (androidx.compose.ui.unit.IntSize) -> Unit) = this.onSizeChanged(block)
