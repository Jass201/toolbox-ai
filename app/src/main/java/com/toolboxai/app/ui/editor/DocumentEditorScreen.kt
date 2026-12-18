package com.toolboxai.app.ui.editor

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.FormatAlignLeft
import androidx.compose.material.icons.automirrored.outlined.FormatAlignRight
import androidx.compose.material.icons.automirrored.outlined.FormatListBulleted
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.toolboxai.app.docs.*
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.engine.ops.DocLoader
import com.toolboxai.app.ui.Nav
import com.toolboxai.app.ui.common.*
import com.toolboxai.app.ui.theme.MonoStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Block-based word processor. Formatting (bold/italic/underline/link) applies per paragraph while
 * editing; inline runs imported from DOCX are preserved until that paragraph's text is edited.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocumentEditorScreen(nav: Nav, source: Uri?) {
    val ctx = LocalContext.current
    val store = remember { EditorStore(ctx, "doc", RichDocument.serializer()) }
    val id = remember(source) { store.idFor(source) }
    var doc by remember { mutableStateOf<RichDocument?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var sel by remember { mutableIntStateOf(0) }
    val undo = remember { mutableStateListOf<RichDocument>() }; val redo = remember { mutableStateListOf<RichDocument>() }
    var savedAt by remember { mutableLongStateOf(0L) }
    var dirty by remember { mutableStateOf(false) }
    var pageDialog by remember { mutableStateOf(false) }
    var linkDialog by remember { mutableStateOf(false) }
    var historyDialog by remember { mutableStateOf(false) }
    var confirmOverwrite by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val saveAs = rememberSaveAs()

    LaunchedEffect(source) {
        doc = withContext(Dispatchers.IO) { store.load(id) ?: runCatching { source?.let { DocLoader.document(ctx, it) } ?: RichDocument() }.getOrElse { error = it.message; null } }
    }
    LaunchedEffect(doc) { if (dirty) { delay(1500); doc?.let { d -> withContext(Dispatchers.IO) { store.save(id, d) }; savedAt = System.currentTimeMillis(); dirty = false } } }

    fun edit(t: (RichDocument) -> RichDocument) { val d = doc ?: return; undo.add(d); if (undo.size > 100) undo.removeAt(0); redo.clear(); doc = t(d); dirty = true }
    fun editBlock(i: Int, t: (Block) -> Block) = edit { d -> d.copy(blocks = d.blocks.toMutableList().also { it[i] = t(it[i]) }) }
    fun insertAfter(b: Block) = edit { d -> d.copy(blocks = d.blocks.toMutableList().also { it.add((sel + 1).coerceAtMost(it.size), b) }) }.also { sel += 1 }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        u?.let { runCatching { ctx.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }; insertAfter(Block(type = BlockType.IMAGE, runs = emptyList(), imageUri = it.toString())) }
    }

    fun export(ext: String): Uri? {
        val d = doc ?: return null
        val f = store.outputFile("${d.title.ifBlank { "document" }}.$ext")
        f.outputStream().use { if (ext == "pdf") OfficeWriter.writeDocumentPdf(ctx, d, it) else OfficeWriter.writeDocx(d, it) }
        return store.share(f)
    }

    Scaffold(topBar = {
        TopAppBar(title = {
            val d = doc
            if (d != null) BasicTextField(d.title, { v -> edit { it.copy(title = v) } }, singleLine = true, textStyle = MaterialTheme.typography.titleLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary))
        }, navigationIcon = { IconButton(onClick = { nav.back() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
            actions = {
                Text(if (dirty) "Saving…" else if (savedAt > 0) "Saved" else "", style = MaterialTheme.typography.labelSmall)
                IconButton(enabled = undo.isNotEmpty(), onClick = { redo.add(doc!!); doc = undo.removeAt(undo.lastIndex); dirty = true }) { Icon(Icons.Outlined.Undo, "Undo") }
                IconButton(enabled = redo.isNotEmpty(), onClick = { undo.add(doc!!); doc = redo.removeAt(redo.lastIndex); dirty = true }) { Icon(Icons.Outlined.Redo, "Redo") }
                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "More") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text("Export as DOCX") }, onClick = { menu = false; export("docx")?.let(saveAs) })
                    DropdownMenuItem(text = { Text("Export as PDF") }, onClick = { menu = false; export("pdf")?.let(saveAs) })
                    DropdownMenuItem(text = { Text("Share as PDF") }, onClick = { menu = false; export("pdf")?.let { shareFiles(ctx, listOf(it)) } })
                    DropdownMenuItem(text = { Text("Page settings") }, onClick = { menu = false; pageDialog = true })
                    DropdownMenuItem(text = { Text("Version history") }, onClick = { menu = false; historyDialog = true })
                    if (source != null && FileIO.extension(FileIO.info(ctx, source).name) == "docx") DropdownMenuItem(text = { Text("Overwrite original DOCX…") }, onClick = { menu = false; confirmOverwrite = true })
                }
            })
    }, bottomBar = {
        val d = doc
        if (d != null && d.blocks.isNotEmpty()) {
            val b = d.blocks[sel.coerceIn(0, d.blocks.lastIndex)]
            Surface(tonalElevation = 3.dp) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    var typeMenu by remember { mutableStateOf(false) }
                    TextButton(onClick = { typeMenu = true }) { Text(b.type.name.lowercase().replaceFirstChar(Char::uppercase)) }
                    DropdownMenu(typeMenu, { typeMenu = false }) {
                        listOf(BlockType.PARAGRAPH, BlockType.H1, BlockType.H2, BlockType.H3, BlockType.BULLET, BlockType.NUMBERED, BlockType.QUOTE, BlockType.CODE).forEach { t ->
                            DropdownMenuItem(text = { Text(t.name.lowercase().replaceFirstChar(Char::uppercase)) }, onClick = { editBlock(sel) { it.copy(type = t) }; typeMenu = false })
                        }
                    }
                    val allBold = b.runs.isNotEmpty() && b.runs.all { it.bold }; val allItalic = b.runs.isNotEmpty() && b.runs.all { it.italic }; val allU = b.runs.isNotEmpty() && b.runs.all { it.underline }
                    IconToggleButton(allBold, { v -> editBlock(sel) { it.copy(runs = it.runs.map { r -> r.copy(bold = v) }) } }) { Icon(Icons.Outlined.FormatBold, "Bold") }
                    IconToggleButton(allItalic, { v -> editBlock(sel) { it.copy(runs = it.runs.map { r -> r.copy(italic = v) }) } }) { Icon(Icons.Outlined.FormatItalic, "Italic") }
                    IconToggleButton(allU, { v -> editBlock(sel) { it.copy(runs = it.runs.map { r -> r.copy(underline = v) }) } }) { Icon(Icons.Outlined.FormatUnderlined, "Underline") }
                    IconButton(onClick = { editBlock(sel) { it.copy(align = Align.entries[(it.align.ordinal + 1) % Align.entries.size]) } }) {
                        Icon(when (b.align) { Align.CENTER -> Icons.Outlined.FormatAlignCenter; Align.END -> Icons.AutoMirrored.Outlined.FormatAlignRight; Align.JUSTIFY -> Icons.Outlined.FormatAlignJustify; else -> Icons.AutoMirrored.Outlined.FormatAlignLeft }, "Alignment")
                    }
                    IconButton(onClick = { editBlock(sel) { it.copy(type = if (it.type == BlockType.BULLET) BlockType.PARAGRAPH else BlockType.BULLET) } }) { Icon(Icons.AutoMirrored.Outlined.FormatListBulleted, "Bullets") }
                    IconButton(onClick = { linkDialog = true }) { Icon(Icons.Outlined.Link, "Link") }
                    IconButton(onClick = { insertAfter(Block(type = BlockType.TABLE, runs = emptyList(), rows = List(3) { List(3) { "" } })) }) { Icon(Icons.Outlined.TableChart, "Insert table") }
                    IconButton(onClick = { imagePicker.launch(arrayOf("image/*")) }) { Icon(Icons.Outlined.Image, "Insert image") }
                    IconButton(onClick = { insertAfter(Block(type = BlockType.PAGE_BREAK, runs = emptyList())) }) { Icon(Icons.Outlined.InsertPageBreak, "Page break") }
                    IconButton(onClick = { if (d.blocks.size > 1) edit { dd -> dd.copy(blocks = dd.blocks.toMutableList().also { it.removeAt(sel) }) }.also { sel = (sel - 1).coerceAtLeast(0) } }) { Icon(Icons.Outlined.DeleteOutline, "Delete block") }
                }
            }
        }
    }) { pad ->
        val d = doc
        when {
            error != null -> EmptyState(Icons.Outlined.ErrorOutline, "Couldn't open document", error!!, Modifier.padding(pad))
            d == null -> Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else -> LazyColumn(Modifier.padding(pad).fillMaxSize(), contentPadding = PaddingValues(20.dp, 12.dp, 20.dp, 120.dp)) {
                itemsIndexed(d.blocks, key = { _, b -> b.id }) { i, b ->
                    val selected = i == sel
                    Surface(Modifier.fillMaxWidth().padding(vertical = 2.dp).clickable { sel = i }, shape = MaterialTheme.shapes.small,
                        border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null) {
                        Box(Modifier.padding(6.dp)) { BlockEditor(b, i, d, onFocus = { sel = i }, onChange = { nb -> editBlock(i) { nb } }, onEnter = { insertAfter(Block(type = if (b.type in setOf(BlockType.BULLET, BlockType.NUMBERED)) b.type else BlockType.PARAGRAPH)) }) }
                    }
                }
                item { TextButton(onClick = { sel = d.blocks.lastIndex; insertAfter(Block()) }) { Icon(Icons.Outlined.Add, null); Text("Add paragraph") } }
            }
        }
    }

    if (pageDialog) doc?.let { d ->
        var size by remember { mutableStateOf(d.page.size) }; var margin by remember { mutableFloatStateOf(d.page.marginMm.toFloat()) }; var land by remember { mutableStateOf(d.page.landscape) }
        AlertDialog(onDismissRequest = { pageDialog = false }, title = { Text("Page settings") }, text = {
            Column { Row { listOf("A4", "Letter", "Legal", "A5").forEach { s -> FilterChip(size == s, { size = s }, { Text(s) }, Modifier.padding(end = 6.dp)) } }
                Text("Margins: ${margin.toInt()} mm"); Slider(margin, { margin = it }, valueRange = 5f..50f)
                Row(verticalAlignment = Alignment.CenterVertically) { Text("Landscape", Modifier.weight(1f)); Switch(land, { land = it }) } }
        }, confirmButton = { TextButton(onClick = { edit { it.copy(page = PageSetup(size, margin.toInt(), land)) }; pageDialog = false }) { Text("Apply") } })
    }
    if (linkDialog) doc?.let { d ->
        var url by remember { mutableStateOf(d.blocks[sel].runs.firstOrNull()?.link ?: "https://") }
        AlertDialog(onDismissRequest = { linkDialog = false }, title = { Text("Link this paragraph") }, text = { OutlinedTextField(url, { url = it }, singleLine = true) },
            confirmButton = { TextButton(onClick = { editBlock(sel) { it.copy(runs = it.runs.map { r -> r.copy(link = url.takeIf { u -> u.startsWith("http") || u.startsWith("mailto:") }) }) }; linkDialog = false }) { Text("Apply") } },
            dismissButton = { TextButton(onClick = { editBlock(sel) { it.copy(runs = it.runs.map { r -> r.copy(link = null) }) }; linkDialog = false }) { Text("Remove link") } })
    }
    if (historyDialog) {
        val versions = remember { store.history(id) }
        AlertDialog(onDismissRequest = { historyDialog = false }, title = { Text("Version history") }, confirmButton = { TextButton(onClick = { historyDialog = false }) { Text("Close") } }, text = {
            if (versions.isEmpty()) Text("Earlier versions appear here as you edit (one snapshot every few minutes).")
            else LazyColumn { itemsIndexed(versions) { _, (t, get) -> ListItem(headlineContent = { Text(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(t))) },
                trailingContent = { TextButton(onClick = { get()?.let { v -> edit { v } }; historyDialog = false }) { Text("Restore") } }) } }
        })
    }
    if (confirmOverwrite && source != null) ConfirmDialog("Overwrite original?", "The original DOCX will be replaced. Images and advanced formatting from the original that this editor doesn't support will be lost.", "Overwrite", true, {
        confirmOverwrite = false
        runCatching { ctx.contentResolver.openOutputStream(source, "wt")!!.use { OfficeWriter.writeDocx(doc!!, it) } }.onSuccess { ctx.toast("Original updated") }.onFailure { ctx.toast("Couldn't write: ${it.message}") }
    }, { confirmOverwrite = false })
}

@Composable
private fun BlockEditor(b: Block, index: Int, doc: RichDocument, onFocus: () -> Unit, onChange: (Block) -> Unit, onEnter: () -> Unit) {
    when (b.type) {
        BlockType.PAGE_BREAK -> Row(verticalAlignment = Alignment.CenterVertically) { HorizontalDivider(Modifier.weight(1f)); Text(" page break ", style = MaterialTheme.typography.labelSmall); HorizontalDivider(Modifier.weight(1f)) }
        BlockType.IMAGE -> Column {
            AsyncImage(b.imageUri?.let(Uri::parse), null, Modifier.fillMaxWidth(b.imageWidthPct / 100f).align(Alignment.CenterHorizontally))
            Slider(b.imageWidthPct.toFloat(), { onChange(b.copy(imageWidthPct = it.toInt())) }, valueRange = 20f..100f)
        }
        BlockType.TABLE -> Column {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                Column {
                    b.rows.forEachIndexed { r, row -> Row { row.forEachIndexed { c, cell ->
                        OutlinedTextField(cell, { v -> onChange(b.copy(rows = b.rows.mapIndexed { rr, rw -> if (rr == r) rw.mapIndexed { cc, x -> if (cc == c) v else x } else rw })) },
                            Modifier.width(130.dp).padding(1.dp), textStyle = MaterialTheme.typography.bodySmall, singleLine = false)
                    } } }
                }
            }
            Row {
                TextButton(onClick = { onChange(b.copy(rows = b.rows + listOf(List(b.rows.firstOrNull()?.size ?: 1) { "" }))) }) { Text("+ Row") }
                TextButton(onClick = { onChange(b.copy(rows = b.rows.map { it + "" })) }) { Text("+ Column") }
                TextButton(enabled = b.rows.size > 1, onClick = { onChange(b.copy(rows = b.rows.dropLast(1))) }) { Text("− Row") }
                TextButton(enabled = (b.rows.firstOrNull()?.size ?: 0) > 1, onClick = { onChange(b.copy(rows = b.rows.map { it.dropLast(1) })) }) { Text("− Column") }
            }
        }
        else -> {
            val first = b.runs.firstOrNull() ?: Run("")
            val numberedIndex = if (b.type == BlockType.NUMBERED) doc.blocks.take(index + 1).takeLastWhile { it.type == BlockType.NUMBERED }.size else 0
            val base = when (b.type) { BlockType.H1 -> MaterialTheme.typography.headlineSmall; BlockType.H2 -> MaterialTheme.typography.titleLarge; BlockType.H3 -> MaterialTheme.typography.titleMedium; BlockType.CODE -> MonoStyle; else -> MaterialTheme.typography.bodyLarge }
            val style: TextStyle = base.copy(
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = if (first.bold) FontWeight.Bold else base.fontWeight, fontStyle = if (first.italic || b.type == BlockType.QUOTE) FontStyle.Italic else null,
                textDecoration = if (first.underline || first.link != null) TextDecoration.Underline else null,
                textAlign = when (b.align) { Align.CENTER -> TextAlign.Center; Align.END -> TextAlign.End; Align.JUSTIFY -> TextAlign.Justify; else -> TextAlign.Start })
            Row {
                when (b.type) { BlockType.BULLET -> Text("•  ", style = style); BlockType.NUMBERED -> Text("$numberedIndex.  ", style = style); BlockType.QUOTE -> Text("▍ ", style = style); else -> {} }
                BasicTextField(b.text, { v ->
                    if (v.endsWith("\n") && b.type != BlockType.CODE && v.count { it == '\n' } > b.text.count { it == '\n' }) { onChange(b.copy(runs = listOf(first.copy(text = v.dropLast(1))))); onEnter() }
                    else onChange(b.copy(runs = if (b.runs.size > 1 && v == b.text) b.runs else listOf(first.copy(text = v))))
                }, textStyle = style, cursorBrush = SolidColor(MaterialTheme.colorScheme.primary), modifier = Modifier.weight(1f).onFocusSelect(onFocus),
                    decorationBox = { inner -> if (b.text.isEmpty()) Text(if (b.type == BlockType.PARAGRAPH) "Type here…" else b.type.name.lowercase(), style = style.copy(color = MaterialTheme.colorScheme.outline)); inner() })
            }
        }
    }
}

private fun Modifier.onFocusSelect(onFocus: () -> Unit): Modifier = this.onFocusChanged { if (it.isFocused) onFocus() }
