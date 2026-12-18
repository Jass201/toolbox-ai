package com.toolboxai.app.ui.search

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.toolboxai.app.data.ToolRepository
import com.toolboxai.app.data.db.ChatDao
import com.toolboxai.app.data.db.FileDao
import com.toolboxai.app.ui.Nav
import com.toolboxai.app.ui.common.SectionHeader
import com.toolboxai.app.ui.common.ToolIconBadge
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** Global search across saved tools, built-in tools, recent files and conversations. */
@HiltViewModel
class SearchViewModel @Inject constructor(val tools: ToolRepository, files: FileDao, chat: ChatDao) : ViewModel() {
    val saved = tools.observeTools().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val recents = files.recents().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val conversations = chat.conversations().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(nav: Nav, vm: SearchViewModel = hiltViewModel()) {
    var q by remember { mutableStateOf("") }
    val saved by vm.saved.collectAsStateWithLifecycle()
    val recents by vm.recents.collectAsStateWithLifecycle()
    val convs by vm.conversations.collectAsStateWithLifecycle()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    fun m(s: String) = q.isNotBlank() && s.contains(q.trim(), ignoreCase = true)

    Scaffold(topBar = {
        TopAppBar(navigationIcon = { IconButton(onClick = { nav.back() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } }, title = {
            TextField(q, { q = it }, placeholder = { Text("Search tools, files, chats") }, singleLine = true, modifier = Modifier.fillMaxWidth().focusRequester(focus),
                colors = TextFieldDefaults.colors(focusedContainerColor = MaterialTheme.colorScheme.surface, unfocusedContainerColor = MaterialTheme.colorScheme.surface))
        })
    }) { pad ->
        LazyColumn(Modifier.padding(pad)) {
            val t = saved.filter { m(it.name) || m(it.description) }
            val b = vm.tools.builtins.filter { m(it.name) || m(it.description) }
            val f = recents.filter { m(it.name) }
            val c = convs.filter { m(it.title) }
            if (t.isNotEmpty()) { item { SectionHeader("My tools") }; items(t, key = { "t" + it.id }) { x -> ListItem(leadingContent = { ToolIconBadge(x.icon, size = 36) }, headlineContent = { Text(x.name) }, modifier = Modifier.clickable { nav.tool(x.id) }) } }
            if (b.isNotEmpty()) { item { SectionHeader("Toolbox") }; items(b, key = { "b" + it.id }) { x -> ListItem(leadingContent = { ToolIconBadge(x.icon, size = 36) }, headlineContent = { Text(x.name) }, supportingContent = { Text(x.category) }, modifier = Modifier.clickable { nav.tool(x.id) }) } }
            if (f.isNotEmpty()) { item { SectionHeader("Recent files") }; items(f, key = { "f" + it.uri }) { x -> ListItem(leadingContent = { Icon(Icons.Outlined.Description, null) }, headlineContent = { Text(x.name) }, modifier = Modifier.clickable { nav.view(Uri.parse(x.uri)) }) } }
            if (c.isNotEmpty()) { item { SectionHeader("Conversations") }; items(c, key = { "c" + it.id }) { x -> ListItem(leadingContent = { Icon(Icons.Outlined.ChatBubbleOutline, null) }, headlineContent = { Text(x.title) }, modifier = Modifier.clickable { nav.assistant() }) } }
            if (q.isNotBlank() && t.isEmpty() && b.isEmpty() && f.isEmpty() && c.isEmpty()) item {
                ListItem(headlineContent = { Text("Ask the assistant to build “$q”") }, leadingContent = { Icon(Icons.Outlined.AutoAwesome, null) }, modifier = Modifier.clickable { nav.assistant("Create a tool: $q") })
            }
        }
    }
}
