package com.toolboxai.app.ui.assistant

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.toolboxai.app.di.AppJson
import com.toolboxai.app.ui.Nav
import com.toolboxai.app.ui.common.*
import com.toolboxai.app.ui.theme.MonoStyle
import kotlinx.coroutines.launch

private val starters = listOf(
    "Create an app that merges multiple PDF files, allows page reordering and compresses the final document.",
    "Compress all selected images, rename them sequentially, create a PDF and save it in my Documents folder.",
    "Build a tip calculator that splits the bill between people",
    "Make a tool that converts CSV files to Excel and shows a preview",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AssistantScreen(nav: Nav, editToolId: String?, initialPrompt: String?, vm: AssistantViewModel = hiltViewModel()) {
    val messages by vm.messages.collectAsStateWithLifecycle()
    val convs by vm.conversations.collectAsStateWithLifecycle()
    var input by remember { mutableStateOf(initialPrompt ?: "") }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val clipboard = LocalClipboardManager.current
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(editToolId) { editToolId?.let { vm.startEditing(it) } }
    LaunchedEffect(Unit) { vm.refreshConfigured() }
    LaunchedEffect(messages.size, vm.busy) { if (messages.isNotEmpty()) list.animateScrollToItem(messages.size + 1) }
    LaunchedEffect(vm.error) { vm.error?.let { snackbar.showSnackbar(it); vm.error = null } }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { it.forEach(vm::attach) }
    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { input = (input + " " + it).trim() }
    }

    ModalNavigationDrawer(drawerState = drawer, drawerContent = {
        ModalDrawerSheet {
            Text("Conversations", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp))
            NavigationDrawerItem(label = { Text("New conversation") }, icon = { Icon(Icons.Outlined.Add, null) }, selected = false,
                onClick = { vm.newConversation(); scope.launch { drawer.close() } }, modifier = Modifier.padding(horizontal = 12.dp))
            LazyColumn {
                items(convs, key = { it.id }) { c ->
                    NavigationDrawerItem(label = { Text(c.title, maxLines = 1) }, selected = c.id == vm.conversationId.collectAsStateWithLifecycle().value,
                        onClick = { vm.open(c.id); scope.launch { drawer.close() } },
                        badge = { IconButton(onClick = { vm.deleteConversation(c.id) }) { Icon(Icons.Outlined.Delete, "Delete") } },
                        modifier = Modifier.padding(horizontal = 12.dp))
                }
            }
        }
    }) {
        Scaffold(snackbarHost = { SnackbarHost(snackbar) }, topBar = {
            TopAppBar(title = { Text(vm.editingTool?.let { "Editing ${it.name}" } ?: "Assistant") },
                navigationIcon = { IconButton(onClick = { scope.launch { drawer.open() } }) { Icon(Icons.Outlined.Menu, "Conversations") } },
                actions = {
                    if (vm.editingTool != null) TextButton(onClick = vm::stopEditing) { Text("Stop editing") }
                    IconButton(onClick = { nav.search() }) { Icon(Icons.Outlined.Search, "Search") }
                    IconButton(onClick = { vm.newConversation() }) { Icon(Icons.Outlined.AddComment, "New conversation") }
                    IconButton(onClick = { nav.settings() }) { Icon(Icons.Outlined.Settings, "Settings") }
                })
        }) { pad ->
            Column(Modifier.padding(pad).fillMaxSize().imePadding()) {
                LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (messages.isEmpty()) item {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("Describe what you need.", style = MaterialTheme.typography.headlineSmall)
                            Text("I build working tools from the operations in your toolbox, validate and test them, then save them to My Tools.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (!vm.configured) Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text("Connect an AI provider to start. Everything else in the app works offline.", Modifier.weight(1f))
                                    TextButton(onClick = { nav.settings() }) { Text("Set up") }
                                }
                            }
                            starters.forEach { s -> SuggestionChip(onClick = { input = s }, label = { Text(s, maxLines = 2) }) }
                        }
                    }
                    items(messages, key = { it.id }) { m ->
                        if (m.role == "user") Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            Column(Modifier.widthIn(max = 560.dp).clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.primaryContainer).padding(12.dp)) {
                                m.attachmentsJson?.let { j -> runCatching { AppJson.decodeFromString(kotlinx.serialization.builtins.ListSerializer(AttachmentMeta.serializer()), j) }.getOrNull()?.forEach { a ->
                                    Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Outlined.AttachFile, null, Modifier.size(16.dp)); Text(a.name, style = MaterialTheme.typography.labelMedium) } } }
                                if (m.text.isNotBlank()) SelectionContainer { Text(m.text) }
                            }
                        } else {
                            val p = m.payloadJson?.let { runCatching { AppJson.decodeFromString(MessagePayload.serializer(), it) }.getOrNull() }
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (m.text.isNotBlank()) SelectionContainer { MarkdownText(m.text) }
                                p?.draft?.let { d -> DraftCard(d, p.savedToolId, onSave = { vm.saveDraft(m.id, d) { id -> nav.tool(id) } }, onOpen = { id -> nav.tool(id) }) }
                                p?.runOutput?.let { out -> ValueView("code", "Result", com.toolboxai.app.engine.Value.Text(out)) }
                                p?.reply?.appSpec?.let { spec -> OutlinedButton(onClick = { nav.builder(spec.appName + ": " + spec.description + "\n" + spec.features.joinToString("\n") { "- $it" }) }) {
                                    Icon(Icons.Outlined.Android, null); Spacer(Modifier.width(8.dp)); Text("Open in App Builder") } }
                                p?.reply?.suggestions?.takeIf { it.isNotEmpty() }?.let { sugg -> sugg.take(3).forEach { s -> SuggestionChip(onClick = { input = s }, label = { Text(s) }) } }
                                Row {
                                    IconButton(onClick = { clipboard.setText(AnnotatedString(m.text)) }, Modifier.size(32.dp)) { Icon(Icons.Outlined.ContentCopy, "Copy", Modifier.size(18.dp)) }
                                    IconButton(onClick = { vm.speak(m.text) }, Modifier.size(32.dp)) { Icon(Icons.Outlined.VolumeUp, "Read aloud", Modifier.size(18.dp)) }
                                }
                            }
                        }
                    }
                    if (vm.busy) item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Spacer(Modifier.width(12.dp))
                            Text(vm.status ?: "Working…", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                            TextButton(onClick = vm::cancel) { Text("Stop") }
                        }
                    }
                }
                if (vm.attachments.isNotEmpty()) Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    vm.attachments.forEach { a -> InputChip(selected = false, onClick = { vm.attachments.remove(a) }, label = { Text(a.name, maxLines = 1) },
                        trailingIcon = { Icon(Icons.Outlined.Close, "Remove", Modifier.size(16.dp)) }) }
                }
                Surface(tonalElevation = 2.dp) {
                    Row(Modifier.padding(8.dp), verticalAlignment = Alignment.Bottom) {
                        IconButton(onClick = { picker.launch(arrayOf("*/*")) }) { Icon(Icons.Outlined.AttachFile, "Attach") }
                        OutlinedTextField(input, { input = it }, placeholder = { Text("Describe a tool, ask a question…") }, maxLines = 6, modifier = Modifier.weight(1f))
                        if (input.isBlank() && vm.attachments.isEmpty()) IconButton(onClick = {
                            runCatching { voice.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)) }
                        }) { Icon(Icons.Outlined.Mic, "Voice input") }
                        else IconButton(enabled = !vm.busy, onClick = { vm.send(input); input = "" }) { Icon(Icons.AutoMirrored.Outlined.Send, "Send") }
                    }
                }
            }
        }
    }

    vm.consentRequest?.let { (provider, files) ->
        AlertDialog(onDismissRequest = { vm.consent(false) }, icon = { Icon(Icons.Outlined.CloudUpload, null) }, title = { Text("Send to $provider?") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("The text content of these files (images as downscaled copies) will be sent to $provider to answer your request:")
                files.forEach { Text("• ${it.name} (${humanSize(it.size)})") }
                Text("Nothing is sent if you choose Don't send.", style = MaterialTheme.typography.bodySmall)
            } },
            confirmButton = { TextButton(onClick = { vm.consent(true) }) { Text("Send") } },
            dismissButton = { TextButton(onClick = { vm.consent(false) }) { Text("Don't send") } })
    }
}

@Composable
private fun DraftCard(d: com.toolboxai.app.ai.ToolDraft, savedId: String?, onSave: () -> Unit, onOpen: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ToolIconBadge(d.definition.icon)
                Column(Modifier.padding(start = 12.dp).weight(1f)) {
                    Text(d.definition.name, style = MaterialTheme.typography.titleMedium)
                    Text("${d.definition.kind} · v${d.definition.version} · ${d.definition.steps.size} step(s)", style = MaterialTheme.typography.labelMedium)
                }
            }
            Text(d.definition.description, style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (d.valid) StatusChip("Validated", "ok") else StatusChip("${d.errors.size} problem(s)", "error")
                when { d.testsTotal == 0 -> StatusChip("Needs a manual test", "neutral"); d.testsPassed == d.testsTotal -> StatusChip("Tests ${d.testsPassed}/${d.testsTotal}", "ok"); else -> StatusChip("Tests ${d.testsPassed}/${d.testsTotal}", "error") }
                if (d.definition.permissions.isNotEmpty()) StatusChip(d.definition.permissions.joinToString { it.lowercase().replace('_', ' ') }, "warn")
            }
            if (expanded) {
                Text("Inputs: " + d.definition.inputs.joinToString { "${it.label} (${it.component})" }, style = MaterialTheme.typography.bodySmall)
                Text("Steps: " + d.definition.steps.joinToString(" → ") { it.label ?: it.operation }, style = MaterialTheme.typography.bodySmall)
                (d.errors + d.warnings).forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, color = if (it in d.errors) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary) }
                d.tests.forEach { Text(it, style = MonoStyle) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (savedId != null) Button(onClick = { onOpen(savedId) }) { Text("Open tool") }
                else Button(enabled = d.valid && d.testStatus != "failed", onClick = onSave) { Text("Save to My Tools") }
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide details" else "Details") }
            }
            if (d.valid && d.testStatus == "failed") Text("Tests are failing, so this tool can't be published yet. Describe what's wrong and I'll fix it.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

/** Light markdown: code fences, headings, bullets, **bold**. */
@Composable
fun MarkdownText(text: String) {
    val parts = text.split("```")
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        parts.forEachIndexed { i, part ->
            if (i % 2 == 1) Text(part.substringAfter('\n', part).trimEnd(), style = MonoStyle, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest).padding(10.dp))
            else part.trim('\n').lines().forEach { l ->
                when {
                    l.startsWith("### ") || l.startsWith("## ") || l.startsWith("# ") -> Text(l.trimStart('#', ' '), style = MaterialTheme.typography.titleMedium)
                    l.trimStart().startsWith("- ") || l.trimStart().startsWith("* ") -> Text("•  " + bold(l.trimStart().drop(2)))
                    l.isBlank() -> Spacer(Modifier.height(2.dp))
                    else -> Text(bold(l))
                }
            }
        }
    }
}

private fun bold(s: String): AnnotatedString = androidx.compose.ui.text.buildAnnotatedString {
    var rest = s
    while (true) {
        val a = rest.indexOf("**"); val b = if (a >= 0) rest.indexOf("**", a + 2) else -1
        if (a < 0 || b < 0) { append(rest); break }
        append(rest.substring(0, a))
        pushStyle(androidx.compose.ui.text.SpanStyle(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)); append(rest.substring(a + 2, b)); pop()
        rest = rest.substring(b + 2)
    }
}

