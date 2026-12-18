package com.toolboxai.app.ui.tools

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.engine.Value
import com.toolboxai.app.engine.formatNumber
import com.toolboxai.app.miniapp.Field
import com.toolboxai.app.ui.theme.MonoStyle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** Renders one declarative input component with Material 3 controls. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FieldInput(f: Field, value: Value?, onChange: (Value) -> Unit) {
    val ctx = LocalContext.current
    val text = value?.asText() ?: ""
    Column(Modifier.fillMaxWidth()) {
        when (f.component) {
            "text", "number" -> OutlinedTextField(
                value = text, onValueChange = { onChange(Value.Text(it)) }, label = { Text(f.label + if (f.required) "" else " (optional)") },
                placeholder = f.placeholder?.let { { Text(it) } }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = if (f.component == "number") KeyboardType.Decimal else KeyboardType.Text),
            )
            "multiline" -> OutlinedTextField(
                value = text, onValueChange = { onChange(Value.Text(it)) }, label = { Text(f.label) }, minLines = 4, maxLines = 14,
                textStyle = MonoStyle, modifier = Modifier.fillMaxWidth(), placeholder = f.placeholder?.let { { Text(it) } },
            )
            "dropdown" -> {
                var open by remember { mutableStateOf(false) }
                ExposedDropdownMenuBox(expanded = open, onExpandedChange = { open = it }) {
                    OutlinedTextField(value = text, onValueChange = {}, readOnly = true, label = { Text(f.label) },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) },
                        modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth())
                    ExposedDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                        f.options.forEach { o -> DropdownMenuItem(text = { Text(o) }, onClick = { onChange(Value.Text(o)); open = false }) }
                    }
                }
            }
            "checkbox" -> Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = truthy(value), onCheckedChange = { onChange(Value.Bool(it)) }); Text(f.label)
            }
            "switch" -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(f.label, Modifier.weight(1f)); Switch(checked = truthy(value), onCheckedChange = { onChange(Value.Bool(it)) })
            }
            "slider" -> {
                val min = (f.min ?: 0.0).toFloat(); val max = (f.max ?: 100.0).toFloat()
                val v = (text.toFloatOrNull() ?: min).coerceIn(min, max)
                Text("${f.label}: ${formatNumber(v.toDouble())}", style = MaterialTheme.typography.bodyMedium)
                val steps = f.step?.let { s -> ((max - min) / s).toInt() - 1 }?.coerceAtLeast(0) ?: 0
                Slider(value = v, onValueChange = { onChange(Value.Number(it.toDouble().let { d -> f.step?.let { s -> Math.round(d / s) * s } ?: d })) }, valueRange = min..max, steps = steps)
            }
            "date" -> {
                var show by remember { mutableStateOf(false) }
                OutlinedTextField(value = text, onValueChange = { onChange(Value.Text(it)) }, label = { Text("${f.label} (YYYY-MM-DD)") }, singleLine = true,
                    trailingIcon = { IconButton(onClick = { show = true }) { Icon(Icons.Outlined.CalendarMonth, "Pick date") } }, modifier = Modifier.fillMaxWidth())
                if (show) {
                    val init = runCatching { LocalDate.parse(text).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull()
                    val state = rememberDatePickerState(initialSelectedDateMillis = init)
                    DatePickerDialog(onDismissRequest = { show = false }, confirmButton = {
                        TextButton(onClick = { state.selectedDateMillis?.let { onChange(Value.Text(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString())) }; show = false }) { Text("OK") }
                    }) { DatePicker(state) }
                }
            }
            "file", "files", "image", "images" -> {
                val multiple = f.component == "files" || f.component == "images"
                val mimes = when { f.component.startsWith("image") -> arrayOf("image/*"); f.accept.isNotEmpty() -> f.accept.map { if (it.endsWith("/")) "$it*" else it }.toTypedArray(); else -> arrayOf("*/*") }
                val current = (value as? Value.Files)?.uris ?: emptyList()
                fun keep(uris: List<Uri>) { uris.forEach { runCatching { ctx.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } } }
                val pickMany = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) { keep(uris); onChange(Value.Files(current + uris)) } }
                val pickOne = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) { keep(listOf(u)); onChange(Value.Files(listOf(u))) } }
                Text(f.label + if (f.required) "" else " (optional)", style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.height(4.dp))
                current.forEachIndexed { i, u ->
                    val info = remember(u) { runCatching { FileIO.info(ctx, u) }.getOrNull() }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (f.component.startsWith("image")) Icons.Outlined.Image else Icons.Outlined.Description, null, Modifier.size(20.dp))
                        Text("${i + 1}. ${info?.name ?: u.lastPathSegment}", Modifier.weight(1f).padding(horizontal = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (multiple && i > 0) IconButton(onClick = { onChange(Value.Files(current.toMutableList().apply { add(i - 1, removeAt(i)) })) }) { Icon(Icons.Outlined.ArrowUpward, "Move up") }
                        IconButton(onClick = { onChange(Value.Files(current - u)) }) { Icon(Icons.Outlined.Close, "Remove") }
                    }
                }
                OutlinedButton(onClick = { if (multiple) pickMany.launch(mimes) else pickOne.launch(mimes) }) {
                    Icon(Icons.Outlined.AttachFile, null); Spacer(Modifier.width(8.dp)); Text(if (current.isEmpty()) "Choose file${if (multiple) "s" else ""}" else if (multiple) "Add more" else "Replace")
                }
            }
        }
        f.help?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp)) }
    }
}

private fun truthy(v: Value?) = when (v) { is Value.Bool -> v.value; null -> false; else -> v.asText().lowercase() in setOf("true", "1", "yes", "on") }
