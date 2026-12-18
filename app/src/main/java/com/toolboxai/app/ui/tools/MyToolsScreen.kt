package com.toolboxai.app.ui.tools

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
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.toolboxai.app.data.ToolRepository
import com.toolboxai.app.data.db.ToolEntity
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.ui.Nav
import com.toolboxai.app.ui.common.*
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject

@HiltViewModel
class MyToolsViewModel @Inject constructor(@ApplicationContext private val ctx: Context, val repo: ToolRepository) : ViewModel() {
    val tools = repo.observeTools().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    var message by mutableStateOf<String?>(null)

    fun duplicate(t: ToolEntity) = viewModelScope.launch { repo.duplicate(t.id)?.let { message = "Duplicated as “${it.name}”" } }
    fun rename(t: ToolEntity, name: String) = viewModelScope.launch { repo.rename(t.id, name) }
    fun delete(t: ToolEntity) = viewModelScope.launch { repo.delete(t.id) }
    fun setCollection(t: ToolEntity, c: String?) = viewModelScope.launch { repo.setCollection(t.id, c) }
    fun favorite(t: ToolEntity) = viewModelScope.launch { repo.setFavorite(t.id, !t.favorite) }
    fun export(t: ToolEntity): Uri { val f = File(ctx.cacheDir, "${t.id}.toolbox.json"); f.writeText(repo.export(repo.parse(t.definitionJson))); return FileIO.shareableUri(ctx, f) }
    fun import(uri: Uri) = viewModelScope.launch {
        val text = runCatching { FileIO.readText(ctx, uri, 1_000_000) }.getOrElse { message = "Couldn't read file"; return@launch }
        repo.import(text).fold({ message = "Imported “${it.name}”. It runs with no permissions until you allow them." }, { message = it.message })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyToolsScreen(nav: Nav, vm: MyToolsViewModel = hiltViewModel()) {
    val tools by vm.tools.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    var collection by remember { mutableStateOf<String?>(null) }
    var actionsFor by remember { mutableStateOf<ToolEntity?>(null) }
    var renameFor by remember { mutableStateOf<ToolEntity?>(null) }
    var collectionFor by remember { mutableStateOf<ToolEntity?>(null) }
    var deleteFor by remember { mutableStateOf<ToolEntity?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::import) }
    LaunchedEffect(vm.message) { vm.message?.let { snackbar.showSnackbar(it); vm.message = null } }
    val collections = tools.mapNotNull { it.collection }.distinct().sorted()
    val shown = tools.filter { collection == null || it.collection == collection }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(title = { Text("My Tools") }, actions = {
                IconButton(onClick = { nav.search() }) { Icon(Icons.Outlined.Search, "Search") }
                IconButton(onClick = { importer.launch(arrayOf("application/json", "*/*")) }) { Icon(Icons.Outlined.FileDownload, "Import tool") }
                IconButton(onClick = { nav.workflowBuilder() }) { Icon(Icons.Outlined.AccountTree, "New workflow") }
                IconButton(onClick = { nav.settings() }) { Icon(Icons.Outlined.Settings, "Settings") }
            })
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(onClick = { nav.assistant() }, icon = { Icon(Icons.Outlined.AutoAwesome, null) }, text = { Text("Create with AI") })
        },
    ) { pad ->
        Column(Modifier.padding(pad)) {
            if (collections.isNotEmpty()) LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item { FilterChip(selected = collection == null, onClick = { collection = null }, label = { Text("All") }) }
                items(collections) { c -> FilterChip(selected = collection == c, onClick = { collection = c }, label = { Text(c) }) }
            }
            if (shown.isEmpty()) EmptyState(Icons.Outlined.Handyman, "No saved tools yet",
                "Describe a tool to the assistant, or add ready-made tools from Discover.") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { nav.assistant() }) { Text("Ask the assistant") }
                    OutlinedButton(onClick = { nav.top(com.toolboxai.app.ui.TopDest.DISCOVER) }) { Text("Discover") }
                }
            }
            LazyColumn(contentPadding = PaddingValues(bottom = 96.dp)) {
                items(shown, key = { it.id }) { t ->
                    ListItem(
                        modifier = Modifier.clickable { nav.tool(t.id) },
                        leadingContent = { ToolIconBadge(t.icon) },
                        headlineContent = { Row(verticalAlignment = Alignment.CenterVertically) { Text(t.name); if (t.favorite) Icon(Icons.Filled.Star, null, Modifier.size(16.dp).padding(start = 4.dp), tint = MaterialTheme.colorScheme.primary) } },
                        supportingContent = {
                            Column {
                                Text(t.description, maxLines = 2, style = MaterialTheme.typography.bodySmall)
                                Text("${t.category} · v${t.version}${if (t.isWorkflow) " · workflow" else ""} · " +
                                    (t.lastUsedAt?.let { "used " + DateFormat.getDateInstance(DateFormat.SHORT).format(Date(it)) } ?: "never used"),
                                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        },
                        trailingContent = { IconButton(onClick = { actionsFor = t }) { Icon(Icons.Outlined.MoreVert, "Actions") } },
                    )
                }
            }
        }
    }

    actionsFor?.let { t ->
        ModalBottomSheet(onDismissRequest = { actionsFor = null }) {
            Text(t.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
            @Composable fun action(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) =
                ListItem(leadingContent = { Icon(icon, null) }, headlineContent = { Text(label) }, modifier = Modifier.clickable { actionsFor = null; onClick() })
            action(Icons.Outlined.PlayArrow, "Open") { nav.tool(t.id) }
            action(Icons.Outlined.AutoAwesome, "Update with AI") { nav.editTool(t.id) }
            if (t.isWorkflow) action(Icons.Outlined.AccountTree, "Edit steps") { nav.workflowBuilder(t.id) }
            action(if (t.favorite) Icons.Filled.Star else Icons.Outlined.StarOutline, if (t.favorite) "Remove from favorites" else "Add to favorites") { vm.favorite(t) }
            action(Icons.Outlined.ContentCopy, "Duplicate") { vm.duplicate(t) }
            action(Icons.Outlined.DriveFileRenameOutline, "Rename") { renameFor = t }
            action(Icons.Outlined.CollectionsBookmark, "Move to collection") { collectionFor = t }
            action(Icons.Outlined.IosShare, "Export") { shareFiles(ctx, listOf(vm.export(t))) }
            action(Icons.Outlined.Delete, "Delete") { deleteFor = t }
            Spacer(Modifier.height(24.dp))
        }
    }
    renameFor?.let { t -> TextPromptDialog("Rename tool", t.name, onDone = { vm.rename(t, it); renameFor = null }, onDismiss = { renameFor = null }) }
    collectionFor?.let { t -> TextPromptDialog("Collection (empty to remove)", t.collection ?: "", onDone = { vm.setCollection(t, it); collectionFor = null }, onDismiss = { collectionFor = null }) }
    deleteFor?.let { t -> ConfirmDialog("Delete “${t.name}”?", "This removes the tool and its saved settings.", "Delete", true, { vm.delete(t); deleteFor = null }, { deleteFor = null }) }
}

@Composable
fun TextPromptDialog(title: String, initial: String, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) },
        text = { OutlinedTextField(text, { text = it }, singleLine = true) },
        confirmButton = { TextButton(onClick = { onDone(text.trim()) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
