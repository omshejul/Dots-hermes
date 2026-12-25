package app.dotshermes.push

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.*
import app.dotshermes.ui.chat.rememberChatTick
import app.dotshermes.ui.dot.MenakaAvatar
import app.dotshermes.ui.theme.DotPalette
import app.dotshermes.ui.theme.DotPalettes
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

internal fun parseCheckin(checkin: String): Pair<String,List<String>>? = runCatching {
    val data = JSONObject(checkin)
    val question = data.getString("question").trim()
    val choices = data.getJSONArray("options")
    require(question.length in 1..180 && choices.length() in 2..4)
    val replies = List(choices.length()) { choices.getString(it).trim() }.distinct()
    require(replies.size >= 2 && replies.all { it.length in 1..60 })
    question to replies
}.getOrNull()

internal fun Ring.prompt(): Pair<String,List<String>> = parseCheckin(checkin)
    ?: ("How’s it going with “$title”?" to listOf("Done", "Working on it", "Not yet"))

@Composable internal fun AlarmReply(r: Ring, palette: DotPalette = DotPalettes.Sky, close: () -> Unit) {
    val (question, options) = remember(r) { r.prompt() }
    var draft by rememberSaveable(stateSaver=TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    var busy by remember { mutableStateOf(false) }
    var failed by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val tick = rememberChatTick()
    val phase = rememberInfiniteTransition(label="Sky").animateFloat(0f,1f,infiniteRepeatable(tween(3200,easing=LinearEasing)),label="Twinkle")
    val gold = Color(0xffffe3ab)
    val ink = Color(0xff261e40)
    val edge = Color(0x42ffffff)
    val text = quotePrompt(question, draft.text)
    val tooLong = text.length > app.dotshermes.attach.SHARE_TEXT_LIMIT
    val canSend = draft.text.isNotBlank() && !busy && !tooLong
    BackHandler { if (!busy) close() }
    Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
        Horizon(false,phase)
        Column(Modifier.widthIn(max=500.dp).fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal=16.dp)) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min=maxHeight).padding(vertical=16.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        MenakaAvatar(palette, Modifier.size(48.dp))
                        Column(Modifier.padding(start=10.dp)) {
                            Text("Menaka",color=Color.White,fontWeight=FontWeight.SemiBold,fontSize=16.sp)
                            Text("Just now",color=Color(0xffd6cee9),fontSize=12.sp)
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    val bubble = RoundedCornerShape(5.dp,22.dp,22.dp,22.dp)
                    Text(question,Modifier.fillMaxWidth(.92f).wrapContentWidth(Alignment.Start)
                        .background(Color(0xeb363250),bubble).border(1.dp,edge,bubble).padding(16.dp,13.dp),
                        color=Color.White,fontSize=17.sp,lineHeight=23.sp)
                    Spacer(Modifier.weight(1f))
                    Spacer(Modifier.height(22.dp))
                    options.forEach { choice ->
                        val selected = draft.text == choice
                        val shape = RoundedCornerShape(22.dp,22.dp,5.dp,22.dp)
                        val color by androidx.compose.animation.animateColorAsState(if(selected) gold else Color(0xf444356e),label="Reply")
                        Spacer(Modifier.height(8.dp))
                        Text(choice,Modifier.align(Alignment.End).clip(shape).background(color).border(1.dp,edge,shape)
                            .clickable(enabled=!busy) {
                                if (!selected) tick()
                                draft = TextFieldValue(choice,TextRange(choice.length))
                                failed = false
                            }.heightIn(min=48.dp).wrapContentHeight().padding(18.dp,10.dp),
                            color=if(selected) ink else Color.White,fontSize=16.sp)
                    }
                }
            }
            if (tooLong) Text("Reply and question exceed 16,000 characters. Shorten the reply.", color=gold)
            else if (failed) Text("Couldn’t confirm delivery. Check chat or retry.",color=gold,modifier=Modifier.padding(bottom=8.dp))
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                BasicTextField(draft,{ draft=it; failed=false },enabled=!busy,maxLines=4,
                    modifier=Modifier.weight(1f).background(Color(0xfa292441),RoundedCornerShape(26.dp))
                        .border(1.dp,edge,RoundedCornerShape(26.dp)).heightIn(min=52.dp).wrapContentHeight().padding(18.dp,12.dp),
                    textStyle=TextStyle(color=Color.White,fontSize=16.sp),cursorBrush=SolidColor(gold),
                    decorationBox={ field -> Box {
                        if(draft.text.isEmpty()) Text("Message Menaka",color=Color(0xffc8bfd9),fontSize=16.sp)
                        field()
                    } })
                IconButton(enabled=canSend,modifier=Modifier.size(50.dp).background(if(canSend) gold else Color(0xff403760),CircleShape),
                    onClick={
                        if (busy) return@IconButton
                        tick()
                        busy=true
                        val id = UUID.nameUUIDFromBytes("${r.agent}/${r.id}/${r.at}/$text".toByteArray()).toString()
                        scope.launch {
                            failed = !runCatching { QuickReply.sendToOwner(r.agent,text,id) }.getOrDefault(false)
                            busy=false
                            if (!failed) close()
                        }
                    }) {
                    if(busy) CircularProgressIndicator(Modifier.size(22.dp),color=gold)
                    else Icon(Icons.Default.ArrowUpward,"Send",tint=if(canSend) ink else Color(0xffafa6c9))
                }
            }
            TextButton(onClick={ tick(); close() },enabled=!busy,modifier=Modifier.align(Alignment.CenterHorizontally)) {
                Text("Skip",color=Color(0xffddd5ef))
            }
        }
    }
}
