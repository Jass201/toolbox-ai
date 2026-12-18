package com.toolboxai.app.ui.editor

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.toolboxai.app.docs.*
import com.toolboxai.app.engine.ops.DocLoader
import com.toolboxai.app.ui.Nav
import com.toolboxai.app.ui.common.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val palette = listOf(0xFFFFFFFF, 0xFF1C1B20, 0xFF5B4BC4, 0xFF2F6A8F, 0xFFE5DEFF, 0xFFFFF4D6, 0xFFE8F5E9, 0xFFB3261E)

@Composable
private fun SlideImage(s: Slide, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val bmp = remember(s) { Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888).also { OfficeWriter.drawSlide(ctx, s, android.graphics.Canvas(it), 960f, 540f) } }
    Image(bmp.asImageBitmap(), null, modifier.aspectRatio(16f / 9f), contentScale = ContentScale.Fit)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PresentationEditorScreen(nav: Nav, source: Uri?) {
    val ctx = LocalContext.current
    val store = remember { EditorStore(ctx, "slides", Presentation.serializer()) }
    val id = remember(source) { store.idFor(source) }
    var p by remember { mutableStateOf<Presentation?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var sel by remember { mutableIntStateOf(0) }
    var dirty by remember { mutableStateOf(false) }
    var presenting by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val undo = remember { mutableStateListOf<Presentation>() }
    val saveAs = rememberSaveAs()

    LaunchedEffect(source) { p = withContext(Dispatchers.IO) { store.load(id) ?: runCatching { source?.let { DocLoader.presentation(ctx, it) } ?: Presentation() }.getOrElse { error = it.message; null } } }
    LaunchedEffect(p) { if (dirty) { delay(1200); p?.let { v -> withContext(Dispatchers.IO) { store.save(id, v) } }; dirty = false } }

    fun edit(t: (Presentation) -> Presentation) { val v = p ?: return; undo.add(v); if (undo.size > 80) undo.removeAt(0); p = t(v); dirty = true }
    fun editSlide(t: (Slide) -> Slide) = edit { v -> v.copy(slides = v.slides.toMutableList().also { it[sel] = t(it[sel]) }) }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        u?.let { runCatching { ctx.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }; editSlide { s -> s.copy(imageUri = it.toString(), layout = SlideLayout.IMAGE_CAPTION) } }
    }
    fun exportPdf(): Uri? { val v = p ?: return null; val f = store.outputFile("${v.title.ifBlank { "presentation" }}.pdf"); f.outputStream().use { OfficeWriter.writePresentationPdf(ctx, v, it) }; return store.share(f) }

    Scaffold(topBar = {
        TopAppBar(title = { Text(p?.title ?: "Presentation", maxLines = 1) }, navigationIcon = { IconButton(onClick = { nav.back() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
            actions = {
                Text(if (dirty) "Saving…" else "Saved", style = MaterialTheme.typography.labelSmall)
                IconButton(enabled = undo.isNotEmpty(), onClick = { p = undo.removeAt(undo.lastIndex); dirty = true }) { Icon(Icons.Outlined.Undo, "Undo") }
                IconButton(onClick = { presenting = true }) { Icon(Icons.Outlined.Slideshow, "Present") }
                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "More") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text("Export as PDF") }, onClick = { menu = false; exportPdf()?.let(saveAs) })
                    DropdownMenuItem(text = { Text("Share as PDF") }, onClick = { menu = false; exportPdf()?.let { shareFiles(ctx, listOf(it)) } })
                    DropdownMenuItem(text = { Text("Export as PPTX (not available yet)") }, enabled = false, onClick = {})
                }
            })
    }) { pad ->
        val v = p
        if (error != null) { EmptyState(Icons.Outlined.ErrorOutline, "Couldn't open", error!!, Modifier.padding(pad)); return@Scaffold }
        if (v == null) { Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Scaffold }
        sel = sel.coerceIn(0, v.slides.lastIndex)
        val s = v.slides[sel]
        Column(Modifier.padding(pad).fillMaxSize()) {
            LazyRow(contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(v.slides, key = { _, x -> x.id }) { i, x ->
                    OutlinedCard(Modifier.width(120.dp).clickable { sel = i }, border = BorderStroke(if (i == sel) 2.dp else 1.dp, if (i == sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)) {
                        SlideImage(x, Modifier.fillMaxWidth()); Text("${i + 1}", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(4.dp))
                    }
                }
                item { OutlinedButton(onClick = { edit { it.copy(slides = it.slides.toMutableList().also { l -> l.add(sel + 1, Slide()) }) }; sel += 1 }, Modifier.height(68.dp)) { Icon(Icons.Outlined.Add, "Add slide") } }
            }
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ElevatedCard { SlideImage(s, Modifier.fillMaxWidth()) }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SlideLayout.entries.forEach { l -> FilterChip(s.layout == l, { editSlide { it.copy(layout = l) } }, { Text(l.name.lowercase().replace('_', ' ')) }) }
                }
                OutlinedTextField(s.title, { t -> editSlide { it.copy(title = t) } }, label = { Text("Title") }, modifier = Modifier.fillMaxWidth())
                if (s.layout != SlideLayout.IMAGE_CAPTION) OutlinedTextField(s.body, { t -> editSlide { it.copy(body = t) } }, label = { Text(if (s.layout == SlideLayout.TITLE) "Subtitle" else "Bullet points (one per line)") }, minLines = 3, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { imagePicker.launch(arrayOf("image/*")) }) { Icon(Icons.Outlined.Image, null); Text(" Image") }
                    OutlinedButton(onClick = { editSlide { it.copy(shapes = it.shapes + SlideShape("rect", 70f, 70f, 20f, 18f)) } }) { Text("▭ Shape") }
                    OutlinedButton(onClick = { editSlide { it.copy(shapes = it.shapes + SlideShape("ellipse", 75f, 8f, 14f, 22f, 0xFF2F6A8F)) } }) { Text("◯ Circle") }
                    OutlinedButton(onClick = { editSlide { it.copy(shapes = it.shapes + SlideShape("line", 7f, 30f, 86f, 1f, 0xFF79757F)) } }) { Text("— Line") }
                }
                if (s.shapes.isNotEmpty()) TextButton(onClick = { editSlide { it.copy(shapes = it.shapes.dropLast(1)) } }) { Text("Remove last shape") }
                Text("Background", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    palette.forEach { c -> Box(Modifier.size(32.dp).clip(CircleShape).background(Color(c)).clickable { editSlide { it.copy(background = c) } }
                        .then(if (s.background == c) Modifier.background(Color.Transparent) else Modifier)) {
                        if (s.background == c) Icon(Icons.Outlined.Check, null, Modifier.align(Alignment.Center), tint = if (c == 0xFFFFFFFF || c == 0xFFE5DEFF || c == 0xFFFFF4D6 || c == 0xFFE8F5E9) Color.Black else Color.White)
                    } }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = sel > 0, onClick = { edit { it.copy(slides = it.slides.toMutableList().also { l -> l.add(sel - 1, l.removeAt(sel)) }) }; sel -= 1 }) { Text("Move left") }
                    OutlinedButton(enabled = sel < v.slides.lastIndex, onClick = { edit { it.copy(slides = it.slides.toMutableList().also { l -> l.add(sel + 1, l.removeAt(sel)) }) }; sel += 1 }) { Text("Move right") }
                    OutlinedButton(onClick = { edit { it.copy(slides = it.slides.toMutableList().also { l -> l.add(sel + 1, s.copy(id = java.util.UUID.randomUUID().toString())) }) } }) { Text("Duplicate") }
                    OutlinedButton(enabled = v.slides.size > 1, onClick = { edit { it.copy(slides = it.slides.filterIndexed { i, _ -> i != sel }) }; sel = (sel - 1).coerceAtLeast(0) }) { Text("Delete") }
                }
            }
        }
    }
    if (presenting) p?.let { v ->
        Dialog(onDismissRequest = { presenting = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            val pager = rememberPagerState(initialPage = sel) { v.slides.size }
            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                HorizontalPager(pager) { i -> SlideImage(v.slides[i], Modifier.fillMaxWidth()) }
                Text("${pager.currentPage + 1} / ${v.slides.size}", color = Color.White, modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp))
                IconButton(onClick = { presenting = false }, Modifier.align(Alignment.TopEnd)) { Icon(Icons.Outlined.Close, "Exit", tint = Color.White) }
            }
        }
    }
}
