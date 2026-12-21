package app.dotshermes.ui.update

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.dotshermes.R
import app.dotshermes.update.UpdateState
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette
import app.dotshermes.ui.theme.onAccent
import kotlin.math.roundToInt

internal fun UpdateState.shouldPrompt(deferredVersion: String?, recording: Boolean) =
    !recording && (this is UpdateState.NeedsPermission ||
        (this is UpdateState.Available && release.version != deferredVersion))

@Composable
internal fun UpdateCorner(state: UpdateState, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val ready = state is UpdateState.Available
    val download = state as? UpdateState.Downloading
    val label = when (state) {
        is UpdateState.Downloading -> "${(state.progress * 100).roundToInt()}%"
        is UpdateState.Available -> stringResource(R.string.update_action_install)
        is UpdateState.Failed -> if (state.release != null) stringResource(R.string.update_action_retry) else return
        else -> return
    }
    val palette = LocalDotPalette.current
    val tint = if (ready) palette.base.onAccent() else palette.deep
    val background = when {
        ready -> palette.base
        Ink.dark -> Color(0xF2323237)
        else -> Color(0xF2F7F7FA)
    }
    val action = if (download != null) {
        val progress = stringResource(R.string.update_downloading, (download.progress * 100).roundToInt())
        Modifier.clearAndSetSemantics { contentDescription = progress }
    } else Modifier.clickable(role = Role.Button, onClick = onClick)
    Box(modifier.then(action).heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        Row(
            Modifier.shadow(2.dp, CircleShape).background(background, CircleShape)
                .border(0.5.dp, Color.White.copy(alpha = if (Ink.dark || ready) 0.15f else 0.6f), CircleShape)
                .heightIn(min = 34.dp).padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (download != null) {
                Box(contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(progress = { download.progress }, modifier = Modifier.size(19.dp),
                        color = tint, trackColor = tint.copy(alpha = 0.2f), strokeWidth = 2.dp)
                    Icon(Icons.Rounded.ArrowDownward, null, Modifier.size(13.dp), tint)
                }
            } else {
                Icon(if (ready) Icons.Rounded.Check else Icons.Rounded.Refresh, null, Modifier.size(18.dp), tint)
            }
            Text(label, color = tint, fontSize = if (ready) 14.sp else 13.sp, fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun UpdateDialog(
    state: UpdateState,
    onInstall: () -> Unit,
    onOpenSettings: () -> Unit,
    onLater: () -> Unit,
) {
    val permission = state is UpdateState.NeedsPermission
    val body = when (state) {
        is UpdateState.Available -> stringResource(R.string.update_available_text, state.release.version)
        is UpdateState.NeedsPermission -> stringResource(R.string.update_permission_text)
        else -> return
    }
    Dialog(onDismissRequest = onLater, properties = DialogProperties(dismissOnClickOutside = false)) {
        Surface(shape = RoundedCornerShape(28.dp), color = Ink.Raised) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp, 24.dp, 24.dp, 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                val palette = LocalDotPalette.current
                Icon(Icons.Rounded.SystemUpdate, null, Modifier.size(60.dp)
                    .background(palette.light, CircleShape).padding(14.dp), tint = palette.deep)
                Spacer(Modifier.height(16.dp))
                Text(stringResource(if (permission) R.string.update_permission_title else R.string.update_title),
                    style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                    color = Ink.Primary, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                Text(body, style = MaterialTheme.typography.bodyMedium, color = Ink.Primary.copy(alpha = 0.74f),
                    textAlign = TextAlign.Center)
                Spacer(Modifier.height(24.dp))
                Button(onClick = if (permission) onOpenSettings else onInstall,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = palette.base, contentColor = palette.base.onAccent())) {
                    Text(stringResource(if (permission) R.string.update_action_open_settings else R.string.update_action_install_now),
                        style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                }
                TextButton(onClick = onLater, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.update_action_later), color = Ink.Primary)
                }
            }
        }
    }
}

/** Ce que la ligne « Version » des réglages affiche sous le numéro, selon [state]. */
@Composable
fun updateStatusText(state: UpdateState, enabled: Boolean): String = when {
    !enabled -> stringResource(R.string.update_status_disabled)
    state is UpdateState.Checking -> stringResource(R.string.update_status_checking)
    state is UpdateState.UpToDate -> stringResource(R.string.update_status_up_to_date)
    state is UpdateState.Available -> stringResource(R.string.update_status_available, state.release.version)
    state is UpdateState.NeedsPermission -> stringResource(R.string.update_status_available, state.release.version)
    state is UpdateState.Downloading -> stringResource(R.string.update_downloading, (state.progress * 100).roundToInt())
    state is UpdateState.Installing -> stringResource(R.string.update_status_installing)
    state is UpdateState.Failed -> state.reason
    else -> stringResource(R.string.update_status_check)
}
