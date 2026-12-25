package app.dotshermes.ui.chat

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.dotshermes.R
import app.dotshermes.ui.theme.Ink
import kotlin.math.roundToInt

internal val ComposerButtonSize = 40.dp

@Composable
internal fun ComposerMenu(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    zenSettings: (() -> Unit)?,
    onOpenRoom: (() -> Unit)?,
    onSend: ((String) -> Unit)?,
    onAttach: (Uri) -> Unit,
    onAlbum: (List<Uri>) -> Unit,
    onCamera: (() -> Unit)?,
    onBrowser: (() -> Unit)? = null,
    allowAttachment: () -> Boolean = { true },
) {
    val tick = rememberChatTick()
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) {
        if (it.size == 1) onAttach(it.first()) else if (it.isNotEmpty()) onAlbum(it)
    }
    val video = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { it?.let(onAttach) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(onAttach) }
    val label = if (zenSettings != null) "Attachments and settings" else stringResource(R.string.cd_suggestions)
    val pivot = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 0f else 1f
    val progress by animateFloatAsState(
        if (expanded) 1f else 0f,
        tween(if (expanded) 320 else 230, easing = CubicBezierEasing(.22f, .8f, .25f, 1f)),
        label = "Composer menu",
    )
    BackHandler(expanded) { onExpandedChange(false) }
    if (expanded || progress > 0f) {
        Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onExpandedChange(false) } })
    }
    Box(
        Modifier.fillMaxSize().imePadding().navigationBarsPadding().statusBarsPadding()
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.BottomStart,
    ) {
        val shape = RoundedCornerShape(20.dp + 26.dp * progress)
        val top = lerp(Ink.Fill, if (Ink.dark) Color(0xFF212122) else Color.White, progress)
        val bottom = lerp(Ink.Fill, if (Ink.dark) Color(0xFF28282A) else Color(0xFFF8F8FA), progress)
        val surface = if (expanded) Modifier.semantics {
            paneTitle = label
            dismiss { onExpandedChange(false); true }
        } else Modifier.clickable(role = Role.Button) { onExpandedChange(true) }
        Box(
            Modifier.shadow(3.dp + 11.dp * progress, shape)
                .background(Brush.verticalGradient(listOf(top, bottom)))
                .border(0.8.dp, Ink.Primary.copy(alpha = .10f * progress), shape)
                .then(surface)
                // Measure the menu at its final width so labels never reflow during the morph.
                // Both the clipping surface and its contents stay pinned to the button's bottom start.
                .layout { measurable, constraints ->
                    val content = measurable.measure(constraints)
                    val button = ComposerButtonSize.roundToPx()
                    val w = button + ((content.width - button) * progress).roundToInt()
                    val h = button + ((content.height - button) * progress).roundToInt()
                    layout(w, h) { content.placeRelative(0, h - content.height) }
                },
            contentAlignment = Alignment.BottomStart,
        ) {
            if (progress > 0f) {
                Column(
                    Modifier.width(if (zenSettings != null) 272.dp else 316.dp)
                        .graphicsLayer {
                            alpha = ((progress - .24f) / .70f).coerceIn(0f, 1f)
                            transformOrigin = TransformOrigin(pivot, 1f)
                            scaleX = .12f + .88f * progress
                            scaleY = scaleX
                        }
                        .verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                ) {
                    @Composable
                    fun Action(icon: ImageVector, text: String, click: () -> Unit) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 66.dp)
                                .clickable(enabled = expanded, role = Role.Button) {
                                    tick()
                                    onExpandedChange(false)
                                    click()
                                }.padding(horizontal = 22.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Box(Modifier.size(42.dp).background(Ink.Primary.copy(alpha = .075f), CircleShape),
                                contentAlignment = Alignment.Center) {
                                Icon(icon, null, Modifier.size(26.dp), tint = Ink.Primary)
                            }
                            Text(text, color = Ink.Primary, fontSize = 19.sp, lineHeight = 24.sp, letterSpacing = (-.25).sp)
                        }
                    }
                    if (onCamera != null) Action(Icons.Outlined.PhotoCamera, stringResource(R.string.attach_camera)) {
                        if (allowAttachment()) onCamera()
                    }
                    Action(Icons.Outlined.Photo, "Photos") {
                        if (allowAttachment()) photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }
                    Action(Icons.Outlined.Videocam, "Video") {
                        if (allowAttachment()) video.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                    }
                    Action(Icons.Outlined.AttachFile, if (zenSettings != null) "Files" else stringResource(R.string.attach_file)) {
                        if (allowAttachment()) files.launch(arrayOf("*/*"))
                    }
                    if (onBrowser != null) Action(Icons.Outlined.Language, stringResource(R.string.activity_browser), onBrowser)
                    if (zenSettings != null) {
                        Action(Icons.Outlined.Settings, "Settings", zenSettings)
                    } else {
                        if (onOpenRoom != null) Action(Icons.Outlined.Groups, stringResource(R.string.room_chip), onOpenRoom)
                        if (onSend != null) for (text in stringArrayResource(R.array.chat_suggestions)) {
                            Action(Icons.Outlined.ChatBubbleOutline, text) { onSend(text) }
                        }
                    }
                }
            }
            if (progress < .35f) {
                Box(Modifier.size(ComposerButtonSize).graphicsLayer {
                    alpha = 1f - progress / .35f
                    rotationZ = 90f * progress
                }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Add, label, tint = Ink.Primary, modifier = Modifier.size(22.dp))
                }
            }
        }
    }
}
