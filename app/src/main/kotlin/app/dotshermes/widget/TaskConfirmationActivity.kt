package app.dotshermes.widget

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import app.dotshermes.AppContainer
import app.dotshermes.R
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.ui.theme.ThemeMode
import kotlinx.coroutines.delay

// The launcher supplies only the version key. Never send a title supplied by an intent.
class TaskConfirmationActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val owner = TaskWidget.owner() ?: return finish()
        val key = intent.getStringExtra("complete")
        if (key == null) {
            when {
                intent.hasExtra("hide") -> intent.getStringExtra("hide")?.let { TaskWidget.hide(this, it) }
                intent.hasExtra("page") -> {
                    TaskWidget.prefs(this).edit().putInt("page", intent.getIntExtra("page", 0)).apply()
                    TaskWidget.render(this)
                }
                else -> TaskWidget.refresh(this)
            }
            return finish()
        }
        val task = TaskWidget.snapshot(this).singleOrNull { it.key == key }
        if (task == null || task.checked) return finish()
        val look = AppContainer.agents.appearance(owner.id).state.value
        setContent {
            val dark = when (look.theme) {
                ThemeMode.System -> isSystemInDarkTheme()
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
            }
            DotsTheme(look.palette, dark) {
                ConfirmTask(task, close = { finish() }) {
                    val ok = TaskWidget.owner()?.config == owner.config && TaskWidget.confirm(this, task)
                    if (!ok) Toast.makeText(this, R.string.widget_changed, Toast.LENGTH_SHORT).show()
                    ok
                }
            }
        }
    }
}

@Composable
internal fun ConfirmTask(task: Task, close: () -> Unit, confirm: () -> Boolean) {
    var done by remember(task) { mutableStateOf(false) }
    if (done) LaunchedEffect(Unit) {
        delay(420)
        close()
    }
    AlertDialog(
        onDismissRequest = close,
        containerColor = MaterialTheme.colorScheme.surface,
        icon = { Checkbox(checked = done, onCheckedChange = null) },
        title = { Text(stringResource(if (done) R.string.widget_done else R.string.widget_question)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(task.title, style = MaterialTheme.typography.bodyLarge,
                    textDecoration = if (done) TextDecoration.LineThrough else TextDecoration.None)
                task.dueLabel?.let { Text(it, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall) }
            }
        },
        dismissButton = { TextButton(onClick = close, enabled = !done) { Text(stringResource(R.string.action_cancel)) } },
        confirmButton = {
            Button(enabled = !done, onClick = {
                if (!done) {
                    done = confirm()
                    if (!done) close()
                }
            }) { Text(stringResource(R.string.widget_confirm)) }
        }
    )
}
