package app.dotshermes.push

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import app.dotshermes.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.*
import kotlin.random.Random

private val ivory = Color(0xFFFFF3DA)
private val gold = Color(0xFFFFE3AB)
internal fun alarmChoice(progress: Float) = when {
    progress <= -.72f -> "snooze"
    progress >= .72f -> "stop"
    else -> null
}

@Composable internal fun Horizon(day: Boolean, phase: State<Float>) {
    val grain = remember {
        val rng = Random(123)
        val pixels = IntArray(384*768) {
            val a = rng.nextInt(30)-rng.nextInt(30)
            (abs(a) shl 24) or if (a < 0) 0 else 0xffffff
        }
        android.graphics.Bitmap.createBitmap(pixels,384,768,android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    val sky = if (day) listOf(0xff1c0e25,0xff522038,0xff83364c,0xffff9966,0xff41132b,0xff170c20)
        else listOf(0xff0c0b26,0xff241f50,0xff443574,0xff9973bd,0xff312359,0xff0f0f28)
    val hills = if (day) listOf(0xffb84e49,0xff843043,0xff592139,0xff33132e,0xff1a0d20)
        else listOf(0xff715693,0xff534080,0xff382864,0xff241c47,0xff12112c)
    Canvas(Modifier.fillMaxSize()) {
        val w=size.width
        val h=size.height
        drawRect(Brush.verticalGradient(*sky.mapIndexed { i,c -> listOf(0f,.34f,.54f,.69f,.78f,1f)[i] to Color(c) }.toTypedArray()))
        val rng = Random(42)
        repeat(450) { drawCircle(ivory.copy(alpha=rng.nextFloat()*.7f),w*rng.nextFloat()*.0026f,Offset(w*rng.nextFloat(),h*rng.nextFloat()*.7f)) }
        val sun=Offset(w*if(day) .49f else .73f,h*.65f)
        drawCircle(Brush.radialGradient(listOf(gold,Color(0x00FFA263)),sun,w*.34f),w*.34f,sun)
        drawCircle(gold, w*if(day) .10f else .062f,sun)
        hills.forEachIndexed { j,color ->
            val path=Path().apply {
                moveTo(0f,h)
                for(k in 0..632 step 2) lineTo(k*w/632,h*(813+j*34+sin(k/114f+j*2)*27+sin(k/52f+j)*9+sin(k/17f)*2)/1190)
                lineTo(w,h)
                close()
            }
            drawPath(path,Color(color))
        }
        drawImage(grain,dstSize=IntSize(w.toInt(),h.toInt()))
    }
    Canvas(Modifier.fillMaxSize()) {
        val rng = Random(27)
        repeat(20) { i ->
            val a = .55f + .44f*sin(phase.value*2f*PI.toFloat()+i)
            val c = Offset(size.width*(if(i%2==0) .03f else .78f)+size.width*rng.nextFloat()*.18f,size.height*rng.nextFloat()*.64f)
            val r = (3.5f+rng.nextFloat()*4f).dp.toPx()*(.55f+.55f*a)
            if (c.y in size.height*.36f..size.height*.59f && c.x in size.width*.09f..size.width*.91f) return@repeat
            val light = gold.copy(alpha=a)
            drawCircle(Brush.radialGradient(listOf(light.copy(alpha=a*.65f),Color.Transparent),c,r*2),r*2,c)
            drawPath(Path().apply {
                moveTo(c.x,c.y-r)
                quadraticTo(c.x+r*.18f,c.y-r*.18f,c.x+r,c.y)
                quadraticTo(c.x+r*.18f,c.y+r*.18f,c.x,c.y+r)
                quadraticTo(c.x-r*.18f,c.y+r*.18f,c.x-r,c.y)
                quadraticTo(c.x-r*.18f,c.y-r*.18f,c.x,c.y-r)
            },ivory.copy(alpha=a))
        }
    }
}

@Composable internal fun AlarmFace(r: Ring, act: (String)->Unit) {
    val time = Instant.ofEpochMilli(r.at).atZone(ZoneId.systemDefault())
    val day = time.hour in 5..17
    val phase = rememberInfiniteTransition(label="Sky").animateFloat(0f,1f,infiniteRepeatable(tween(3200,easing=LinearEasing)),label="Twinkle")
    val zone = LocalContext.current
    val clock = if(android.text.format.DateFormat.is24HourFormat(zone)) "HH:mm" else "h:mm"
    val serif = remember { FontFamily(Font(R.font.gelasio)) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val scale = minOf(maxWidth/316.dp,maxHeight/595.dp,1.32f).coerceAtLeast(.8f)
        Horizon(day,phase)
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal=16.dp*scale,vertical=0.dp),horizontalAlignment=Alignment.CenterHorizontally) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),horizontalAlignment=Alignment.CenterHorizontally) {
                Spacer(Modifier.height((if(day) 46.dp else 38.dp)*scale))
                Image(painterResource(R.drawable.menaka),null,Modifier.size((if(day) 64.dp else 54.dp)*scale)
                    .background(Brush.radialGradient(listOf(Color(0x66FFD083),Color.Transparent))))
                Text("Menaka",color=ivory,fontSize=(13*scale).sp)
                Spacer(Modifier.height((if(day) 18.dp else 21.dp)*scale))
                Text(time.format(DateTimeFormatter.ofPattern(clock)), style=TextStyle(
                    color=ivory,fontFamily=if(day) FontFamily.SansSerif else serif,
                    fontFeatureSettings="onum",fontSize=((if(day) 47 else 80)*scale/LocalDensity.current.fontScale).sp,
                    letterSpacing=((if(day) -2 else -4)*scale).sp),maxLines=1)
                Spacer(Modifier.height(5.dp*scale))
                Text(time.format(DateTimeFormatter.ofPattern("EEEE, d MMMM")),color=ivory,fontSize=(13*scale).sp)
                Spacer(Modifier.height((if(day) 24.dp else 30.dp)*scale))
                val shadow=Shadow(Color(0xCC210F23),Offset(0f,2f),9f)
                Text(r.title,Modifier.widthIn(max=(if(day) 252.dp else 278.dp)*scale),style=TextStyle(color=ivory,fontSize=((if(day) 31 else 25)*scale).sp,
                    lineHeight=((if(day) 35 else 29)*scale).sp,letterSpacing=(-.8f*scale).sp,
                    fontFamily=if(day) serif else FontFamily.SansSerif,fontWeight=if(day) FontWeight.Normal else FontWeight.SemiBold,
                    textAlign=TextAlign.Center,shadow=shadow,lineBreak=androidx.compose.ui.text.style.LineBreak.Heading))
                if(r.description.isNotBlank()) Text(r.description,Modifier.widthIn(max=254.dp*scale).padding(top=10.dp*scale),
                    style=TextStyle(color=Color(0xE6F7EDF6),fontSize=(15*scale).sp,lineHeight=(21*scale).sp,
                        textAlign=TextAlign.Center,shadow=shadow,lineBreak=androidx.compose.ui.text.style.LineBreak.Heading))
            }
            var drag by remember { mutableFloatStateOf(0f) }
            var held by remember { mutableStateOf(false) }
            val position by animateFloatAsState(drag,if(held) snap() else spring(dampingRatio=.72f),label="Bell")
            BoxWithConstraints(Modifier.widthIn(max=440.dp).fillMaxWidth().height(76.dp*scale).background(Color(0x15FFFFFF),CircleShape)
                .border(1.dp,Color(0x44FFFFFF),CircleShape),contentAlignment=Alignment.Center) {
                val travel=with(LocalDensity.current) { (maxWidth/2 - 38.dp*scale).toPx().coerceAtLeast(1f) }
                Spacer(Modifier.matchParentSize().pointerInput(travel) {
                        detectHorizontalDragGestures(onDragStart={ held=true },onDragCancel={ held=false;drag=0f },
                            onDragEnd={ held=false;alarmChoice(drag)?.let(act);drag=0f }) { change,dx ->
                            change.consume()
                            drag=(drag+dx/travel).coerceIn(-1f,1f)
                        }
                    })
                Row(Modifier.fillMaxWidth().padding(horizontal=18.dp*scale),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {
                    Text("Snooze",color=ivory,fontWeight=FontWeight.SemiBold,fontSize=(15*scale).sp)
                    Text("‹",color=ivory,fontSize=(23*scale).sp)
                    Spacer(Modifier.width(59.dp*scale))
                    Text("›",color=ivory,fontSize=(23*scale).sp)
                    Text("Stop",color=ivory,fontWeight=FontWeight.SemiBold,fontSize=(15*scale).sp)
                }
                Box(Modifier.offset { IntOffset((position*travel).roundToInt(),0) }.size(62.dp*scale)
                    .semantics {
                        contentDescription="Alarm controls"
                        customActions=listOf(CustomAccessibilityAction("Snooze 9 minutes"){act("snooze");true},
                            CustomAccessibilityAction("Stop alarm"){act("stop");true})
                    }.background(when { drag < -.55f -> Color(0xffd6baf5); drag > .55f -> Color(0xffffc1b5); else -> gold },CircleShape),contentAlignment=Alignment.Center) {
                    Canvas(Modifier.fillMaxSize()) {
                        drawCircle(gold.copy(alpha=(1-phase.value)*.6f),size.width*(.5f+.22f*phase.value),
                            style=androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
                    }
                    Icon(Icons.Outlined.NotificationsActive,null,Modifier.size(32.dp).graphicsLayer {
                        rotationZ=if(phase.value<.25f) 15f*sin(phase.value*50.265f) else 0f
                    },tint=Color(0xff432713))
                }
            }
            Box(Modifier.height(56.dp*scale),contentAlignment=Alignment.TopCenter) {
                if (held) Text(when (alarmChoice(drag)) {
                "stop" -> "Release to stop"
                "snooze" -> "Release to snooze until " + java.time.LocalTime.now().plusMinutes(9).format(DateTimeFormatter.ofPattern(clock))
                else -> ""
            },Modifier.padding(top=10.dp*scale),color=ivory,fontSize=(13*scale).sp)
            }
        }
    }
}
