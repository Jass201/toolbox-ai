package com.toolboxai.app.ui

import android.net.Uri
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.toolboxai.app.R
import com.toolboxai.app.ui.activity.ActivityScreen
import com.toolboxai.app.ui.assistant.AssistantScreen
import com.toolboxai.app.ui.builder.AppBuilderScreen
import com.toolboxai.app.ui.discover.DiscoverScreen
import com.toolboxai.app.ui.editor.DocumentEditorScreen
import com.toolboxai.app.ui.editor.PdfEditorScreen
import com.toolboxai.app.ui.editor.PresentationEditorScreen
import com.toolboxai.app.ui.editor.SpreadsheetEditorScreen
import com.toolboxai.app.ui.files.FilesScreen
import com.toolboxai.app.ui.search.SearchScreen
import com.toolboxai.app.ui.settings.SettingsScreen
import com.toolboxai.app.ui.tools.MyToolsScreen
import com.toolboxai.app.ui.tools.ToolScreen
import com.toolboxai.app.ui.tools.WorkflowBuilderScreen
import com.toolboxai.app.ui.viewer.ViewerScreen

enum class TopDest(val route: String, val label: Int, val icon: ImageVector, val selectedIcon: ImageVector) {
    ASSISTANT("assistant", R.string.nav_assistant, Icons.Outlined.AutoAwesome, Icons.Filled.AutoAwesome),
    TOOLS("tools", R.string.nav_tools, Icons.Outlined.Handyman, Icons.Filled.Handyman),
    FILES("files", R.string.nav_files, Icons.Outlined.Folder, Icons.Filled.Folder),
    BUILDER("builder", R.string.nav_builder, Icons.Outlined.Android, Icons.Filled.Android),
    DISCOVER("discover", R.string.nav_discover, Icons.Outlined.Explore, Icons.Filled.Explore),
    ACTIVITY("activity", R.string.nav_activity, Icons.Outlined.History, Icons.Filled.History),
}

/** Navigation helpers shared by all screens. */
class Nav(private val nav: NavHostController) {
    fun back() = nav.popBackStack()
    fun tool(id: String) = nav.navigate("tool/${Uri.encode(id)}")
    fun editTool(id: String) = nav.navigate("assistant?editTool=${Uri.encode(id)}")
    fun workflowBuilder(id: String? = null) = nav.navigate("workflow" + (id?.let { "?id=${Uri.encode(it)}" } ?: ""))
    fun view(uri: Uri) = nav.navigate("viewer?uri=${Uri.encode(uri.toString())}")
    fun docEditor(uri: Uri? = null) = nav.navigate("edit/doc" + (uri?.let { "?uri=${Uri.encode(it.toString())}" } ?: ""))
    fun sheetEditor(uri: Uri? = null) = nav.navigate("edit/sheet" + (uri?.let { "?uri=${Uri.encode(it.toString())}" } ?: ""))
    fun slidesEditor(uri: Uri? = null) = nav.navigate("edit/slides" + (uri?.let { "?uri=${Uri.encode(it.toString())}" } ?: ""))
    fun pdfEditor(uri: Uri) = nav.navigate("edit/pdf?uri=${Uri.encode(uri.toString())}")
    fun settings() = nav.navigate("settings")
    fun search() = nav.navigate("search")
    fun builder(prefill: String? = null) = nav.navigate("builder" + (prefill?.let { "?prefill=${Uri.encode(it)}" } ?: "")) { launchSingleTop = true }
    fun assistant(prompt: String? = null) = nav.navigate("assistant" + (prompt?.let { "?prompt=${Uri.encode(it)}" } ?: "")) { launchSingleTop = true }
    fun top(d: TopDest) = nav.navigate(d.route) {
        popUpTo(nav.graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true; restoreState = true
    }
}

@Composable
fun AppRoot(incomingUri: Uri?, onIncomingConsumed: () -> Unit) {
    val navController = rememberNavController()
    val nav = Nav(navController)
    val entry by navController.currentBackStackEntryAsState()
    val currentRoute = entry?.destination?.route?.substringBefore('?')?.substringBefore('/')

    LaunchedEffect(incomingUri) {
        incomingUri?.let { nav.view(it); onIncomingConsumed() }
    }
    com.toolboxai.app.ui.update.UpdatePrompt()

    NavigationSuiteScaffold(
        navigationSuiteItems = {
            TopDest.entries.forEach { d ->
                val selected = currentRoute == d.route
                item(
                    selected = selected,
                    onClick = { nav.top(d) },
                    icon = { Icon(if (selected) d.selectedIcon else d.icon, null) },
                    label = { Text(stringResource(d.label)) },
                )
            }
        },
    ) {
        NavHost(navController, startDestination = "assistant?editTool={editTool}&prompt={prompt}") {
            composable("assistant?editTool={editTool}&prompt={prompt}", arguments = listOf(
                navArgument("editTool") { type = NavType.StringType; nullable = true; defaultValue = null },
                navArgument("prompt") { type = NavType.StringType; nullable = true; defaultValue = null },
            )) { AssistantScreen(nav, it.arguments?.getString("editTool"), it.arguments?.getString("prompt")) }
            composable("tools") { MyToolsScreen(nav) }
            composable("files") { FilesScreen(nav) }
            composable("builder?prefill={prefill}", arguments = listOf(navArgument("prefill") { type = NavType.StringType; nullable = true; defaultValue = null })) {
                AppBuilderScreen(nav, it.arguments?.getString("prefill"))
            }
            composable("discover") { DiscoverScreen(nav) }
            composable("activity") { ActivityScreen(nav) }
            composable("settings") { SettingsScreen(nav) }
            composable("search") { SearchScreen(nav) }
            composable("tool/{id}") { ToolScreen(nav, Uri.decode(it.arguments?.getString("id") ?: "")) }
            composable("workflow?id={id}", arguments = listOf(navArgument("id") { type = NavType.StringType; nullable = true; defaultValue = null })) {
                WorkflowBuilderScreen(nav, it.arguments?.getString("id"))
            }
            composable("viewer?uri={uri}") { ViewerScreen(nav, Uri.parse(Uri.decode(it.arguments?.getString("uri") ?: ""))) }
            composable("edit/doc?uri={uri}", arguments = listOf(navArgument("uri") { type = NavType.StringType; nullable = true; defaultValue = null })) {
                DocumentEditorScreen(nav, it.arguments?.getString("uri")?.let { u -> Uri.parse(Uri.decode(u)) })
            }
            composable("edit/sheet?uri={uri}", arguments = listOf(navArgument("uri") { type = NavType.StringType; nullable = true; defaultValue = null })) {
                SpreadsheetEditorScreen(nav, it.arguments?.getString("uri")?.let { u -> Uri.parse(Uri.decode(u)) })
            }
            composable("edit/slides?uri={uri}", arguments = listOf(navArgument("uri") { type = NavType.StringType; nullable = true; defaultValue = null })) {
                PresentationEditorScreen(nav, it.arguments?.getString("uri")?.let { u -> Uri.parse(Uri.decode(u)) })
            }
            composable("edit/pdf?uri={uri}") { PdfEditorScreen(nav, Uri.parse(Uri.decode(it.arguments?.getString("uri") ?: ""))) }
        }
    }
}
