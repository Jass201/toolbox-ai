package com.jass.ferry

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private val app get() = application as FerryApp
    private var deepLink by mutableStateOf<PairLink?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        deepLink = intent?.data?.toString()?.let(PairLink::parse)
        setContent { FerryTheme { Root(app, deepLink) { deepLink = null } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.toString()?.let(PairLink::parse)?.let { deepLink = it }
    }

    override fun onStart() { super.onStart(); app.connection.acquire(); if (app.store.pairing.value != null) Transfers.receiveNow(this) }
    override fun onStop() { app.connection.release(); super.onStop() }
}

@Composable
fun FerryTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val dark = isSystemInDarkTheme()
    val scheme = if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    MaterialTheme(colorScheme = scheme, content = content)
}

private enum class Screen { HOME, APPS, SETTINGS }

@Composable
private fun Root(app: FerryApp, deepLink: PairLink?, consumeLink: () -> Unit) {
    val pairing by app.store.pairing.collectAsStateWithLifecycle()
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) { if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS) }
    UpdatePrompt(app)

    if (pairing == null || deepLink != null) { PairScreen(app, deepLink, consumeLink); return }
    BackHandler(screen != Screen.HOME) { screen = Screen.HOME }
    when (screen) {
        Screen.HOME -> HomeScreen(app, onApps = { screen = Screen.APPS }, onSettings = { screen = Screen.SETTINGS })
        Screen.APPS -> AppsScreen(app) { screen = Screen.HOME }
        Screen.SETTINGS -> SettingsScreen(app) { screen = Screen.HOME }
    }
}

// ---------------- Pairing ----------------
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PairScreen(app: FerryApp, deepLink: PairLink?, consumeLink: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var manual by remember { mutableStateOf("") }
    var name by remember { mutableStateOf(app.store.deviceName) }

    fun pair(link: PairLink) {
        busy = true; error = null
        scope.launch {
            runCatching { app.relay.completePairing(link, name.ifBlank { app.store.deviceName }) }
                .onSuccess { app.store.deviceName = name.ifBlank { app.store.deviceName }; app.onPaired(it); consumeLink() }
                .onFailure { error = it.message ?: "Pairing failed" }
            busy = false
        }
    }

    Scaffold { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(24.dp))
            Box(Modifier.size(72.dp).clip(RoundedCornerShape(22.dp)).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.SwapVert, null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(40.dp))
            }
            Text("Ferry", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
            Text("Send files, photos, apps and text between this phone and your PC — from anywhere, end-to-end encrypted.",
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(name, { name = it }, label = { Text("Name for this phone") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            if (deepLink != null) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Pair with the PC using relay ${Uri.parse(deepLink.server).host}?", style = MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(enabled = !busy, onClick = { pair(deepLink) }) { Text("Pair") }
                            TextButton(onClick = consumeLink) { Text("Cancel") }
                        }
                    }
                }
            } else {
                Text("On your PC, open Ferry and click “Pair a phone”. Then scan the QR code it shows.", style = MaterialTheme.typography.bodyMedium)
                Button(enabled = !busy, modifier = Modifier.fillMaxWidth().height(52.dp), onClick = {
                    val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
                    GmsBarcodeScanning.getClient(ctx, opts).startScan()
                        .addOnSuccessListener { b -> PairLink.parse(b.rawValue ?: "")?.let(::pair) ?: run { error = "That isn't a Ferry pairing code" } }
                        .addOnFailureListener { e -> error = "Scanner unavailable: ${e.message}. Paste the link instead." }
                }) { Icon(Icons.Outlined.QrCodeScanner, null); Spacer(Modifier.width(8.dp)); Text("Scan to pair") }
                OutlinedTextField(manual, { manual = it }, label = { Text("…or paste the pairing link") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    trailingIcon = { TextButton(enabled = manual.isNotBlank() && !busy, onClick = { PairLink.parse(manual)?.let(::pair) ?: run { error = "That isn't a Ferry pairing link" } }) { Text("Pair") } })
            }
            if (busy) CircularProgressIndicator()
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

// ---------------- Home ----------------
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen(app: FerryApp, onApps: () -> Unit, onSettings: () -> Unit) {
    val ctx = LocalContext.current
    val history by app.store.history.collectAsStateWithLifecycle()
    val online by app.connection.online.collectAsStateWithLifecycle()
    val devices by app.connection.devices.collectAsStateWithLifecycle()
    val me by app.connection.me.collectAsStateWithLifecycle()
    var textDialog by remember { mutableStateOf(false) }
    val pcs = devices.filter { it.id != me }

    fun sendUris(uris: List<Uri>) {
        uris.forEach { runCatching { ctx.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
        Transfers.send(ctx, uris.map { Outgoing(uri = it.toString()) })
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) sendUris(it) }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(100)) { uris ->
        uris.forEach { runCatching { ctx.grantUriPermission(ctx.packageName, it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
        if (uris.isNotEmpty()) Transfers.send(ctx, uris.map { Outgoing(uri = it.toString()) })
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Ferry") }, actions = { IconButton(onClick = onSettings) { Icon(Icons.Outlined.Settings, "Settings") } })
    }) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).clip(CircleShape).background(if (online && pcs.any { it.online }) Color(0xFF1F8A4C) else MaterialTheme.colorScheme.outline))
                        Column(Modifier.padding(start = 12.dp)) {
                            Text(if (pcs.isEmpty()) "No PC paired" else pcs.joinToString { it.name }, style = MaterialTheme.typography.titleMedium)
                            Text(when { !online -> "Connecting to the relay…"; pcs.any { it.online } -> "Online — files arrive in seconds"; else -> "PC is offline — files wait on the relay for 24 h" },
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        ActionTile(Icons.Outlined.Photo, "Photos & videos", Modifier.weight(1f)) { pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) }
                        ActionTile(Icons.Outlined.Description, "Files & docs", Modifier.weight(1f)) { pickFiles.launch(arrayOf("*/*")) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        ActionTile(Icons.Outlined.Apps, "Apps", Modifier.weight(1f), onApps)
                        ActionTile(Icons.Outlined.ContentPaste, "Text & links", Modifier.weight(1f)) { textDialog = true }
                    }
                }
            }
            item { Text("Tip: in any app, tap Share → Send to PC.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Recent", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    if (history.isNotEmpty()) TextButton(onClick = { app.store.clearHistory() }) { Text("Clear") }
                }
            }
            if (history.isEmpty()) item { Text("Nothing sent or received yet.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(history, key = { it.id }) { h -> HistoryRow(h) }
        }
    }
    if (textDialog) TextDialog(onDismiss = { textDialog = false }) { t -> Transfers.send(ctx, listOf(Outgoing(text = t))); textDialog = false }
}

@Composable
private fun ActionTile(icon: ImageVector, label: String, modifier: Modifier, onClick: () -> Unit) {
    ElevatedCard(onClick = onClick, modifier = modifier.height(104.dp)) {
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
            Text(label, style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
private fun HistoryRow(h: HistoryItem) {
    val ctx = LocalContext.current
    val canOpen = h.status == "done" && h.direction == "in" && h.uri != null
    ListItem(
        modifier = Modifier.clip(RoundedCornerShape(16.dp)).clickable(enabled = canOpen || (h.kind == "text" && h.status == "done")) {
            if (h.kind == "text") { ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("Ferry", h.name)) }
            else h.uri?.let { runCatching { ctx.startActivity(Intent.createChooser(Transfers.openIntent(Uri.parse(it), h.mime), "Open with")) } }
        },
        leadingContent = { Icon(if (h.direction == "in") Icons.Outlined.Download else Icons.Outlined.Upload, null, tint = MaterialTheme.colorScheme.primary) },
        headlineContent = { Text(if (h.kind == "text") "“${h.name}”" else h.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Column {
                Text(when (h.status) {
                    "failed" -> "Failed: ${h.error ?: "unknown error"}"
                    "transferring" -> "${if (h.direction == "in") "From" else "To"} ${h.peer} · ${(h.progress * 100).toInt()}%"
                    else -> "${if (h.direction == "in") "From" else "To"} ${h.peer} · ${if (h.kind == "text") "text" else humanSize(h.size)} · ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(h.at))}"
                }, color = if (h.status == "failed") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                if (h.status == "transferring") LinearProgressIndicator(progress = { h.progress }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            }
        },
        trailingContent = {
            if (canOpen && h.kind == "app") TextButton(onClick = { runCatching { ctx.startActivity(Transfers.openIntent(Uri.parse(h.uri), h.mime)) } }) { Text("Install") }
            else if (canOpen) IconButton(onClick = {
                ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, Uri.parse(h.uri)).setType(h.mime ?: "*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share"))
            }) { Icon(Icons.Outlined.Share, "Share") }
        },
    )
}

@Composable
private fun TextDialog(onDismiss: () -> Unit, onSend: (String) -> Unit) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Send text to PC") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(text, { text = it }, minLines = 3, modifier = Modifier.fillMaxWidth(), placeholder = { Text("A note, a link, a code…") })
                TextButton(onClick = { text = ctx.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString() ?: text }) {
                    Icon(Icons.Outlined.ContentPaste, null); Spacer(Modifier.width(6.dp)); Text("Paste clipboard")
                }
            }
        },
        confirmButton = { TextButton(enabled = text.isNotBlank(), onClick = { onSend(text) }) { Icon(Icons.AutoMirrored.Outlined.Send, null); Spacer(Modifier.width(6.dp)); Text("Send") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

// ---------------- Apps ----------------
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppsScreen(app: FerryApp, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var apps by remember { mutableStateOf<List<InstalledApp>?>(null) }
    var includeSystem by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val selected = remember { mutableStateListOf<String>() }
    LaunchedEffect(includeSystem) { apps = null; apps = withContext(Dispatchers.IO) { AppPackager.list(ctx, includeSystem) } }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Send apps") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } })
    }, floatingActionButton = {
        if (selected.isNotEmpty()) ExtendedFloatingActionButton(onClick = { Transfers.send(ctx, selected.map { Outgoing(appPackage = it) }); onBack() },
            icon = { Icon(Icons.AutoMirrored.Outlined.Send, null) }, text = { Text("Send ${selected.size}") })
    }) { pad ->
        Column(Modifier.padding(pad)) {
            OutlinedTextField(query, { query = it }, leadingIcon = { Icon(Icons.Outlined.Search, null) }, placeholder = { Text("Search apps") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Include system apps", Modifier.weight(1f)); Switch(includeSystem, { includeSystem = it })
            }
            val list = apps
            if (list == null) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else LazyColumn(contentPadding = PaddingValues(bottom = 96.dp)) {
                items(list.filter { query.isBlank() || it.label.contains(query, true) }, key = { it.packageName }) { a ->
                    val checked = a.packageName in selected
                    ListItem(
                        modifier = Modifier.clickable { if (checked) selected.remove(a.packageName) else selected.add(a.packageName) },
                        leadingContent = { val bmp = remember(a.packageName) { runCatching { a.icon?.toBitmap(96, 96)?.asImageBitmap() }.getOrNull() }
                            if (bmp != null) Image(bmp, null, Modifier.size(40.dp)) else Icon(Icons.Outlined.Android, null) },
                        headlineContent = { Text(a.label) },
                        supportingContent = { Text("${a.versionName ?: ""} · ${humanSize(a.sizeBytes)}${if (a.isSplit) " · sent as .apks bundle" else ""}") },
                        trailingContent = { Checkbox(checked, { if (it) selected.add(a.packageName) else selected.remove(a.packageName) }) },
                    )
                }
            }
        }
    }
}

// ---------------- Settings ----------------
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(app: FerryApp, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val devices by app.connection.devices.collectAsStateWithLifecycle()
    val me by app.connection.me.collectAsStateWithLifecycle()
    var name by remember { mutableStateOf(app.store.deviceName) }
    var instant by remember { mutableStateOf(app.store.instantReceive) }
    var updates by remember { mutableStateOf(app.store.checkUpdates) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmUnpair by remember { mutableStateOf<DeviceInfo?>(null) }
    LaunchedEffect(Unit) { app.connection.refreshDevices() }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Settings") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } })
    }) { pad ->
        LazyColumn(Modifier.padding(pad), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                OutlinedTextField(name, { name = it }, label = { Text("Name for this phone") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    trailingIcon = { TextButton(onClick = { app.store.deviceName = name; scope.launch { runCatching { app.relay.rename(name) }; app.connection.refreshDevices() } }) { Text("Save") } })
            }
            item {
                ListItem(headlineContent = { Text("Instant receive") },
                    supportingContent = { Text("Keeps a light connection open so files from your PC arrive straight away. When off, Ferry checks every 15 minutes and whenever you open it.") },
                    trailingContent = { Switch(instant, { instant = it; app.store.instantReceive = it; ConnectionService.sync(ctx) }) })
            }
            item { ListItem(headlineContent = { Text("Received files") }, supportingContent = { Text("Saved to Downloads/Ferry. Received text is copied to the clipboard.") }) }
            item { Text("Paired devices", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp)) }
            items(devices, key = { it.id }) { d ->
                ListItem(headlineContent = { Text(d.name + if (d.id == me) " (this phone)" else "") },
                    supportingContent = { Text(if (d.online) "Online" else "Last seen ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(d.lastSeen))}") },
                    trailingContent = { if (d.id != me) TextButton(onClick = { confirmUnpair = d }) { Text("Unpair") } })
            }
            item { Text("App", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp)) }
            item {
                ListItem(headlineContent = { Text("Check for updates when opening") }, trailingContent = { Switch(updates, { updates = it; app.store.checkUpdates = it }) })
            }
            item {
                ListItem(headlineContent = { Text("Check for updates now") }, supportingContent = { Text(message ?: "Version ${BuildConfig.VERSION_NAME}") },
                    modifier = Modifier.clickable {
                        message = "Checking…"
                        scope.launch { message = runCatching { Updates(ctx, app.relay).check() }.fold({ u -> if (u == null) "You're on the latest version" else { UpdateState.available = u; "Build ${u.versionCode} is available" } }, { "Couldn't check: ${it.message}" }) }
                    })
            }
            item {
                TextButton(onClick = { confirmUnpair = devices.firstOrNull { it.id == me } ?: DeviceInfo(me, "this phone", "android") }) {
                    Text("Unpair this phone", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    confirmUnpair?.let { d ->
        val self = d.id == me
        AlertDialog(onDismissRequest = { confirmUnpair = null }, title = { Text(if (self) "Unpair this phone?" else "Unpair ${d.name}?") },
            text = { Text(if (self) "You'll need to scan a new QR code from your PC to use Ferry again." else "${d.name} will need to pair again. Files waiting for it are deleted.") },
            confirmButton = { TextButton(onClick = {
                confirmUnpair = null
                scope.launch { runCatching { app.relay.unpair(d.id) }; if (self) app.onUnpaired() else app.connection.refreshDevices() }
            }) { Text("Unpair", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmUnpair = null }) { Text("Cancel") } })
    }
}

// ---------------- Updates ----------------
object UpdateState { var available by mutableStateOf<AppUpdate?>(null); var dismissed by mutableStateOf(0); var checked = false }

@Composable
private fun UpdatePrompt(app: FerryApp) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val updates = remember { Updates(ctx, app.relay) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        if (!UpdateState.checked && app.store.checkUpdates) { UpdateState.checked = true; runCatching { updates.check() }.onSuccess { UpdateState.available = it } }
    }
    val u = UpdateState.available ?: return
    if (UpdateState.dismissed == u.versionCode) return
    AlertDialog(onDismissRequest = { if (progress == null) UpdateState.dismissed = u.versionCode },
        icon = { Icon(Icons.Outlined.SystemUpdate, null) }, title = { Text("Update available") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Build ${u.versionCode} is ready (you have build ${BuildConfig.VERSION_CODE}). Your pairing and history are kept.")
                progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(enabled = progress == null, onClick = {
            if (!updates.canInstall()) { updates.openInstallSettings(); error = "Allow Ferry to install apps, then tap Update again."; return@TextButton }
            progress = 0f; error = null
            scope.launch { runCatching { updates.downloadAndInstall(u) { progress = it } }.onFailure { error = it.message }; progress = null }
        }) { Text(if (progress != null) "Downloading…" else "Update") } },
        dismissButton = { TextButton(enabled = progress == null, onClick = { UpdateState.dismissed = u.versionCode }) { Text("Later") } })
}

fun humanSize(b: Long): String = when {
    b < 0 -> ""; b < 1024 -> "$b B"; b < 1048576 -> "%.1f KB".format(b / 1024.0)
    b < 1073741824L -> "%.1f MB".format(b / 1048576.0); else -> "%.2f GB".format(b / 1073741824.0)
}
