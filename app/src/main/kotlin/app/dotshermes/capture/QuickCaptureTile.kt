package app.dotshermes.capture

import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import app.dotshermes.R
import app.dotshermes.push.inUse

internal fun Context.captureEnabled() =
    getSharedPreferences("optional_features", Context.MODE_PRIVATE).getBoolean("quick_capture", true)

class QuickCaptureTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (captureEnabled()) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (!captureEnabled()) return
        if (isLocked) unlockAndRun { openCapture() } else openCapture()
    }

    @Suppress("DEPRECATION")
    private fun openCapture() {
        if (!captureEnabled() || !inUse()) return
        val intent = Intent(this, CaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else startActivityAndCollapse(intent)
    }
}

private const val MANUAL = "Swipe down twice, tap Edit and drag Menaka into Quick Settings."

@Composable
internal fun AddCaptureTile() {
    val context = LocalContext.current
    var hint by remember { mutableStateOf<String?>(null) }
    if (!context.captureEnabled()) return
    if (Build.VERSION.SDK_INT < 33) {
        Text(MANUAL)
        return
    }
    TextButton(onClick = {
        runCatching {
            context.getSystemService(StatusBarManager::class.java).requestAddTileService(
                ComponentName(context, QuickCaptureTile::class.java), "Menaka",
                Icon.createWithResource(context, R.drawable.ic_stat_hermes), context.mainExecutor,
            ) { result ->
                hint = when (result) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "Menaka is in Quick Settings."
                    else -> MANUAL
                }
            }
        }.onFailure { hint = MANUAL }
    }) { Text("Add to Quick Settings") }
    hint?.let { Text(it) }
}
