package com.toolboxai.app.ui.files

import android.Manifest
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.toolboxai.app.ui.Nav
import com.toolboxai.app.ui.common.*
import com.toolboxai.app.ui.tools.TextPromptDialog
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun FilesScreen(nav: Nav, vm: FilesViewModel = hiltViewModel()) {
    val ctx = LocalContext.current
    val folders by vm.folders.collectAsStateWithLifecycle()
    val recents by vm.recents.collectAsStateWithLifecycle()
    val favorites by vm.favorites.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var renameFor by remember { mutableStateOf<FileItem?>(null) }
    var infoFor by remember { mutableStateOf<FileItem?>(null) }
    var newFolder by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<List<FileItem>?>(null) }
    var pendingTransfer by remember { mutableStateOf<Pair<List<FileItem>, Boolean>?>(null) }
    var sortMenu by remember { mutableStateOf(false) }
    var pendingCategory by remember { mutableStateOf<Category?>(null) }
    LaunchedEffect(vm.message) { vm.message?.let { snackbar.showSnackbar(it); vm.message = null } }
    BackHandler(enabled = vm.path.isNotEmpty() || vm.category != null) { vm.up() }

    val addFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::addFolder) }
    val openOne = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        u?.let { runCatching { ctx.contentResolver.takePersistableUriPermission(it, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }; nav.view(it) }
    }
    val target = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { t ->
        val p = pendingTransfer; if (t != null && p != null) {
            runCatching { ctx.contentResolver.takePersistableUriPermission(t, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            vm.copyTo(p.first, t, p.second)
        }; pendingTransfer = null
    }
    val mediaPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { pendingCategory?.let(vm::openCategory); pendingCategory = null }
    fun openCategory(c: Category) {
        val perm = when (c) {
            Category.IMAGES -> if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
            Category.VIDEO -> if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE
            Category.AUDIO -> if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
            else -> null
        }
        if (perm != null) { pendingCategory = c; mediaPerm.launch(arrayOf(perm)) } else vm.openCategory(c)
    }
    fun open(f: FileItem) {
        if (f.isDir) { vm.openFolder(f.treeUri!!, f.docId, f.name); return }
        vm.recordOpen(f); nav.view(f.uri)
    }
    val atHome = vm.path.isEmpty() && vm.category == null
    val title = vm.category?.label ?: vm.path.lastOrNull()?.third ?: "Files"

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }, topBar = {
        if (vm.selected.isNotEmpty()) TopAppBar(title = { Text("${vm.selected.size} selected") },
            navigationIcon = { IconButton(onClick = { vm.selected.clear() }) { Icon(Icons.Outlined.Close, "Clear selection") } },
            actions = {
                IconButton(onClick = { shareFiles(ctx, vm.selected.filter { !it.isDir }.map { it.uri }) }) { Icon(Icons.Outlined.Share, "Share") }
                IconButton(onClick = { pendingTransfer = vm.selected.toList() to false; target.launch(null) }) { Icon(Icons.Outlined.FileCopy, "Copy to") }
                IconButton(onClick = { pendingTransfer = vm.selected.toList() to true; target.launch(null) }) { Icon(Icons.Outlined.DriveFileMove, "Move to") }
                IconButton(onClick = { confirmDelete = vm.selected.toList() }) { Icon(Icons.Outlined.Delete, "Delete") }
            })
        else TopAppBar(title = { Text(title) },
            navigationIcon = { if (!atHome) IconButton(onClick = { vm.up() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Up") } },
            actions = {
                if (vm.path.isNotEmpty()) IconButton(onClick = { newFolder = true }) { Icon(Icons.Outlined.CreateNewFolder, "New folder") }
                if (!atHome) { IconButton(onClick = { sortMenu = true }) { Icon(Icons.Outlined.Sort, "Sort") }
                    DropdownMenu(sortMenu, { sortMenu = false }) {
                        SortBy.entries.forEach { s -> DropdownMenuItem(text = { Text(s.name.lowercase().replaceFirstChar(Char::uppercase) + if (vm.sort == s) (if (vm.descending) " ↓" else " ↑") else "") },
                            onClick = { if (vm.sort == s) vm.descending = !vm.descending else vm.sort = s; sortMenu = false }) }
                    } }
                IconButton(onClick = { openOne.launch(arrayOf("*/*")) }) { Icon(Icons.Outlined.FileOpen, "Open a file") }
                IconButton(onClick = { nav.settings() }) { Icon(Icons.Outlined.Settings, "Settings") }
            })
    }) { pad ->
        Column(Modifier.padding(pad)) {
            if (!atHome) OutlinedTextField(vm.filter, { vm.search(it) }, leadingIcon = { Icon(Icons.Outlined.Search, null) }, placeholder = { Text(if (vm.path.isNotEmpty()) "Search this folder and subfolders" else "Filter") },
                singleLine = true, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp))
            if (vm.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                if (atHome) {
                    item {
                        val (total, free) = vm.storage()
                        Card(Modifier.fillMaxWidth().padding(16.dp)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Device storage", style = MaterialTheme.typography.titleSmall)
                                LinearProgressIndicator(progress = { if (total > 0) (total - free).toFloat() / total else 0f }, Modifier.fillMaxWidth())
                                Text("${humanSize(total - free)} used of ${humanSize(total)} · ${humanSize(free)} free", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    item { SectionHeader("Categories") }
                    item {
                        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(Category.entries) { c -> AssistChip(onClick = { openCategory(c) }, label = { Text(c.label) }, leadingIcon = { Icon(catIcon(c), null) }) }
                        }
                    }
                    item { SectionHeader("Folders", trailing = { TextButton(onClick = { addFolder.launch(null) }) { Icon(Icons.Outlined.Add, null); Text("Add folder") } }) }
                    if (folders.isEmpty()) item { Text("Add the folders you want TOOLBOX AI to manage. Access is limited to what you choose.", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall) }
                    items(folders, key = { "d" + it.treeUri }) { f ->
                        ListItem(leadingContent = { Icon(Icons.Outlined.Folder, null) }, headlineContent = { Text(f.name) },
                            trailingContent = { IconButton(onClick = { vm.removeFolder(f) }) { Icon(Icons.Outlined.LinkOff, "Remove access") } },
                            modifier = Modifier.clickable { vm.openFolder(Uri.parse(f.treeUri), null, f.name) })
                    }
                    if (favorites.isNotEmpty()) {
                        item { SectionHeader("Favorites") }
                        items(favorites, key = { "fav" + it.uri }) { r -> ListItem(leadingContent = { Icon(Icons.Filled.Star, null) }, headlineContent = { Text(r.name) }, modifier = Modifier.clickable { nav.view(Uri.parse(r.uri)) }) }
                    }
                    item { SectionHeader("Recent") }
                    if (recents.isEmpty()) item { Text("Files you open appear here.", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall) }
                    items(recents.take(30), key = { "r" + it.uri }) { r ->
                        ListItem(leadingContent = { Icon(Icons.AutoMirrored.Outlined.InsertDriveFile, null) }, headlineContent = { Text(r.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(r.openedAt))) },
                            modifier = Modifier.clickable { nav.view(Uri.parse(r.uri)) })
                    }
                } else {
                    val list = vm.visible()
                    if (list.isEmpty() && !vm.loading) item { EmptyState(Icons.Outlined.FolderOff, "Nothing here", if (vm.category != null) "No matching files in the folders you've added." else "This folder is empty.") }
                    items(list, key = { it.uri.toString() }) { f ->
                        val sel = f in vm.selected
                        ListItem(
                            modifier = Modifier.combinedClickable(onClick = { if (vm.selected.isNotEmpty()) { if (sel) vm.selected.remove(f) else vm.selected.add(f) } else open(f) },
                                onLongClick = { if (sel) vm.selected.remove(f) else vm.selected.add(f) }),
                            colors = if (sel) ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.secondaryContainer) else ListItemDefaults.colors(),
                            leadingContent = {
                                when {
                                    f.isDir -> Icon(Icons.Outlined.Folder, null)
                                    f.mime?.startsWith("image/") == true -> AsyncImage(f.uri, null, Modifier.size(40.dp))
                                    else -> Icon(catIcon(categoryOf(f.name, f.mime)), null)
                                }
                            },
                            headlineContent = { Text(f.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text(listOfNotNull(if (f.isDir) null else humanSize(f.size), f.modified.takeIf { it > 0 }?.let { DateFormat.getDateInstance(DateFormat.SHORT).format(Date(it)) }).joinToString(" · ")) },
                            trailingContent = { if (!f.isDir) FileMenu(f, onRename = { renameFor = f }, onInfo = { infoFor = f }, onDelete = { confirmDelete = listOf(f) },
                                onFavorite = { vm.toggleFavorite(f) }, onCopy = { pendingTransfer = listOf(f) to false; target.launch(null) }, onMove = { pendingTransfer = listOf(f) to true; target.launch(null) }) },
                        )
                    }
                }
            }
        }
    }
    renameFor?.let { f -> TextPromptDialog("Rename", f.name, onDone = { vm.rename(f, it); renameFor = null }, onDismiss = { renameFor = null }) }
    if (newFolder) TextPromptDialog("New folder", "", onDone = { if (it.isNotBlank()) vm.createFolder(it); newFolder = false }, onDismiss = { newFolder = false })
    confirmDelete?.let { l -> ConfirmDialog("Delete ${l.size} item(s)?", l.take(5).joinToString("\n") { it.name } + (if (l.size > 5) "\n…" else "") + "\n\nThis can't be undone.", "Delete", true,
        { vm.delete(l); confirmDelete = null }, { confirmDelete = null }) }
    infoFor?.let { f -> AlertDialog(onDismissRequest = { infoFor = null }, confirmButton = { TextButton(onClick = { infoFor = null }) { Text("Close") } }, title = { Text(f.name) },
        text = { Text("Type: ${f.mime ?: "unknown"}\nSize: ${humanSize(f.size)} (${f.size} bytes)\nModified: ${if (f.modified > 0) Date(f.modified) else "unknown"}\nCategory: ${categoryOf(f.name, f.mime).label}\nLocation: ${vm.path.joinToString(" / ") { it.third }}") }) }
}

@Composable
private fun FileMenu(f: FileItem, onRename: () -> Unit, onInfo: () -> Unit, onDelete: () -> Unit, onFavorite: () -> Unit, onCopy: () -> Unit, onMove: () -> Unit) {
    val ctx = LocalContext.current
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) { Icon(Icons.Outlined.MoreVert, "More") }
    DropdownMenu(open, { open = false }) {
        DropdownMenuItem(text = { Text("Share") }, onClick = { open = false; shareFiles(ctx, listOf(f.uri)) })
        DropdownMenuItem(text = { Text("Open with…") }, onClick = { open = false; openExternally(ctx, f.uri, f.mime) })
        if (f.canRename) DropdownMenuItem(text = { Text("Rename") }, onClick = { open = false; onRename() })
        DropdownMenuItem(text = { Text("Copy to…") }, onClick = { open = false; onCopy() })
        if (f.canDelete) DropdownMenuItem(text = { Text("Move to…") }, onClick = { open = false; onMove() })
        DropdownMenuItem(text = { Text("Favorite") }, onClick = { open = false; onFavorite() })
        DropdownMenuItem(text = { Text("Details") }, onClick = { open = false; onInfo() })
        if (f.canDelete) DropdownMenuItem(text = { Text("Delete") }, onClick = { open = false; onDelete() })
    }
}

fun catIcon(c: Category) = when (c) {
    Category.DOCUMENTS -> Icons.Outlined.Description; Category.IMAGES -> Icons.Outlined.Image; Category.AUDIO -> Icons.Outlined.MusicNote
    Category.VIDEO -> Icons.Outlined.Movie; Category.ARCHIVES -> Icons.Outlined.FolderZip; Category.DOWNLOADS -> Icons.Outlined.Download
    Category.OTHER -> Icons.AutoMirrored.Outlined.InsertDriveFile
}
