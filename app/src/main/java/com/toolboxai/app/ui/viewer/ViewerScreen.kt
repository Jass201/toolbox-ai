package com.toolboxai.app.ui.viewer

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.toolboxai.app.docs.*
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.engine.SupportLevel
import com.toolboxai.app.engine.ops.DevFunctions
import com.toolboxai.app.engine.ops.DocLoader
import com.toolboxai.app.ui.Nav
import com.toolboxai.app.ui.common.*
import com.toolboxai.app.ui.theme.MonoStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.zip.ZipInputStream

private val textExt = setOf("txt", "md", "markdown", "json", "xml", "html", "htm", "css", "js", "ts", "tsx", "py", "kt", "kts", "java", "yml", "yaml", "toml", "ini", "log", "gradle", "sh", "sql", "csv_raw")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ViewerScreen(nav: Nav, uri: Uri) {
    val ctx = LocalContext.current
    val info = remember(uri) { runCatching { FileIO.info(ctx, uri) }.getOrNull() }
    val name = info?.name ?: "File"
    val ext = FileIO.extension(name)
    val mime = info?.mime ?: ""
    val support = FormatSupport.of(name)
    val saveAs = rememberSaveAs()

    Scaffold(topBar = {
        TopAppBar(title = { Column { Text(name, maxLines = 1); Text(humanSize(info?.size ?: -1), style = MaterialTheme.typography.labelSmall) } },
            navigationIcon = { IconButton(onClick = { nav.back() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
            actions = {
                when (ext) {
                    "pdf" -> IconButton(onClick = { nav.pdfEditor(uri) }) { Icon(Icons.Outlined.EditNote, "Edit PDF") }
                    "docx", "odt", "txt", "rtf" -> if (ext != "txt") IconButton(onClick = { nav.docEditor(uri) }) { Icon(Icons.Outlined.Edit, "Edit") }
                    "xlsx", "ods", "csv" -> IconButton(onClick = { nav.sheetEditor(uri) }) { Icon(Icons.Outlined.Edit, "Edit") }
                    "pptx", "odp" -> IconButton(onClick = { nav.slidesEditor(uri) }) { Icon(Icons.Outlined.Edit, "Edit") }
                }
                IconButton(onClick = { shareFiles(ctx, listOf(uri)) }) { Icon(Icons.Outlined.Share, "Share") }
                IconButton(onClick = { saveAs(uri) }) { Icon(Icons.Outlined.SaveAlt, "Save a copy") }
                IconButton(onClick = { openExternally(ctx, uri, mime) }) { Icon(Icons.Outlined.OpenInNew, "Open with") }
            })
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            support?.let { s -> if (s.view != SupportLevel.SUPPORTED || s.note.isNotBlank()) Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    StatusChip(when (s.view) { SupportLevel.SUPPORTED -> "Full support"; SupportLevel.PARTIAL -> "Partial support"; else -> "Not supported" },
                        when (s.view) { SupportLevel.SUPPORTED -> "ok"; SupportLevel.PARTIAL -> "warn"; else -> "error" })
                    Text(s.note, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 8.dp))
                }
            } }
            Box(Modifier.weight(1f)) {
                when {
                    ext == "pdf" -> PdfView(uri)
                    mime.startsWith("image/") || ext in setOf("jpg", "jpeg", "png", "webp", "gif", "svg") -> ZoomImage(uri)
                    mime.startsWith("audio/") || mime.startsWith("video/") || ext in setOf("mp3", "wav", "flac", "aac", "ogg", "m4a", "mp4", "mkv", "mov", "webm") -> MediaPlayerView(uri)
                    ext in setOf("docx", "odt", "rtf") -> Loaded(uri, { DocLoader.document(ctx, uri) }) { RichDocView(it) }
                    ext in setOf("xlsx", "ods", "csv", "tsv") -> Loaded(uri, { DocLoader.workbook(ctx, uri) }) { wb -> WorkbookView(wb) }
                    ext in setOf("pptx", "odp") -> Loaded(uri, { DocLoader.presentation(ctx, uri) }) { p -> SlidesView(p) }
                    ext in setOf("zip", "jar", "apk", "tar", "gz", "tgz") -> ArchiveView(uri, ext, nav)
                    ext in textExt || mime.startsWith("text/") || mime == "application/json" -> TextEditorView(uri, ext)
                    else -> EmptyState(Icons.Outlined.HelpOutline, "Can't show this file here",
                        support?.note?.ifBlank { null } ?: "There's no built-in viewer for .$ext files yet.") {
                        Button(onClick = { openExternally(ctx, uri, mime) }) { Text("Open with another app") }
                    }
                }
            }
        }
    }
}

@Composable
private fun <T> Loaded(key: Any, load: suspend () -> T, content: @Composable (T) -> Unit) {
    var result by remember(key) { mutableStateOf<Result<T>?>(null) }
    LaunchedEffect(key) { result = withContext(Dispatchers.IO) { runCatching { load() } } }
    when (val r = result) {
        null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        else -> r.fold({ content(it) }, { EmptyState(Icons.Outlined.ErrorOutline, "Couldn't open this file", it.message ?: "Unknown error") })
    }
}

@Composable
fun PdfView(uri: Uri) {
    val ctx = LocalContext.current
    val widthPx = ctx.resources.displayMetrics.widthPixels
    val renderer = remember(uri) { runCatching { ctx.contentResolver.openFileDescriptor(uri, "r")?.let { PdfRenderer(it) } }.getOrNull() }
    DisposableEffect(renderer) { onDispose { runCatching { renderer?.close() } } }
    if (renderer == null) { EmptyState(Icons.Outlined.Lock, "Can't open this PDF", "It may be damaged or password-protected."); return }
    var scale by remember { mutableFloatStateOf(1f) }
    val state = rememberTransformableState { z, _, _ -> scale = (scale * z).coerceIn(1f, 4f) }
    LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerHighest).transformable(state)
        .graphicsLayer(scaleX = scale, scaleY = scale), contentPadding = PaddingValues(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(renderer.pageCount) { i ->
            var bmp by remember(i) { mutableStateOf<Bitmap?>(null) }
            LaunchedEffect(i) {
                bmp = withContext(Dispatchers.IO) {
                    synchronized(renderer) {
                        renderer.openPage(i).use { p ->
                            val w = (widthPx * 1.5f).toInt().coerceAtMost(2400); val h = (w.toFloat() * p.height / p.width).toInt()
                            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE); p.render(this, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
                        }
                    }
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                bmp?.let { Image(it.asImageBitmap(), "Page ${i + 1}", Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth) }
                    ?: Box(Modifier.fillMaxWidth().aspectRatio(0.707f).background(androidx.compose.ui.graphics.Color.White))
                Text("${i + 1} / ${renderer.pageCount}", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun ZoomImage(uri: Uri) {
    var scale by remember { mutableFloatStateOf(1f) }; var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val state = rememberTransformableState { z, pan, _ -> scale = (scale * z).coerceIn(1f, 8f); offset += pan }
    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black).transformable(state), contentAlignment = Alignment.Center) {
        AsyncImage(uri, null, Modifier.fillMaxSize().graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y), contentScale = ContentScale.Fit)
    }
}

@Composable
private fun MediaPlayerView(uri: Uri) {
    val ctx = LocalContext.current
    val player = remember(uri) { ExoPlayer.Builder(ctx).build().apply { setMediaItem(MediaItem.fromUri(uri)); prepare() } }
    DisposableEffect(player) { onDispose { player.release() } }
    AndroidView(factory = { PlayerView(it).apply { this.player = player } }, modifier = Modifier.fillMaxSize())
}

@Composable
fun RichDocView(doc: RichDocument) {
    val numbers = remember(doc) { var n = 0; doc.blocks.map { b -> if (b.type == BlockType.NUMBERED) ++n else { n = 0; 0 } } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(doc.blocks.size) { i ->
            val b = doc.blocks[i]
            SelectionContainer {
                when (b.type) {
                    BlockType.TABLE -> DataTable(emptyList(), b.rows)
                    BlockType.PAGE_BREAK -> HorizontalDivider()
                    BlockType.IMAGE -> b.imageUri?.let { AsyncImage(Uri.parse(it), null, Modifier.fillMaxWidth()) }
                    else -> Text(runsToAnnotated(b.runs, prefix = when (b.type) { BlockType.BULLET -> "•  "; BlockType.NUMBERED -> "${numbers[i]}.  "; else -> "" }),
                        style = when (b.type) { BlockType.H1 -> MaterialTheme.typography.headlineSmall; BlockType.H2 -> MaterialTheme.typography.titleLarge; BlockType.H3 -> MaterialTheme.typography.titleMedium
                            BlockType.CODE -> MonoStyle; else -> MaterialTheme.typography.bodyLarge },
                        fontStyle = if (b.type == BlockType.QUOTE) FontStyle.Italic else null,
                        textAlign = when (b.align) { Align.CENTER -> androidx.compose.ui.text.style.TextAlign.Center; Align.END -> androidx.compose.ui.text.style.TextAlign.End; Align.JUSTIFY -> androidx.compose.ui.text.style.TextAlign.Justify; else -> null },
                        modifier = Modifier.fillMaxWidth().padding(start = if (b.type == BlockType.QUOTE) 16.dp else 0.dp))
                }
            }
        }
    }
}

fun runsToAnnotated(runs: List<Run>, prefix: String = "") = androidx.compose.ui.text.buildAnnotatedString {
    append(prefix)
    runs.forEach { r ->
        pushStyle(androidx.compose.ui.text.SpanStyle(fontWeight = if (r.bold) FontWeight.Bold else null, fontStyle = if (r.italic) FontStyle.Italic else null,
            textDecoration = if (r.underline || r.link != null) androidx.compose.ui.text.style.TextDecoration.Underline else null))
        append(r.text); pop()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkbookView(wb: Workbook) {
    var tab by remember { mutableIntStateOf(0) }
    Column {
        if (wb.sheets.size > 1) PrimaryScrollableTabRow(selectedTabIndex = tab) { wb.sheets.forEachIndexed { i, s -> Tab(tab == i, { tab = i }, text = { Text(s.name) }) } }
        val rows = remember(tab) { Csv.fromSheet(wb.sheets[tab]) }
        val cols = rows.maxOfOrNull { it.size } ?: 0
        Column(Modifier.verticalScroll(rememberScrollState())) { DataTable((0 until cols).map { CellRef.colName(it) }, rows, maxRows = 2000) }
    }
}

@Composable
private fun SlidesView(p: Presentation) {
    val ctx = LocalContext.current
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(p.slides.size) { i ->
            val s = p.slides[i]
            val bmp = remember(s) { Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888).also { OfficeWriter.drawSlide(ctx, s, android.graphics.Canvas(it), 960f, 540f) } }
            ElevatedCard { Image(bmp.asImageBitmap(), "Slide ${i + 1}", Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth) }
        }
    }
}

@Composable
private fun ArchiveView(uri: Uri, ext: String, nav: Nav) {
    val ctx = LocalContext.current
    var entries by remember { mutableStateOf<List<Pair<String, Long>>?>(null) }
    LaunchedEffect(uri) {
        entries = withContext(Dispatchers.IO) {
            runCatching {
                if (ext in setOf("zip", "jar", "apk")) ZipInputStream(FileIO.open(ctx, uri).buffered()).use { z ->
                    generateSequence { z.nextEntry }.take(5000).map { it.name to it.size }.toList()
                } else listOf("Use the Extract archive tool to list and extract .$ext contents" to -1L)
            }.getOrElse { listOf("Couldn't read archive: ${it.message}" to -1L) }
        }
    }
    Column {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { nav.tool("builtin.archive.extract") }) { Text("Extract safely…") }
            Text("${entries?.size ?: 0} entries", Modifier.align(Alignment.CenterVertically))
        }
        LazyColumn { items(entries ?: emptyList()) { (n, s) -> ListItem(headlineContent = { Text(n) }, supportingContent = { if (s >= 0) Text(humanSize(s)) }) } }
    }
}

/** Text/code editor: originals are preserved; overwrite requires confirmation. */
@Composable
private fun TextEditorView(uri: Uri, ext: String) {
    val ctx = LocalContext.current
    var original by remember { mutableStateOf<String?>(null) }
    var text by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf(false) }
    var confirmOverwrite by remember { mutableStateOf(false) }
    val undo = remember { ArrayDeque<String>() }; val redo = remember { ArrayDeque<String>() }
    val saveCopy = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain")) { t ->
        if (t != null) runCatching { ctx.contentResolver.openOutputStream(t, "wt")!!.use { it.write(text.toByteArray()) } }.onSuccess { original = text; ctx.toast("Saved copy") }.onFailure { ctx.toast("Save failed") }
    }
    LaunchedEffect(uri) { withContext(Dispatchers.IO) { runCatching { FileIO.readText(ctx, uri, 3_000_000) } }.fold({ original = it; text = it }, { error = it.message }) }
    if (error != null) { EmptyState(Icons.Outlined.ErrorOutline, "Couldn't open", error!!); return }
    if (original == null) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return }
    val dirty = text != original
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(enabled = undo.isNotEmpty(), onClick = { redo.addLast(text); text = undo.removeLast() }) { Icon(Icons.Outlined.Undo, "Undo") }
            IconButton(enabled = redo.isNotEmpty(), onClick = { undo.addLast(text); text = redo.removeLast() }) { Icon(Icons.Outlined.Redo, "Redo") }
            if (ext == "json") TextButton(onClick = { runCatching { DevFunctions.formatJson(text, "2 spaces") }.onSuccess { undo.addLast(text); text = it }.onFailure { ctx.toast(it.message ?: "Invalid JSON") } }) { Text("Format") }
            if (ext == "xml") TextButton(onClick = { runCatching { DevFunctions.formatXml(text) }.onSuccess { undo.addLast(text); text = it }.onFailure { ctx.toast(it.message ?: "Invalid XML") } }) { Text("Format") }
            if (ext in setOf("md", "markdown", "html", "htm")) FilterChip(preview, { preview = !preview }, { Text("Preview") })
            Spacer(Modifier.weight(1f))
            Text(if (dirty) "Unsaved changes" else "Saved", style = MaterialTheme.typography.labelSmall, color = if (dirty) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(enabled = dirty, onClick = { saveCopy.launch(FileIO.info(ctx, uri).name) }) { Text("Save copy") }
            TextButton(enabled = dirty, onClick = { confirmOverwrite = true }) { Text("Overwrite") }
        }
        if (preview) HtmlPreview(if (ext.startsWith("htm")) text else DevFunctions.markdownToHtml(text), Modifier.fillMaxSize())
        else OutlinedTextField(text, { if (undo.size > 200) undo.removeFirst(); undo.addLast(text); redo.clear(); text = it }, textStyle = MonoStyle,
            modifier = Modifier.fillMaxSize().padding(8.dp))
    }
    if (confirmOverwrite) ConfirmDialog("Overwrite original?", "This replaces the original file's contents. Save a copy instead if you want to keep it.", "Overwrite", true, {
        confirmOverwrite = false
        runCatching { ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) } }.onSuccess { original = text; ctx.toast("Saved") }.onFailure { ctx.toast("This file is read-only. Use Save copy.") }
    }, { confirmOverwrite = false })
}
