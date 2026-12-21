package app.dotshermes.ui.chat

import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.dotshermes.attach.decodePreview
import app.dotshermes.data.model.ChatMessage
import app.dotshermes.data.model.MessageContent
import app.dotshermes.data.model.Sender
import app.dotshermes.ui.calendarDate
import app.dotshermes.ui.formatDate
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate

@Composable
internal fun ChatBrowser(
    nav: ChatNavigation, messages: List<ChatMessage>, agent: String, attachments: AttachmentControls?,
    cursor: Long?, more: Boolean, online: Boolean, onLoadOlder: () -> Unit,
) {
    val filter = nav.browser ?: return
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var date by remember { mutableStateOf<LocalDate?>(null) }
    var picking by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf<Pair<String, File>?>(null) }
    var loading by remember { mutableStateOf<String?>(null) }
    val thumbnails = remember { Semaphore(2) }
    val focus = remember { FocusRequester() }
    val pins = nav.pins
    val stars = nav.stars
    val media = filter == ChatFilter.Media
    val dayFilter = date
    val needle = query
    val results = key(filter, needle, dayFilter, pins, stars) {
        val hits by produceState<List<ChatHit>?>(null, messages) {
            value = withContext(Dispatchers.Default) { messages.searchChat(filter, needle, dayFilter, pins, stars) }
        }
        // Preserve the grid position while paging. Never keep a removed or edited result onscreen.
        remember(hits, messages) {
            val current = messages.associateBy { it.id }
            hits?.filter { current[it.message.id] == it.message }
        }
    }
    val remaining = more && when (filter) {
        ChatFilter.Pinned -> !messages.mapTo(hashSetOf()) { it.reference }.containsAll(pins)
        ChatFilter.Starred -> !messages.mapTo(hashSetOf()) { it.reference }.containsAll(stars)
        else -> true
    }

    fun open(hit: ChatHit) {
        if (hit.url != null) {
            runCatching { uriHandler.openUri(hit.url) }.onFailure {
                Toast.makeText(context, "Couldn’t open this link", Toast.LENGTH_SHORT).show()
            }
        } else if (attachments != null && loading == null) {
            val id = hit.message.id
            loading = id
            scope.launch {
                val file = attachments.load(id)
                if (file != null) opened = id to file
                else Toast.makeText(context, "Couldn’t load this file", Toast.LENGTH_SHORT).show()
                loading = null
            }
        }
    }

    fun close() { nav.browser = null }
    Dialog(onDismissRequest = ::close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Ink.Surface).systemBarsPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(::close) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Close search", tint = Ink.Primary) }
                BasicTextField(query, { query = it }, singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = Ink.Primary),
                    cursorBrush = SolidColor(Ink.Primary),
                    modifier = Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = "Search messages" }
                        .background(Ink.Fill, RoundedCornerShape(16.dp)).padding(horizontal = 14.dp, vertical = 12.dp),
                    decorationBox = { field ->
                        Box {
                            if (query.isEmpty()) Text("Search messages", color = Ink.Secondary, maxLines = 1)
                            field()
                        }
                    })
                if (query.isNotEmpty()) IconButton({ query = "" }) { Icon(Icons.Rounded.Close, "Clear search", tint = Ink.Primary) }
                IconButton({ picking = true }) { Icon(Icons.Rounded.DateRange, "Filter by date", tint = Ink.Primary) }
            }
            LaunchedEffect(Unit) { if (filter == ChatFilter.All) focus.requestFocus() }
            if (picking) {
                val day = date ?: LocalDate.now()
                DisposableEffect(day) {
                    val picker = android.app.DatePickerDialog(context, { _, y, m, d ->
                        date = LocalDate.of(y, m + 1, d)
                    }, day.year, day.monthValue - 1, day.dayOfMonth)
                    picker.setOnDismissListener { picking = false }
                    picker.show()
                    onDispose { picker.dismiss() }
                }
            }
            val palette = LocalDotPalette.current
            date?.let { day ->
                InputChip(selected = true, label = { Text(calendarDate(day, LocalDate.now())) },
                    onClick = { date = null }, modifier = Modifier.padding(start = 14.dp),
                    trailingIcon = { Icon(Icons.Rounded.Close, "Clear date", Modifier.size(17.dp)) })
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly) {
                ChatFilter.entries.forEach { tab ->
                    val current = filter == tab
                    Text(tab.name, style = MaterialTheme.typography.labelLarge, maxLines = 1,
                        color = if (current) palette.onBase else Ink.Primary,
                        modifier = Modifier.semantics { selected = current }.clip(RoundedCornerShape(16.dp))
                            .then(if (current) Modifier.background(palette.base) else Modifier)
                            .clickable(role = Role.Tab) { nav.browser = tab }
                            .padding(horizontal = 10.dp, vertical = 10.dp))
                }
            }
            val grid = key(filter, query, date) { rememberLazyGridState() }
            LazyVerticalGrid(if (media) GridCells.Adaptive(130.dp) else GridCells.Fixed(1),
                state = grid, contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().weight(1f)) {
                if (results != null) {
                    items(results, key = { it.key }) { hit ->
                        val message = hit.message
                        val jump = { nav.jump(message.reference) }
                        val canOpen = hit.url != null || (media || filter == ChatFilter.Files) && attachments != null
                        val activate = { if (canOpen) open(hit) else jump() }
                        if (media) {
                            MediaResult(message, attachments, thumbnails, loading == message.id, activate, jump)
                        } else {
                            SearchResult(hit, query, agent, canOpen, loading == message.id, activate, jump)
                        }
                    }
                    if (remaining) item(span = { GridItemSpan(maxLineSpan) }) {
                        // Loading the last visible result walks pages even when an entire page is hidden.
                        var stalled by remember(cursor, online) { mutableStateOf(false) }
                        LaunchedEffect(cursor, online, stalled) {
                            if (!stalled) {
                                delay(180)
                                onLoadOlder()
                                delay(10_000)
                                stalled = true
                            }
                        }
                        if (stalled) TextButton({ stalled = false }) { Text("Retry older messages") }
                        else Text("Looking through older messages…", Modifier.padding(14.dp), color = Ink.Secondary)
                    } else if (results.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                        Text("No matching messages", Modifier.padding(14.dp), color = Ink.Primary)
                    }
                }
            }
        }
        opened?.let { (id, file) ->
            val message = messages.find { it.id == id } ?: return@let
            val attachment = message.content as? MessageContent.File
            val mime = attachment?.mime ?: "audio/mp4"
            AttachmentViewer(file, attachment?.name ?: "Voice message", mime,
                external = { attachments?.open(file, mime) }, historyAgent = attachments?.historyAgent,
                receivedFile = attachment.takeIf { message.sender == Sender.Agent }) { opened = null }
        }
    }
}

@Composable
private fun JumpButton(onClick: () -> Unit) {
    IconButton(onClick) { Icon(Icons.Rounded.ChatBubbleOutline, "Show in chat", tint = Ink.Primary) }
}

@Composable
private fun MediaResult(
    message: ChatMessage, attachments: AttachmentControls?, gate: Semaphore, loading: Boolean,
    open: () -> Unit, jump: () -> Unit,
) {
    val file = message.content as? MessageContent.File
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, message.id, file?.localPath) {
        if (file?.isImage == true && attachments != null) gate.withPermit {
            val local = attachments.load(message.id) ?: return@withPermit
            value = withContext(Dispatchers.IO) { decodePreview(local, 360)?.asImageBitmap() }
        }
    }
    Column(Modifier.clip(RoundedCornerShape(14.dp)).background(Ink.Fill)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f).clickable(onClickLabel = "Open media", onClick = open),
            contentAlignment = Alignment.Center) {
            val image = bitmap
            val label = file?.name ?: "Voice message"
            if (image != null) Image(image, label, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(when {
                file?.isImage == true -> Icons.Rounded.Image
                file?.mime?.startsWith("video/") == true -> Icons.Rounded.Movie
                else -> Icons.Rounded.MusicNote
            }, label, Modifier.size(36.dp), tint = Ink.Primary)
            if (loading) CircularProgressIndicator(Modifier.size(28.dp))
        }
        Row(Modifier.padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(formatDate(message.sentAt, "dMMM"), Modifier.weight(1f), color = Ink.Primary,
                style = MaterialTheme.typography.labelMedium, maxLines = 1)
            JumpButton(jump)
        }
    }
}

@Composable
private fun SearchResult(
    hit: ChatHit, query: String, agent: String, canOpen: Boolean, loading: Boolean, activate: () -> Unit, jump: () -> Unit,
) {
    val message = hit.message
    val who = if (message.sender == Sender.User) "You" else message.speakerName ?: agent
    val text = hit.url ?: message.summary().orEmpty()
    val snippet = remember(text, query) {
        val needle = query.trim()
        val match = text.indexOf(needle, ignoreCase = true)
        val start = (match - 40).coerceAtLeast(0)
        val end = minOf(text.length, start + maxOf(260, needle.length + 40))
        buildAnnotatedString {
            if (start > 0) append("…")
            val offset = length - start
            append(text.substring(start, end).replace('\n', ' '))
            if (needle.isNotEmpty() && match >= 0) addStyle(SpanStyle(fontWeight = FontWeight.Bold),
                offset + match, offset + match + needle.length)
            if (end < text.length) append("…")
        }
    }
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = if (canOpen) "Open" else "Show in chat", onClick = activate)
        .padding(start = 6.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        if (canOpen) Icon(if (hit.url != null) Icons.Rounded.Link else Icons.AutoMirrored.Rounded.InsertDriveFile,
            null, Modifier.padding(end = 10.dp), tint = Ink.Primary)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("$who · ${formatDate(message.sentAt, "dMMMyjm")}", color = Ink.Secondary, maxLines = 1,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
            Text(snippet, color = Ink.Primary, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        if (loading) CircularProgressIndicator(Modifier.size(20.dp))
        if (canOpen) JumpButton(jump)
    }
}
