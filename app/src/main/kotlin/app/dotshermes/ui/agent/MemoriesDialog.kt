package app.dotshermes.ui.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import app.dotshermes.data.gateway.MemoryEntry
import app.dotshermes.data.gateway.MemoryFiles
import app.dotshermes.data.gateway.MemoryPage
import app.dotshermes.ui.chat.FileEntryRow
import app.dotshermes.ui.chat.FileFolderIcon
import app.dotshermes.ui.chat.FileTypeIcon
import app.dotshermes.ui.chat.ReadOnlyDocument
import app.dotshermes.ui.components.Hairline
import app.dotshermes.ui.theme.Ink

// Keep folder position while inspecting a note. No document, path or listing goes into saved state.
private class Listing {
    val scroll = LazyListState()
    var entries by mutableStateOf(emptyList<MemoryEntry>())
    var next by mutableStateOf<Int?>(0)
}

@Composable
internal fun MemoriesDialog(files: MemoryFiles, online: Boolean, close: () -> Unit) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val revision by files.revision.collectAsStateWithLifecycle()
    var path by remember(files) { mutableStateOf("") }
    fun up() {
        if (path.isEmpty()) close() else path = path.substringBeforeLast('/', "")
    }
    Dialog(onDismissRequest = ::up, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn,
    )) {
        Box(Modifier.fillMaxSize().background(Ink.Surface).windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.TopCenter) {
            if (lifecycle != Lifecycle.State.RESUMED) return@Box
            var refresh by remember { mutableIntStateOf(0) }
            val folders = remember(files, revision, refresh, online) { mutableMapOf<String, Listing>() }
            val note = path.endsWith(".md")
            Column(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (path.isNotEmpty()) IconButton(onClick = ::up) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Up one level", tint = Ink.Primary)
                    }
                    if (note) {
                        FileTypeIcon(path, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (note) path.substringAfterLast('/') else "Memories",
                        Modifier.weight(1f).padding(start = if (path.isEmpty()) 12.dp else 2.dp)
                            .semantics { heading() },
                        color = Ink.Primary, style = MaterialTheme.typography.titleMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = { refresh++ }, enabled = online) {
                        Icon(Icons.Rounded.Refresh, "Refresh", tint = if (online) Ink.Primary else Ink.Tertiary)
                    }
                    IconButton(onClick = close) { Icon(Icons.Rounded.Close, "Close memories", tint = Ink.Primary) }
                }
                if (path.isNotEmpty()) {
                    MemoryPath(if (note) path.substringBeforeLast('/', "") else path, note) { path = it }
                }
                Hairline(0.dp)
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    if (!online) {
                        Text("Reconnect to view memories.", color = Ink.Primary)
                    } else key(files, path, revision, refresh) {
                        val listing = remember { if (note) null else folders.getOrPut(path) { Listing() } }
                        MemoryContents(files, path, listing) { path = it }
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryPath(folder: String, note: Boolean, open: (String) -> Unit) {
    val scroll = rememberScrollState()
    LaunchedEffect(folder, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    val accent = MaterialTheme.colorScheme.secondary
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { open("") }) {
            FileFolderIcon("All memories")
        }
        val parts = folder.split('/').filter { it.isNotEmpty() }
        for ((i, part) in parts.withIndex()) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(16.dp), tint = Ink.Secondary)
            val here = !note && i == parts.lastIndex
            val target = if (here) Modifier else Modifier.clickable(role = Role.Button) {
                open(parts.take(i + 1).joinToString("/"))
            }
            Box(target.sizeIn(minHeight = 48.dp, minWidth = 48.dp).padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center) {
                Text(part, color = if (here) Ink.Primary else accent, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun MemoryContents(files: MemoryFiles, path: String, listing: Listing?, open: (String) -> Unit) {
    var offset by remember { mutableStateOf<Int?>(if (listing == null || listing.next == 0) 0 else null) }
    var error by remember { mutableStateOf<MemoryPage.Error?>(null) }
    var text by remember { mutableStateOf<String?>(null) }
    val loading = offset != null
    LaunchedEffect(offset) {
        val start = offset ?: return@LaunchedEffect
        error = null
        when (val page = files.load(path, start)) {
            is MemoryPage.Note -> text = page.text
            is MemoryPage.Directory -> if (listing != null) {
                listing.entries = (listing.entries + page.entries).distinctBy { it.name }
                listing.next = page.next
            }
            is MemoryPage.Error -> error = page
        }
        offset = null
    }
    val note = text
    val failure = error
    val rows = listing?.entries.orEmpty()
    when {
        note != null -> ReadOnlyDocument(path.substringAfterLast('/'), note)
        rows.isNotEmpty() && listing != null -> LazyColumn(Modifier.fillMaxSize(), state = listing.scroll) {
            items(rows, key = { it.name }) { entry ->
                FileEntryRow(entry.name, entry.folder) {
                    open(if (path.isEmpty()) entry.name else "$path/${entry.name}")
                }
                Hairline(56.dp)
            }
            if (listing.next != null) item {
                Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                    when {
                        loading -> CircularProgressIndicator(Modifier.size(24.dp))
                        failure != null -> MemoryError(failure) { offset = listing.next }
                        else -> TextButton(onClick = { offset = listing.next }) { Text("Show more") }
                    }
                }
            }
        }
        loading -> CircularProgressIndicator()
        failure != null -> MemoryError(failure) { offset = 0 }
        else -> Text(if (path.isEmpty()) "No memories yet." else "This folder is empty.", color = Ink.Primary)
    }
}

@Composable
private fun MemoryError(error: MemoryPage.Error, retry: () -> Unit) {
    Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(when (error) {
            MemoryPage.Error.Missing -> "This item has moved or been removed."
            MemoryPage.Error.Busy -> "Menaka is updating your notes. Try again in a moment."
            MemoryPage.Error.TooLarge -> "This note is too large to display."
            MemoryPage.Error.Unavailable -> "Couldn’t load your memories."
        }, textAlign = TextAlign.Center, color = Ink.Primary)
        if (error != MemoryPage.Error.TooLarge) TextButton(onClick = retry) { Text("Retry") }
    }
}
