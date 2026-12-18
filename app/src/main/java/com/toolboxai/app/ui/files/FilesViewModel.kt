package com.toolboxai.app.ui.files

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.toolboxai.app.data.db.FileDao
import com.toolboxai.app.data.db.FolderEntity
import com.toolboxai.app.data.db.RecentFileEntity
import com.toolboxai.app.engine.FileIO
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class FileItem(
    val uri: Uri, val name: String, val mime: String?, val size: Long, val modified: Long, val isDir: Boolean,
    val treeUri: Uri? = null, val docId: String? = null, val parentDocId: String? = null, val flags: Int = 0,
) {
    val canRename get() = flags and DocumentsContract.Document.FLAG_SUPPORTS_RENAME != 0
    val canDelete get() = flags and DocumentsContract.Document.FLAG_SUPPORTS_DELETE != 0
    val canMove get() = Build.VERSION.SDK_INT >= 24 && flags and DocumentsContract.Document.FLAG_SUPPORTS_MOVE != 0
}

enum class Category(val label: String) { DOCUMENTS("Documents"), IMAGES("Images"), AUDIO("Audio"), VIDEO("Video"), ARCHIVES("Archives"), DOWNLOADS("Downloads"), OTHER("Other") }
enum class SortBy { NAME, DATE, SIZE, TYPE }

fun categoryOf(name: String, mime: String?): Category {
    val ext = FileIO.extension(name)
    return when {
        mime?.startsWith("image/") == true -> Category.IMAGES
        mime?.startsWith("audio/") == true -> Category.AUDIO
        mime?.startsWith("video/") == true -> Category.VIDEO
        ext in setOf("zip", "7z", "tar", "gz", "tgz", "rar") -> Category.ARCHIVES
        ext in setOf("pdf", "doc", "docx", "odt", "rtf", "txt", "md", "xls", "xlsx", "ods", "csv", "ppt", "pptx", "odp", "json", "xml", "html", "css", "js", "ts", "py", "kt") -> Category.DOCUMENTS
        else -> Category.OTHER
    }
}

/**
 * File management through the Storage Access Framework: the user grants specific folders; scoped
 * READ_MEDIA_* permissions are only requested when browsing the Images/Audio/Video categories.
 */
@HiltViewModel
class FilesViewModel @Inject constructor(@ApplicationContext private val ctx: Context, private val dao: FileDao) : ViewModel() {
    val folders = dao.folders().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val recents = dao.recents().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val favorites = dao.favorites().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Breadcrumb stack: (treeUri, docId, displayName). Empty = home. */
    val path = mutableStateListOf<Triple<Uri, String, String>>()
    var items by mutableStateOf<List<FileItem>>(emptyList()); private set
    var category by mutableStateOf<Category?>(null); private set
    var loading by mutableStateOf(false); private set
    var sort by mutableStateOf(SortBy.NAME)
    var descending by mutableStateOf(false)
    var filter by mutableStateOf("")
    val selected = mutableStateListOf<FileItem>()
    var message by mutableStateOf<String?>(null)
    private var searchJob: Job? = null

    fun addFolder(tree: Uri) = viewModelScope.launch {
        runCatching { ctx.contentResolver.takePersistableUriPermission(tree, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        val name = androidx.documentfile.provider.DocumentFile.fromTreeUri(ctx, tree)?.name ?: tree.lastPathSegment ?: "Folder"
        dao.addFolder(FolderEntity(tree.toString(), name))
    }

    fun removeFolder(f: FolderEntity) = viewModelScope.launch {
        runCatching { ctx.contentResolver.releasePersistableUriPermission(Uri.parse(f.treeUri), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        dao.removeFolder(f)
    }

    fun home() { path.clear(); category = null; items = emptyList(); selected.clear() }

    fun openFolder(tree: Uri, docId: String? = null, name: String) {
        val id = docId ?: DocumentsContract.getTreeDocumentId(tree)
        category = null; path.add(Triple(tree, id, name)); refresh()
    }

    fun up(): Boolean { if (path.isEmpty() && category == null) return false; if (category != null) { home(); return true }; path.removeAt(path.lastIndex); if (path.isEmpty()) home() else refresh(); return true }

    fun refresh() {
        val top = path.lastOrNull() ?: return
        selected.clear()
        viewModelScope.launch { loading = true; items = withContext(Dispatchers.IO) { runCatching { list(top.first, top.second) }.getOrElse { message = "Folder not accessible: ${it.message}"; emptyList() } }; loading = false }
    }

    private fun list(tree: Uri, docId: String): List<FileItem> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val out = mutableListOf<FileItem>()
        ctx.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0); val mime = c.getString(2)
                out += FileItem(DocumentsContract.buildDocumentUriUsingTree(tree, id), c.getString(1) ?: "?", mime,
                    if (c.isNull(3)) -1 else c.getLong(3), if (c.isNull(4)) 0 else c.getLong(4), mime == DocumentsContract.Document.MIME_TYPE_DIR, tree, id, docId, c.getInt(5))
            }
        }
        return out
    }

    fun visible(): List<FileItem> {
        val f = items.filter { filter.isBlank() || it.name.contains(filter, true) }
        val cmp = when (sort) {
            SortBy.NAME -> compareBy<FileItem> { it.name.lowercase() }
            SortBy.DATE -> compareBy { it.modified }
            SortBy.SIZE -> compareBy { it.size }
            SortBy.TYPE -> compareBy { FileIO.extension(it.name) }
        }
        return f.sortedWith(compareByDescending<FileItem> { it.isDir }.then(if (descending) cmp.reversed() else cmp))
    }

    /** Media categories via MediaStore (needs READ_MEDIA_*), others by scanning granted folders. */
    fun openCategory(c: Category) {
        path.clear(); category = c; selected.clear()
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            loading = true
            items = withContext(Dispatchers.IO) {
                when (c) {
                    Category.IMAGES -> media(MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
                    Category.VIDEO -> media(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                    Category.AUDIO -> media(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)
                    Category.DOWNLOADS -> {
                        if (folders.value.none { it.name.contains("Download", true) }) message = "Add your Downloads folder (or a subfolder of it) to list downloads"
                        scanFolders(folderFilter = { it.name.contains("Download", true) }) { true }
                    }
                    else -> scanFolders { categoryOf(it.name, it.mime) == c }
                }
            }
            loading = false
        }
    }

    private fun media(collection: Uri): List<FileItem> {
        val out = mutableListOf<FileItem>()
        runCatching {
            ctx.contentResolver.query(collection, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED), null, null, "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")?.use { c ->
                while (c.moveToNext() && out.size < 3000) out += FileItem(ContentUris.withAppendedId(collection, c.getLong(0)), c.getString(1) ?: "?", c.getString(2), c.getLong(3), c.getLong(4) * 1000, false)
            }
        }.onFailure { message = "Allow media access to browse this category" }
        return out
    }

    /** Bounded recursive scan of the folders the user granted. */
    private suspend fun scanFolders(folderFilter: (FolderEntity) -> Boolean = { true }, match: (FileItem) -> Boolean): List<FileItem> {
        val out = mutableListOf<FileItem>(); var visited = 0
        suspend fun walk(tree: Uri, docId: String, depth: Int) {
            if (depth > 8 || visited > 5000 || out.size > 2000 || !kotlinx.coroutines.currentCoroutineContext().isActive) return
            for (f in runCatching { list(tree, docId) }.getOrDefault(emptyList())) {
                visited++
                if (f.isDir) walk(tree, f.docId!!, depth + 1) else if (match(f)) out += f
            }
        }
        folders.value.filter(folderFilter).forEach { fe -> val t = Uri.parse(fe.treeUri); runCatching { walk(t, DocumentsContract.getTreeDocumentId(t), 0) } }
        return out
    }

    fun search(q: String) {
        filter = q
        if (q.length < 2 || path.isEmpty()) return
        val top = path.last()
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            loading = true
            val found = withContext(Dispatchers.IO) {
                val out = mutableListOf<FileItem>()
                suspend fun walk(docId: String, depth: Int) {
                    if (depth > 6 || out.size > 500 || !kotlinx.coroutines.currentCoroutineContext().isActive) return
                    for (f in runCatching { list(top.first, docId) }.getOrDefault(emptyList())) { if (f.name.contains(q, true)) out += f; if (f.isDir) walk(f.docId!!, depth + 1) }
                }
                walk(top.second, 0); out
            }
            items = found; loading = false
        }
    }

    fun recordOpen(f: FileItem) = viewModelScope.launch {
        val existing = dao.get(f.uri.toString())
        dao.upsert(RecentFileEntity(f.uri.toString(), f.name, f.mime, f.size, favorite = existing?.favorite ?: false))
    }

    fun toggleFavorite(f: FileItem) = viewModelScope.launch {
        val e = dao.get(f.uri.toString()) ?: RecentFileEntity(f.uri.toString(), f.name, f.mime, f.size)
        dao.upsert(e.copy(favorite = !e.favorite))
    }

    fun rename(f: FileItem, newName: String) = op("Renamed") { DocumentsContract.renameDocument(ctx.contentResolver, f.uri, newName) ?: error("Provider refused rename") }

    fun createFolder(name: String) {
        val top = path.lastOrNull() ?: return
        op("Folder created") { DocumentsContract.createDocument(ctx.contentResolver, DocumentsContract.buildDocumentUriUsingTree(top.first, top.second), DocumentsContract.Document.MIME_TYPE_DIR, name) ?: error("Could not create folder") }
    }

    fun delete(list: List<FileItem>) = op("Deleted ${list.size} item(s)") { list.forEach { DocumentsContract.deleteDocument(ctx.contentResolver, it.uri) } }

    fun copyTo(list: List<FileItem>, targetTree: Uri, move: Boolean) = op(if (move) "Moved ${list.size} item(s)" else "Copied ${list.size} item(s)") {
        val targetDoc = DocumentsContract.buildDocumentUriUsingTree(targetTree, DocumentsContract.getTreeDocumentId(targetTree))
        list.filter { !it.isDir }.forEach { f ->
            val parent = f.treeUri?.let { t -> f.parentDocId?.let { DocumentsContract.buildDocumentUriUsingTree(t, it) } }
            if (move && f.canMove && parent != null && f.treeUri?.authority == targetTree.authority) {
                DocumentsContract.moveDocument(ctx.contentResolver, f.uri, parent, targetDoc) ?: error("Move failed")
            } else {
                FileIO.copyToTree(ctx, f.uri, targetTree, overwrite = false)
                if (move) DocumentsContract.deleteDocument(ctx.contentResolver, f.uri)
            }
        }
    }

    private fun op(success: String, block: () -> Unit) = viewModelScope.launch {
        val r = withContext(Dispatchers.IO) { runCatching(block) }
        message = r.fold({ success }, { "Failed: ${it.message}" }); selected.clear(); if (category == null) refresh()
    }

    fun storage(): Pair<Long, Long> = StatFs(Environment.getDataDirectory().path).let { it.totalBytes to it.availableBytes }
}
