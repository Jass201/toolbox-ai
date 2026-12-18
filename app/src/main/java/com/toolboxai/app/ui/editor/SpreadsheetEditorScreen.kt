package com.toolboxai.app.ui.editor

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.toolboxai.app.docs.*
import com.toolboxai.app.engine.ops.DocLoader
import com.toolboxai.app.ui.Nav
import com.toolboxai.app.ui.common.*
import com.toolboxai.app.ui.theme.MonoStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpreadsheetEditorScreen(nav: Nav, source: Uri?) {
    val ctx = LocalContext.current
    val store = remember { EditorStore(ctx, "sheet", Workbook.serializer()) }
    val id = remember(source) { store.idFor(source) }
    var wb by remember { mutableStateOf<Workbook?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var sheetIdx by remember { mutableIntStateOf(0) }
    var selRef by remember { mutableStateOf("A1") }
    var formula by remember { mutableStateOf("") }
    var dirty by remember { mutableStateOf(false) }
    var filterCol by remember { mutableStateOf<Int?>(null) }
    var filterText by remember { mutableStateOf("") }
    var chartCol by remember { mutableStateOf<Int?>(null) }
    var menu by remember { mutableStateOf(false) }
    var renameSheet by remember { mutableStateOf(false) }
    val undo = remember { mutableStateListOf<Workbook>() }
    val saveAs = rememberSaveAs()
    val rowsShown = 200; val colsShown = 26

    LaunchedEffect(source) { wb = withContext(Dispatchers.IO) { store.load(id) ?: runCatching { source?.let { DocLoader.workbook(ctx, it) } ?: Workbook() }.getOrElse { error = it.message; null } } }
    LaunchedEffect(wb) { if (dirty) { delay(1200); wb?.let { w -> withContext(Dispatchers.IO) { store.save(id, w) } }; dirty = false } }

    val sheet = wb?.sheets?.getOrNull(sheetIdx)
    LaunchedEffect(selRef, sheetIdx) { formula = sheet?.cells?.get(selRef) ?: "" }
    val engine = remember(sheet) { sheet?.let { FormulaEngine(it) } }

    fun update(t: (Sheet) -> Sheet) {
        val w = wb ?: return; undo.add(w); if (undo.size > 100) undo.removeAt(0)
        wb = w.copy(sheets = w.sheets.toMutableList().also { it[sheetIdx] = t(it[sheetIdx]) }); dirty = true
    }
    fun commit() = update { s -> s.copy(cells = s.cells.toMutableMap().also { if (formula.isBlank()) it.remove(selRef) else it[selRef] = formula }) }
    fun sortBy(col: Int, desc: Boolean) = update { s ->
        val grid = Csv.fromSheet(s).let { if (it.isEmpty()) return@update s else it }
        // keep raw values (formulas) while sorting by displayed values; row 1 is treated as a header
        val raw = grid.indices.map { r -> grid[0].indices.map { c -> s.cells[CellRef.of(c, r)] ?: "" } }
        val header = raw.first(); val body = raw.drop(1).zip(grid.drop(1))
        val cmp = Comparator<Pair<List<String>, List<String>>> { a, b ->
            val x = a.second.getOrElse(col) { "" }; val y = b.second.getOrElse(col) { "" }
            val xn = x.toDoubleOrNull(); val yn = y.toDoubleOrNull()
            if (xn != null && yn != null) xn.compareTo(yn) else x.compareTo(y, ignoreCase = true)
        }
        val sorted = body.sortedWith(if (desc) cmp.reversed() else cmp).map { it.first }
        val cells = HashMap<String, String>()
        (listOf(header) + sorted).forEachIndexed { r, row -> row.forEachIndexed { c, v -> if (v.isNotEmpty()) cells[CellRef.of(c, r)] = v } }
        s.copy(cells = cells)
    }
    fun export(ext: String): Uri? {
        val w = wb ?: return null
        val f = store.outputFile("${w.title.ifBlank { "spreadsheet" }}${if (ext == "csv") "_" + (sheet?.name ?: "") else ""}.$ext")
        f.outputStream().use { o -> if (ext == "csv") o.write(Csv.write(Csv.fromSheet(sheet!!)).toByteArray()) else OfficeWriter.writeXlsx(w, o) }
        return store.share(f)
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text(wb?.title ?: "Spreadsheet", maxLines = 1) }, navigationIcon = { IconButton(onClick = { nav.back() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
            actions = {
                Text(if (dirty) "Saving…" else "Saved", style = MaterialTheme.typography.labelSmall)
                IconButton(enabled = undo.isNotEmpty(), onClick = { wb = undo.removeAt(undo.lastIndex); dirty = true }) { Icon(Icons.Outlined.Undo, "Undo") }
                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "More") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text("Export XLSX") }, onClick = { menu = false; export("xlsx")?.let(saveAs) })
                    DropdownMenuItem(text = { Text("Export this sheet as CSV") }, onClick = { menu = false; export("csv")?.let(saveAs) })
                    DropdownMenuItem(text = { Text("Share XLSX") }, onClick = { menu = false; export("xlsx")?.let { shareFiles(ctx, listOf(it)) } })
                    DropdownMenuItem(text = { Text("Add sheet") }, onClick = { menu = false; wb = wb!!.copy(sheets = wb!!.sheets + Sheet("Sheet${wb!!.sheets.size + 1}")); sheetIdx = wb!!.sheets.lastIndex; dirty = true })
                    DropdownMenuItem(text = { Text("Rename sheet") }, onClick = { menu = false; renameSheet = true })
                    if ((wb?.sheets?.size ?: 0) > 1) DropdownMenuItem(text = { Text("Delete sheet") }, onClick = { menu = false; wb = wb!!.copy(sheets = wb!!.sheets.filterIndexed { i, _ -> i != sheetIdx }); sheetIdx = 0; dirty = true })
                }
            })
    }) { pad ->
        val w = wb
        if (error != null) { EmptyState(Icons.Outlined.ErrorOutline, "Couldn't open", error!!, Modifier.padding(pad)); return@Scaffold }
        if (w == null || sheet == null || engine == null) { Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Scaffold }
        val (selC, selR) = CellRef.parse(selRef) ?: (0 to 0)
        Column(Modifier.padding(pad).fillMaxSize()) {
            // Formula bar
            Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(selRef, style = MaterialTheme.typography.labelLarge, modifier = Modifier.width(52.dp))
                OutlinedTextField(formula, { formula = it }, singleLine = true, textStyle = MonoStyle, modifier = Modifier.weight(1f), placeholder = { Text("Value or =SUM(A1:A5)") })
                IconButton(onClick = { commit(); selRef = CellRef.of(selC, selR + 1) }) { Icon(Icons.Outlined.Check, "Enter") }
            }
            // Toolbar
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconToggleButton(selRef in sheet.bold, { b -> update { s -> s.copy(bold = if (b) s.bold + selRef else s.bold - selRef) } }) { Icon(Icons.Outlined.FormatBold, "Bold") }
                var fmtMenu by remember { mutableStateOf(false) }
                TextButton(onClick = { fmtMenu = true }) { Text(sheet.formats[selRef] ?: "General") }
                DropdownMenu(fmtMenu, { fmtMenu = false }) { listOf("General", "0.00", "%", "€", "$").forEach { f ->
                    DropdownMenuItem(text = { Text(f) }, onClick = { update { s -> s.copy(formats = if (f == "General") s.formats - selRef else s.formats + (selRef to f)) }; fmtMenu = false }) } }
                TextButton(onClick = { sortBy(selC, false) }) { Text("Sort A→Z") }
                TextButton(onClick = { sortBy(selC, true) }) { Text("Sort Z→A") }
                TextButton(onClick = { filterCol = if (filterCol == selC) null else selC }) { Text(if (filterCol != null) "Clear filter" else "Filter ${CellRef.colName(selC)}") }
                TextButton(onClick = { chartCol = selC }) { Text("Chart ${CellRef.colName(selC)}") }
                TextButton(onClick = { update { s -> s.copy(cells = s.cells - selRef) }; formula = "" }) { Text("Clear cell") }
            }
            if (filterCol != null) OutlinedTextField(filterText, { filterText = it }, label = { Text("Show rows where ${CellRef.colName(filterCol!!)} contains") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp))
            if (w.sheets.size > 1) PrimaryScrollableTabRow(selectedTabIndex = sheetIdx) { w.sheets.forEachIndexed { i, s -> Tab(sheetIdx == i, { sheetIdx = i; selRef = "A1" }, text = { Text(s.name) }) } }
            // Grid
            val hScroll = rememberScrollState()
            val visibleRows = (0 until rowsShown).filter { r -> r == 0 || filterCol == null || filterText.isBlank() || engine.display(CellRef.of(filterCol!!, r)).contains(filterText, true) }
            Row(Modifier.horizontalScroll(hScroll)) {
                Column {
                    Row { Box(Modifier.size(44.dp, 28.dp)); (0 until colsShown).forEach { c -> Box(Modifier.size(96.dp, 28.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) { Text(CellRef.colName(c), style = MaterialTheme.typography.labelSmall) } } }
                    LazyColumn(Modifier.fillMaxHeight()) {
                        items(visibleRows.size) { idx ->
                            val r = visibleRows[idx]
                            Row {
                                Box(Modifier.size(44.dp, 34.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) { Text("${r + 1}", style = MaterialTheme.typography.labelSmall) }
                                (0 until colsShown).forEach { c ->
                                    val ref = CellRef.of(c, r)
                                    val shown = formatCell(engine.display(ref), sheet.formats[ref])
                                    val selected = ref == selRef
                                    Box(Modifier.size(96.dp, 34.dp).border(if (selected) 2.dp else 0.5.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)
                                        .clickable { if (formula != (sheet.cells[selRef] ?: "")) commit(); selRef = ref }.padding(horizontal = 4.dp), contentAlignment = Alignment.CenterStart) {
                                        Text(shown, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                                            fontWeight = if (ref in sheet.bold) FontWeight.Bold else null,
                                            color = if (shown.startsWith("#")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    chartCol?.let { c ->
        val s = sheet ?: return@let; val eng = FormulaEngine(s)
        val pts = (1 until rowsShown).mapNotNull { r -> eng.display(CellRef.of(c, r)).toDoubleOrNull()?.let { v -> (eng.display(CellRef.of(0, r)).ifBlank { "${r + 1}" }) to v } }
        AlertDialog(onDismissRequest = { chartCol = null }, title = { Text("Column ${CellRef.colName(c)}" + (eng.display(CellRef.of(c, 0)).takeIf { it.isNotBlank() }?.let { " — $it" } ?: "")) }, text = {
            if (pts.isEmpty()) Text("No numbers in this column.") else BarChart(pts.map { it.first }, pts.map { it.second })
        }, confirmButton = { TextButton(onClick = { chartCol = null }) { Text("Close") } })
    }
    if (renameSheet) com.toolboxai.app.ui.tools.TextPromptDialog("Sheet name", sheet?.name ?: "", onDone = { n -> if (n.isNotBlank()) update { it.copy(name = n.take(31)) }; renameSheet = false }, onDismiss = { renameSheet = false })
}

private fun formatCell(v: String, fmt: String?): String {
    val d = v.toDoubleOrNull() ?: return v
    return when (fmt) { "0.00" -> "%.2f".format(d); "%" -> "%.1f%%".format(d * 100); "€" -> "€%,.2f".format(d); "$" -> "$%,.2f".format(d); else -> v }
}
