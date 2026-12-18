package com.toolboxai.app.ui.common

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import coil.compose.AsyncImage
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.engine.Value
import com.toolboxai.app.engine.formatNumber
import com.toolboxai.app.ui.theme.MonoStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun toolIcon(name: String): ImageVector = when (name) {
    "code" -> Icons.Outlined.Code; "description" -> Icons.Outlined.Description; "image" -> Icons.Outlined.Image
    "movie" -> Icons.Outlined.Movie; "handyman" -> Icons.Outlined.Handyman; "swap_horiz" -> Icons.Outlined.SwapHoriz
    "calculate" -> Icons.Outlined.Calculate; "functions" -> Icons.Outlined.Functions; "picture_as_pdf" -> Icons.Outlined.PictureAsPdf
    "auto_awesome" -> Icons.Outlined.AutoAwesome; "document_scanner" -> Icons.Outlined.DocumentScanner; "qr_code" -> Icons.Outlined.QrCode2
    "music_note", "audio" -> Icons.Outlined.MusicNote; "folder" -> Icons.Outlined.Folder; "schedule" -> Icons.Outlined.Schedule
    "translate" -> Icons.Outlined.Translate; "lock" -> Icons.Outlined.Lock; "link" -> Icons.Outlined.Link; "paid", "payments" -> Icons.Outlined.Payments
    "compress" -> Icons.Outlined.Compress; "merge" -> Icons.Outlined.MergeType; "text_fields" -> Icons.Outlined.TextFields
    "table_chart" -> Icons.Outlined.TableChart; "public" -> Icons.Outlined.Public
    else -> Icons.Outlined.Build
}

@Composable
fun ToolIconBadge(icon: String, modifier: Modifier = Modifier, size: Int = 44) {
    Box(modifier.size(size.dp).clip(RoundedCornerShape((size / 3.4).dp)).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
        Icon(toolIcon(icon), null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size((size * 0.55).dp))
    }
}

@Composable
fun EmptyState(icon: ImageVector, title: String, body: String, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
    Column(modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        action?.invoke()
    }
}

@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null) {
    Row(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
        trailing?.invoke()
    }
}

@Composable
fun StatusChip(label: String, kind: String) {
    val (bg, fg) = when (kind) {
        "ok" -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        "warn" -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        "error" -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(color = bg, contentColor = fg, shape = RoundedCornerShape(8.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
    }
}

@Composable
fun ConfirmDialog(title: String, text: String, confirmLabel: String = "Continue", destructive: Boolean = false, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(onClick = onConfirm, colors = if (destructive) ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error) else ButtonDefaults.textButtonColors()) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

fun Context.toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

fun openExternally(ctx: Context, uri: Uri, mime: String? = null) {
    val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime ?: ctx.contentResolver.getType(uri) ?: "*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try { ctx.startActivity(Intent.createChooser(i, "Open with")) } catch (e: ActivityNotFoundException) { ctx.toast("No app can open this file") }
}

fun shareFiles(ctx: Context, uris: List<Uri>) {
    if (uris.isEmpty()) return
    val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]).setType(ctx.contentResolver.getType(uris[0]) ?: "*/*")
    else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris)).setType("*/*")
    ctx.startActivity(Intent.createChooser(i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share"))
}

fun shareText(ctx: Context, text: String) =
    ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, text).setType("text/plain"), "Share"))

/** "Save as…" via the system file picker (CreateDocument). Originals are never modified. */
@Composable
fun rememberSaveAs(onSaved: (Uri) -> Unit = {}): (Uri) -> Unit {
    val ctx = LocalContext.current
    var pending by remember { mutableStateOf<Uri?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { target ->
        val src = pending ?: return@rememberLauncherForActivityResult
        if (target != null) {
            runCatching {
                ctx.contentResolver.openInputStream(src)!!.use { i -> ctx.contentResolver.openOutputStream(target, "wt")!!.use { i.copyTo(it) } }
            }.onSuccess { ctx.toast("Saved"); onSaved(target) }.onFailure { ctx.toast("Save failed: ${it.message}") }
        }
        pending = null
    }
    return { src -> pending = src; launcher.launch(FileIO.info(ctx, src).name) }
}

@Composable
fun FileRow(uri: Uri, onOpenInApp: ((Uri) -> Unit)? = null) {
    val ctx = LocalContext.current
    val info = remember(uri) { runCatching { FileIO.info(ctx, uri) }.getOrNull() }
    val saveAs = rememberSaveAs()
    ListItem(
        leadingContent = {
            if (info?.mime?.startsWith("image/") == true) AsyncImage(uri, null, Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)))
            else Icon(Icons.AutoMirrored.Outlined.InsertDriveFile, null)
        },
        headlineContent = { Text(info?.name ?: uri.lastPathSegment ?: "file", maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(info?.let { humanSize(it.size) } ?: "") },
        trailingContent = {
            Row {
                IconButton(onClick = { onOpenInApp?.invoke(uri) ?: openExternally(ctx, uri, info?.mime) }) { Icon(Icons.Outlined.OpenInNew, "Open") }
                IconButton(onClick = { shareFiles(ctx, listOf(uri)) }) { Icon(Icons.Outlined.Share, "Share") }
                IconButton(onClick = { saveAs(uri) }) { Icon(Icons.Outlined.SaveAlt, "Save as") }
            }
        },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    )
}

fun humanSize(bytes: Long): String = when {
    bytes < 0 -> ""
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / 1048576.0)
    else -> "%.2f GB".format(bytes / 1073741824.0)
}

@Composable
fun ValueView(component: String, label: String, value: Value?, suffix: String? = null, onOpenFile: ((Uri) -> Unit)? = null) {
    if (value == null) return
    val clipboard = LocalClipboardManager.current
    val ctx = LocalContext.current
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (label.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                if (value !is Value.Files) IconButton(onClick = { clipboard.setText(AnnotatedString(value.asText())); ctx.toast("Copied") }, Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.ContentCopy, "Copy", Modifier.size(18.dp))
                }
            }
            when {
                value is Value.Files -> if (value.uris.isEmpty()) Text("No files") else value.uris.take(200).forEach { FileRow(it, onOpenFile) }
                value is Value.Table -> DataTable(value.headers, value.rows)
                value is Value.Chart -> BarChart(value.labels, value.values)
                component == "number" || value is Value.Number -> SelectionContainer {
                    Text((if (value is Value.Number) formatNumber(value.value) else value.asText()) + (suffix?.let { " $it" } ?: ""), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                }
                component == "code" -> SelectionContainer {
                    Text(value.asText().take(200_000), style = MonoStyle, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest).horizontalScroll(rememberScrollState()).padding(12.dp))
                }
                component == "html" -> HtmlPreview(value.asText())
                else -> SelectionContainer { Text(value.asText().take(200_000), style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
}

@Composable
fun DataTable(headers: List<String>, rows: List<List<String>>, maxRows: Int = 500) {
    val cols = maxOf(headers.size, rows.maxOfOrNull { it.size } ?: 0)
    Column(Modifier.horizontalScroll(rememberScrollState())) {
        if (headers.any { it.isNotEmpty() }) Row(Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
            (0 until cols).forEach { c -> Text(headers.getOrElse(c) { "" }, Modifier.width(140.dp).padding(8.dp), style = MaterialTheme.typography.labelLarge, maxLines = 2) }
        }
        rows.take(maxRows).forEachIndexed { i, r ->
            Row(if (i % 2 == 1) Modifier.background(MaterialTheme.colorScheme.surfaceContainer) else Modifier) {
                (0 until cols).forEach { c -> SelectionContainer { Text(r.getOrElse(c) { "" }, Modifier.width(140.dp).padding(8.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis) } }
            }
        }
        if (rows.size > maxRows) Text("… ${rows.size - maxRows} more rows", Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun BarChart(labels: List<String>, values: List<Double>, modifier: Modifier = Modifier) {
    if (values.isEmpty()) return
    val color = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    val max = (values.maxOrNull() ?: 1.0).coerceAtLeast(1e-9); val min = minOf(0.0, values.minOrNull() ?: 0.0)
    Column(modifier) {
        Row(Modifier.fillMaxWidth()) {
            Text(formatNumber(max), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Canvas(Modifier.fillMaxWidth().height(180.dp)) {
            val n = values.size; val gap = size.width / n * 0.2f; val bw = size.width / n - gap
            drawLine(grid, Offset(0f, size.height), Offset(size.width, size.height))
            values.forEachIndexed { i, v ->
                val h = ((v - min) / (max - min) * size.height).toFloat()
                drawRect(color, Offset(i * (bw + gap) + gap / 2, size.height - h), Size(bw, h))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(labels.firstOrNull() ?: "", style = MaterialTheme.typography.labelSmall)
            Text(labels.lastOrNull() ?: "", style = MaterialTheme.typography.labelSmall)
        }
    }
}

/** HTML preview with JavaScript, file and network access disabled. */
@Composable
fun HtmlPreview(html: String, modifier: Modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 600.dp)) {
    AndroidView(factory = { c ->
        WebView(c).apply {
            settings.javaScriptEnabled = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.blockNetworkLoads = true
        }
    }, update = { it.loadDataWithBaseURL(null, "<meta name=viewport content='width=device-width'><style>body{font-family:sans-serif;padding:8px}</style>$html", "text/html", "utf-8", null) }, modifier = modifier)
}

suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }
