package app.dotshermes.ui.chat

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import app.dotshermes.R
import app.dotshermes.attach.MAX_ATTACHMENT_BYTES
import java.io.File

internal fun Context.cameraUri(file: File): Uri =
    FileProvider.getUriForFile(this, "${packageName}.files", file)

@Composable
internal fun rememberCameraLauncher(onPhoto: (File) -> Unit): () -> Unit {
    val context = LocalContext.current
    // The camera runs in another app. Android may recreate Menaka before returning the result.
    var output by rememberSaveable { mutableStateOf<File?>(null) }
    var denied by rememberSaveable { mutableStateOf(false) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val file = output ?: return@rememberLauncherForActivityResult
        output = null
        val size = file.length()
        if (ok && size in 1..MAX_ATTACHMENT_BYTES) {
            onPhoto(file)
        } else {
            file.delete()
            if (ok) Toast.makeText(context, if (size == 0L) R.string.photo_missing else R.string.chat_file_too_big,
                Toast.LENGTH_LONG).show()
        }
    }
    fun takePhoto() {
        if (output != null) return
        try {
            val dir = File(context.cacheDir, "camera").apply { mkdirs() }
            // Prune abandoned captures after process death, never sent attachments.
            dir.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86_400_000L }?.forEach { it.delete() }
            val file = File.createTempFile("photo-", ".jpg", dir)
            output = file
            camera.launch(context.cameraUri(file))
        } catch (_: Exception) {
            output?.delete()
            output = null
            Toast.makeText(context, R.string.photo_unavailable, Toast.LENGTH_LONG).show()
        }
    }
    // Menaka already declares CAMERA for QR scanning, so the capture intent needs the grant too.
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) takePhoto() else denied = true
    }
    if (denied) {
        AlertDialog(
            onDismissRequest = { denied = false },
            text = { Text(stringResource(R.string.photo_permission)) },
            dismissButton = { TextButton(onClick = { denied = false }) { Text(stringResource(R.string.action_cancel)) } },
            confirmButton = {
                TextButton(onClick = {
                    denied = false
                    val uri = Uri.fromParts("package", context.packageName, null)
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
                }) { Text(stringResource(R.string.web_camera_settings)) }
            },
        )
    }
    return {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            takePhoto()
        } else permission.launch(Manifest.permission.CAMERA)
    }
}
