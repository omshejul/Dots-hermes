package app.dotshermes.widget

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.dotshermes.AppContainer
import app.dotshermes.R
import app.dotshermes.places.ArrivalActions
import app.dotshermes.ui.chat.rememberChatTick
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.ui.theme.ThemeMode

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
        if (task == null) {
            Toast.makeText(this, R.string.widget_changed, Toast.LENGTH_SHORT).show()
            return finish()
        }
        val look = AppContainer.agents.appearance(owner.id).state.value
        setContent {
            val dark = when (look.theme) {
                ThemeMode.System -> isSystemInDarkTheme()
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
            }
            DotsTheme(look.palette, dark) {
                ConfirmTask(task, close = { finish() }, message = {
                    if (TaskWidget.owner()?.config == owner.config && TaskWidget.snapshot(this).any { it.key == task.key })
                        startActivity(TaskWidget.messageIntent(this, owner, task))
                    else Toast.makeText(this, R.string.widget_changed, Toast.LENGTH_SHORT).show()
                }, confirm = {
                    if (TaskWidget.owner()?.config == owner.config && TaskWidget.confirm(this, task))
                        startActivity(TaskWidget.doneIntent(this, owner))
                    else Toast.makeText(this, R.string.widget_changed, Toast.LENGTH_SHORT).show()
                })
            }
        }
    }
}

@Composable
internal fun ConfirmTask(task: Task, close: () -> Unit, message: () -> Unit, confirm: () -> Unit) {
    val tick = rememberChatTick()
    var chosen by remember(task) { mutableStateOf(false) }
    fun choose(action: () -> Unit) {
        if (chosen) return
        chosen = true
        action()
        close()
    }
    AlertDialog(
        onDismissRequest = close,
        containerColor = MaterialTheme.colorScheme.surface,
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(task.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                task.dueLabel?.let { Text(it, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall) }
                if (!task.checked) {
                    Text("Also remind me once", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.labelLarge)
                    ArrivalActions(task.title, enabled = !chosen, onSaved = { choose {} })
                }
            }
        },
        confirmButton = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { choose { tick(); message() } }, enabled = !chosen, modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.secondary)) {
                    Icon(Icons.Outlined.ChatBubbleOutline, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.widget_message))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = close, enabled = !chosen) { Text(stringResource(R.string.action_cancel)) }
                    if (!task.checked) {
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { choose { tick(); confirm() } }, enabled = !chosen) { Text(stringResource(R.string.widget_confirm)) }
                    }
                }
            }
        }
    )
}
