package app.dotshermes.push

import android.app.TimePickerDialog
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.device.RoutineLog
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.chat.ChatDoodles
import app.dotshermes.ui.displayName
import app.dotshermes.ui.dot.MenakaAvatar
import app.dotshermes.ui.theme.*
import app.dotshermes.widget.TaskWidget
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

@Composable
internal fun ReminderScreen(item: DueReminder, look: DotAppearance, action: (String) -> Unit) {
    val context = LocalContext.current
    key(item.agent, item.id) {
        if (item.voiceCall) {
            IncomingReminder(item, look, action)
            return@key
        }
        ReminderChat(item, look, { item.reply(it) },
            { until, label -> item.snooze(context, until, label) },
            record = { kind ->
                if (RoutineLog.enabled(context) && TaskWidget.owner()?.id == item.agent)
                    RoutineLog.record(context, kind)
            }, action = action)
    }
}

@Composable
internal fun ReminderChat(
    item: DueReminder, look: DotAppearance,
    reply: suspend (String) -> Boolean, snooze: suspend (Long, String) -> Boolean,
    record: (String) -> Unit,
    action: (String) -> Unit,
) {
    val prompt = remember(item) { if (item.group) null else parseCheckin(item.checkin) }
    var draft by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by rememberSaveable { mutableStateOf(false) }
    var sheet by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    fun submit(save: suspend () -> Boolean) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            if (runCatching { save() }.getOrDefault(false)) action("close")
            else {
                busy = false
                failed = true
            }
        }
    }
    fun send(text: String) {
        if (text.isNotBlank()) submit { reply(text.trim()) }
    }
    BackHandler(enabled = busy) {}
    val accent = LocalDotPalette.current.deep.readableAccent(Ink.dark)
    val tint = look.palette.base.copy(alpha = if (Ink.dark) .17f else .08f).compositeOver(Ink.Surface)
    val muted = Ink.Primary.copy(alpha = .68f)
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to tint, .46f to Ink.Surface)),
        contentAlignment = Alignment.TopCenter) {
        Box(Modifier.fillMaxSize().alpha(if (Ink.dark) .76f else .88f)) { ChatDoodles(look.doodles) }
        Column(Modifier.widthIn(max = 560.dp).fillMaxSize().safeDrawingPadding().imePadding()
            .padding(horizontal = 15.dp).padding(bottom = 10.dp)) {
            val location = item.place.isNotEmpty()
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 7.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(if (location) Icons.Outlined.LocationOn else Icons.Outlined.Notifications,
                    null, Modifier.size(21.dp), tint = Ink.Primary)
                Text(if (location) "Location reminder" else "Reminder", Modifier.weight(1f).padding(start = 8.dp),
                    style = MaterialTheme.typography.labelLarge, color = Ink.Primary)
                FilledIconButton(onClick = { record("reminder_closed"); action("close") }, enabled = !busy,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = Ink.Primary.copy(alpha = .06f), contentColor = Ink.Primary)) {
                    Icon(Icons.Outlined.Close, "Close")
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val compact = maxHeight < 515.dp
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Spacer(Modifier.height(if (compact) 8.dp else 25.dp))
                    MenakaAvatar(look.palette, Modifier.size(if (compact) 52.dp else 72.dp))
                    Text(look.displayName, Modifier.padding(top = 9.dp, bottom = if (compact) 14.dp else 26.dp),
                        color = Ink.Primary, style = MaterialTheme.typography.titleMedium, fontSize = 18.sp)
                    ReminderBubble(item, prompt?.first, muted)
                    Spacer(Modifier.height(16.dp))
                    if (!item.group) {
                        Spacer(Modifier.weight(1f))
                        Column(Modifier.fillMaxWidth().padding(bottom = 15.dp),
                            horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (prompt == null) {
                                ReplyPill("Reply", accent, !busy, Icons.Outlined.ChatBubbleOutline) {
                                    focus.requestFocus()
                                    keyboard?.show()
                                }
                            } else for (choice in prompt.second) {
                                ReplyPill(choice, accent, !busy) { send(choice) }
                            }
                            ReplyPill("Remind me in…", accent, !busy, Icons.Outlined.AccessTime) {
                                focusManager.clearFocus()
                                sheet = true
                            }
                        }
                    }
                }
            }
            if (item.group) {
                GroupActions { tap ->
                    when (tap) {
                        "done" -> record("reminder_done")
                        "later", "tomorrow" -> record("reminder_later")
                    }
                    action(tap)
                }
            } else {
                if (failed) Text("Couldn’t save. Try again.", Modifier.padding(bottom = 8.dp),
                    color = MaterialTheme.colorScheme.error)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    OutlinedTextField(draft, { draft = it; failed = false },
                        Modifier.weight(1f).focusRequester(focus), enabled = !busy, maxLines = 3,
                        placeholder = { Text("Reply to ${look.displayName}", color = muted) },
                        shape = RoundedCornerShape(28.dp),
                        colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = Ink.Fill,
                            unfocusedContainerColor = Ink.Fill, focusedBorderColor = accent,
                            unfocusedBorderColor = Ink.Primary.copy(alpha = .14f), cursorColor = accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { send(draft) }))
                    FilledIconButton(onClick = { send(draft) }, enabled = draft.isNotBlank() && !busy,
                        modifier = Modifier.size(50.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = look.palette.base,
                            contentColor = look.palette.base.onAccent(), disabledContainerColor = Ink.Fill,
                            disabledContentColor = muted)) {
                        if (busy) CircularProgressIndicator(Modifier.size(22.dp), color = accent)
                        else Icon(Icons.Outlined.ArrowUpward, "Send")
                    }
                }
            }
        }
    }
    if (sheet) SnoozeSheet(accent, dismiss = { sheet = false }) { until, label ->
        sheet = false
        submit { snooze(until, label).also { if (it) record("reminder_snoozed") } }
    }
}

@Composable
private fun ReminderBubble(item: DueReminder, question: String?, muted: Color) {
    val body = item.body.removePrefix("Reminder: ")
    val title = body.substringBefore('\n')
    val context = body.substringAfter('\n', "").trim().replace('\n', ' ')
    // Some delivery paths already include the question in the transcript.
    val details = if (question != null && !body.contains(question, ignoreCase = true)) "$context $question".trim() else context
    val time = DateFormat.getTimeFormat(LocalContext.current).format(Date(item.at))
    val shape = RoundedCornerShape(7.dp, 24.dp, 24.dp, 24.dp)
    Column(Modifier.fillMaxWidth().padding(end = 23.dp)
        .background(Ink.AgentBubble, shape).border(1.dp, Ink.Primary.copy(alpha = .06f), shape)
        .padding(start = 19.dp, top = 20.dp, end = 19.dp, bottom = 14.dp)) {
        if (title.isNotEmpty()) Text(title, color = Ink.Primary, style = MaterialTheme.typography.headlineSmall,
            fontSize = 25.sp, letterSpacing = (-.7).sp)
        if (details.isNotEmpty()) Text(details, Modifier.padding(top = 8.dp), color = Ink.Primary,
            fontSize = 18.sp, lineHeight = 24.sp)
        Text(if (item.place.isEmpty()) time else "${item.place} · $time", Modifier.padding(top = 10.dp),
            color = muted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ReplyPill(label: String, accent: Color, enabled: Boolean, icon: ImageVector? = null, click: () -> Unit) {
    val color = LocalDotPalette.current.base.copy(alpha = if (Ink.dark) .21f else .07f).compositeOver(Ink.Surface)
    Surface(onClick = click, enabled = enabled, shape = RoundedCornerShape(23.dp, 23.dp, 6.dp, 23.dp),
        color = color, contentColor = accent, border = BorderStroke(1.dp, accent.copy(alpha = .3f))) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 18.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (icon != null) Icon(icon, null, Modifier.size(18.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun GroupActions(action: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Button(onClick = { action("done") }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Icon(Icons.Outlined.Check, null)
            Spacer(Modifier.width(8.dp))
            Text("Mark all done")
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((id, label) in listOf("later" to "In 2 hours", "tomorrow" to "Tomorrow")) {
                OutlinedButton(onClick = { action(id) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text(label, color = Ink.Primary, textAlign = TextAlign.Center)
                }
            }
        }
        Text("Applies to all reminders shown", color = Ink.Primary, style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { action("chat") }) { Text("Open chat", color = LocalDotPalette.current.deep) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SnoozeSheet(accent: Color, dismiss: () -> Unit, choose: (Long, String) -> Unit) {
    val context = LocalContext.current
    var custom by rememberSaveable { mutableStateOf(false) }
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(60_000 - value % 60_000)
            value = System.currentTimeMillis()
        }
    }
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = Ink.Raised,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        val clock = DateFormat.getTimeFormat(context)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
            .padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Remind me in…", Modifier.weight(1f), color = Ink.Primary, fontSize = 22.sp,
                    style = MaterialTheme.typography.headlineSmall)
                IconButton(onClick = dismiss) { Icon(Icons.Outlined.Close, "Cancel", tint = Ink.Primary) }
            }
            for (minutes in listOf(5, 15, 30, 60)) {
                val label = if (minutes == 60) "1 hour" else "$minutes minutes"
                val delayMs = minutes * 60_000L
                SnoozeRow(label, clock.format(Date(now + delayMs)), Ink.Primary) {
                    choose(System.currentTimeMillis() + delayMs, "Remind me in $label.")
                }
            }
            SnoozeRow("Custom time", null, accent) { custom = true }
        }
    }
    val theme = if (Ink.dark) android.R.style.Theme_Material_Dialog_Alert else android.R.style.Theme_Material_Light_Dialog_Alert
    if (custom) DisposableEffect(context, theme) {
        val initial = ZonedDateTime.now().plusHours(1)
        val picker = TimePickerDialog(context, theme, { _, hour, minute ->
            val current = ZonedDateTime.now()
            val today = current.with(LocalTime.of(hour, minute))
            val tomorrow = today <= current
            val target = if (tomorrow) today.plusDays(1) else today
            val time = target.format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)).lowercase(Locale.ROOT)
            val day = if (tomorrow) "tomorrow " else ""
            choose(target.toInstant().toEpochMilli(), "Remind me ${day}at $time.")
        }, initial.hour, initial.minute, DateFormat.is24HourFormat(context))
        picker.setOnDismissListener { custom = false }
        picker.show()
        onDispose { picker.dismiss() }
    }
}

@Composable
private fun SnoozeRow(label: String, time: String?, color: Color, click: () -> Unit) {
    Surface(onClick = click, color = Ink.Fill, shape = RoundedCornerShape(15.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 55.dp).padding(horizontal = 17.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium, color = color)
            if (time == null) Icon(Icons.Outlined.ChevronRight, null, tint = color)
            else Text(time, color = Ink.Primary.copy(alpha = .72f), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun IncomingReminder(item: DueReminder, look: DotAppearance, action: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(item) {
        delay(item.ringRemaining())
        action("close")
    }
    BackHandler { action("decline") }
    Column(Modifier.fillMaxSize().background(Brush.radialGradient(
        listOf(look.palette.base.copy(alpha = .45f).compositeOver(Color.Black), Color(0xff110e14))))
        .safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.weight(1f))
        Text("Incoming voice call", color = Color.White.copy(alpha = .74f))
        Spacer(Modifier.height(30.dp))
        MenakaAvatar(look.palette, Modifier.size(136.dp))
        Text(look.displayName, Modifier.padding(top = 20.dp), fontSize = 34.sp, color = Color.White)
        Spacer(Modifier.weight(1f))
        TextButton(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                if (runCatching { item.snooze(context, System.currentTimeMillis() + 600_000, "Call me in 10 minutes") }
                        .getOrDefault(false)) action("close") else busy = false
            }
        }) { Text("Snooze 10 min", color = Color.White) }
        Row(Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalArrangement = Arrangement.SpaceAround) {
            for (answer in listOf(false, true)) {
                val label = if (answer) "Answer" else "Decline"
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    FilledIconButton(onClick = { action(if (answer) "answer" else "decline") },
                        enabled = !busy, modifier = Modifier.size(68.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = if (answer) Color(0xff168755) else Color(0xffd93449))) {
                        Icon(if (answer) Icons.Outlined.Call else Icons.Outlined.CallEnd, label, tint = Color.White)
                    }
                    Text(label, Modifier.padding(top = 10.dp), color = Color.White)
                }
            }
        }
    }
}
