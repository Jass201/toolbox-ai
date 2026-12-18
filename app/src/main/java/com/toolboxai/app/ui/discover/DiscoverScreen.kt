package com.toolboxai.app.ui.discover

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.toolboxai.app.data.ToolRepository
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.engine.SupportLevel
import com.toolboxai.app.miniapp.MiniApp
import com.toolboxai.app.ui.Nav
import com.toolboxai.app.ui.common.*
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class DiscoverViewModel @Inject constructor(@ApplicationContext private val ctx: Context, val repo: ToolRepository) : ViewModel() {
    val catalog: List<MiniApp> get() = repo.builtins
    val userTools = repo.observeTools().map { list -> list.filter { it.source != "builtin" } }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val installedIds = repo.observeTools().map { l -> l.map { it.id }.toSet() }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())
    var message by mutableStateOf<String?>(null)
    fun install(app: MiniApp) = viewModelScope.launch { repo.install(app); message = "Added “${app.name}” to My Tools" }
    fun import(uri: Uri) = viewModelScope.launch {
        val text = runCatching { FileIO.readText(ctx, uri, 1_000_000) }.getOrElse { message = "Couldn't read file"; return@launch }
        repo.import(text).fold({ message = "Imported “${it.name}” (untrusted until you allow its permissions)" }, { message = it.message })
    }
}

private val categories = listOf("Documents", "Productivity", "Media", "Images", "Developer tools", "Finance", "Utilities", "Custom tools")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiscoverScreen(nav: Nav, vm: DiscoverViewModel = hiltViewModel()) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var query by remember { mutableStateOf("") }
    var category by remember { mutableStateOf<String?>(null) }
    var scanResult by remember { mutableStateOf<Barcode?>(null) }
    val userTools by vm.userTools.collectAsStateWithLifecycle()
    val installed by vm.installedIds.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::import) }
    LaunchedEffect(vm.message) { vm.message?.let { snackbar.showSnackbar(it); vm.message = null } }

    val filtered = vm.catalog.filter { a ->
        (category == null || a.category == category) &&
            (query.isBlank() || a.name.contains(query, true) || a.description.contains(query, true))
    }
    val featured = listOf("template.images_to_pdf_pipeline", "builtin.pdf.merge", "builtin.image.ocr", "builtin.video.compress", "builtin.calc.scientific", "builtin.dev.json_format")
        .mapNotNull { id -> vm.catalog.firstOrNull { it.id == id } }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }, topBar = {
        TopAppBar(title = { Text("Discover") }, actions = {
            IconButton(onClick = { importer.launch(arrayOf("application/json", "*/*")) }) { Icon(Icons.Outlined.FileDownload, "Import a tool") }
            IconButton(onClick = { nav.settings() }) { Icon(Icons.Outlined.Settings, "Settings") }
        })
    }) { pad ->
        LazyColumn(Modifier.padding(pad), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                OutlinedTextField(query, { query = it }, leadingIcon = { Icon(Icons.Outlined.Search, null) }, placeholder = { Text("Search ${vm.catalog.size} tools") },
                    singleLine = true, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item { FilterChip(category == null, { category = null }, { Text("All") }) }
                    items(categories) { c -> FilterChip(category == c, { category = if (category == c) null else c }, { Text(c) }) }
                }
            }
            if (query.isBlank() && category == null) {
                item { SectionHeader("Featured") }
                item {
                    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(featured) { a ->
                            ElevatedCard(Modifier.width(220.dp).clickable { nav.tool(a.id) }) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ToolIconBadge(a.icon); Text(a.name, style = MaterialTheme.typography.titleSmall)
                                    Text(a.description, style = MaterialTheme.typography.bodySmall, maxLines = 3)
                                }
                            }
                        }
                    }
                }
                item { SectionHeader("Quick actions") }
                item {
                    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AssistChip(onClick = {
                            GmsBarcodeScanning.getClient(ctx).startScan().addOnSuccessListener { scanResult = it }.addOnFailureListener { e -> vm.message = "Scanner unavailable: ${e.message}" }
                        }, label = { Text("Scan QR code") }, leadingIcon = { Icon(Icons.Outlined.QrCodeScanner, null) })
                        AssistChip(onClick = { nav.docEditor() }, label = { Text("New document") }, leadingIcon = { Icon(Icons.Outlined.Article, null) })
                        AssistChip(onClick = { nav.sheetEditor() }, label = { Text("New sheet") }, leadingIcon = { Icon(Icons.Outlined.TableChart, null) })
                    }
                    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AssistChip(onClick = { nav.slidesEditor() }, label = { Text("New slides") }, leadingIcon = { Icon(Icons.Outlined.Slideshow, null) })
                        AssistChip(onClick = { nav.workflowBuilder() }, label = { Text("New workflow") }, leadingIcon = { Icon(Icons.Outlined.AccountTree, null) })
                    }
                }
                if (userTools.isNotEmpty()) {
                    item { SectionHeader("Your created & imported tools") }
                    items(userTools.take(5), key = { "u-" + it.id }) { t ->
                        ListItem(leadingContent = { ToolIconBadge(t.icon) }, headlineContent = { Text(t.name) }, supportingContent = { Text("${t.source} · v${t.version}") },
                            modifier = Modifier.clickable { nav.tool(t.id) })
                    }
                }
            }
            val grouped = filtered.groupBy { it.category }
            grouped.toSortedMap().forEach { (cat, apps) ->
                item { SectionHeader(cat) }
                items(apps, key = { it.id }) { a ->
                    val support = a.steps.mapNotNull { vm.repo.registry[it.operation]?.support }.let { s -> if (SupportLevel.PARTIAL in s) "Partial" else null }
                    ListItem(
                        modifier = Modifier.clickable { nav.tool(a.id) },
                        leadingContent = { ToolIconBadge(a.icon) },
                        headlineContent = { Text(a.name) },
                        supportingContent = {
                            Column {
                                Text(a.description, maxLines = 2, style = MaterialTheme.typography.bodySmall)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
                                    StatusChip("v${a.version}", "neutral")
                                    if (a.kind == "workflow") StatusChip("Workflow", "neutral")
                                    if (a.tests.isNotEmpty()) StatusChip("Self-tested", "ok")
                                    support?.let { StatusChip(it, "warn") }
                                    if ("NETWORK" in a.permissions) StatusChip("Live data", "warn")
                                }
                            }
                        },
                        trailingContent = {
                            val mine = "my." + a.id.removePrefix("builtin.").removePrefix("template.")
                            if (mine.take(64) in installed) Icon(Icons.Outlined.CheckCircle, "Installed", tint = MaterialTheme.colorScheme.primary)
                            else IconButton(onClick = { vm.install(a) }) { Icon(Icons.Outlined.LibraryAdd, "Add to My Tools") }
                        },
                    )
                }
            }
        }
    }

    scanResult?.let { b ->
        AlertDialog(onDismissRequest = { scanResult = null }, title = { Text("Scanned code") }, text = { Text(b.rawValue ?: "(empty)") },
            confirmButton = {
                Row {
                    if (b.valueType == Barcode.TYPE_URL) TextButton(onClick = { b.url?.url?.let { openExternally(ctx, Uri.parse(it), null) } }) { Text("Open link") }
                    TextButton(onClick = { clipboard.setText(AnnotatedString(b.rawValue ?: "")); ctx.toast("Copied"); scanResult = null }) { Text("Copy") }
                }
            }, dismissButton = { TextButton(onClick = { scanResult = null }) { Text("Close") } })
    }
}
