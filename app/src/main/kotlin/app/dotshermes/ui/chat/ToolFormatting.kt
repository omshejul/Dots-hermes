package app.dotshermes.ui.chat

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.ui.graphics.vector.ImageVector
import app.dotshermes.data.model.ToolKind
import java.util.Locale

/** « 1.2 s » / « 1,2 s », « 2 min 05 » : séparateur décimal de la langue du téléphone. */
internal fun formatDuration(ms: Long): String = when {
    ms < 60_000 -> String.format(Locale.getDefault(), "%.1f s", ms / 1000.0)
    else -> "${ms / 60_000} min ${String.format(Locale.getDefault(), "%02d", (ms / 1000) % 60)}"
}

internal fun ToolKind.icon(): ImageVector = when (this) {
    ToolKind.Terminal -> Icons.Rounded.Terminal
    ToolKind.Read -> Icons.Rounded.Description
    ToolKind.Search -> Icons.Rounded.Search
    ToolKind.Write -> Icons.Rounded.EditNote
    ToolKind.Web -> Icons.Rounded.Language
    ToolKind.Skill -> Icons.Rounded.AutoStories
    ToolKind.Memory -> Icons.Rounded.Psychology
    ToolKind.Code -> Icons.Rounded.Code
    ToolKind.Delegate -> Icons.Rounded.Groups
    ToolKind.Plan -> Icons.Rounded.Checklist
    ToolKind.Schedule -> Icons.Rounded.Schedule
    ToolKind.Vision -> Icons.Rounded.Visibility
    ToolKind.Image -> Icons.Rounded.Image
    ToolKind.Audio -> Icons.Rounded.GraphicEq
    ToolKind.Send -> Icons.AutoMirrored.Rounded.Send
    ToolKind.Tool -> Icons.Rounded.Build
}
