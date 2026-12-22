package app.dotshermes.device

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.password
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
internal fun SecretsDialog(
    prompt: SecretPrompt?,
    close: (cancel: Boolean) -> Unit,
    exchange: suspend (String, SecretInfo, String) -> JSONObject,
) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(prompt?.name.orEmpty()) }
    var names by remember { mutableStateOf<List<String>?>(null) }
    var info by remember { mutableStateOf<SecretInfo?>(null) }
    var busy by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    // Deliberately avoid rememberTextFieldState and rememberSaveable. No value
    // in saved instance state, navigation arguments, analytics or view models.
    val input = remember { TextFieldState() }
    val sent = remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        onPauseOrDispose {
            input.clearText()
            close(!sent.value)
        }
    }

    fun submit(action: String, item: SecretInfo) {
        if (busy) return
        val value = if (action == "once" || action == "save") input.text.toString() else ""
        if (action == "save" || action == "once") {
            if (value.isBlank() || value.toByteArray().size > 4096 || value.any { it == '\u0000' || it == '\r' || it == '\n' }) {
                outcome = "invalid"
                input.clearText()
                return
            }
        }
        busy = true
        input.clearText()
        sent.value = action != "inspect" && action != "list"
        scope.launch {
            try {
                val result = exchange(action, item, value)
                if (result.optString("status") in setOf("offline", "unpaired")) sent.value = false
                when (val status = result.optString("status")) {
                    "listed" -> {
                        val list = result.getJSONArray("names")
                        names = (0 until list.length()).map { list.getString(it) }.filter(secretName::matches)
                    }
                    "ready" -> info = SecretInfo(item.name, result.getString("version"),
                        result.getString("target"), result.getString("purpose"))
                    else -> outcome = status
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                outcome = "unconfirmed"
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(Unit) {
        if (prompt == null) submit("list", SecretInfo("")) else submit("inspect", SecretInfo(prompt.name))
    }

    val item = info
    val result = outcome
    val filled = input.text.isNotEmpty()
    fun dismiss() {
        input.clearText()
        close(!sent.value)
    }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(when {
            deleting && result == null -> "Delete secret?"
            result != null || busy -> "Secrets"
            item == null -> "Secrets"
            item.saved -> "Saved secret"
            else -> "Enter secret"
        }) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (item != null) Text(item.name, style = MaterialTheme.typography.titleSmall)
                when {
                    busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    result != null -> Text(secretOutcome(result))
                    deleting -> Text("Remove the saved value from Menaka? This won’t revoke it with the service.")
                    item == null -> {
                        Text("Saved values stay encrypted on your server. Only names appear here. Server administrators can access them.",
                            style = MaterialTheme.typography.bodyMedium)
                        Text("Name only", style = MaterialTheme.typography.labelLarge)
                        BasicTextField(
                            name, { name = it.trim().uppercase().take(56) }, singleLine = true,
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant,
                                RoundedCornerShape(12.dp)).padding(16.dp).semantics { contentDescription = "Name only" },
                            decorationBox = { field ->
                                Box {
                                    if (name.isEmpty()) Text("ACME_API_KEY", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    field()
                                }
                            },
                        )
                        Text("End with _KEY, _TOKEN, _PASSWORD or _SECRET. Enter the value on the next screen.",
                            style = MaterialTheme.typography.bodySmall)
                        if (name.isEmpty()) {
                            listOf("GitHub token" to "GITHUB_TOKEN", "OpenAI key" to "OPENAI_API_KEY").forEach { (title, label) ->
                                if (label !in names.orEmpty()) TextButton(onClick = { submit("inspect", SecretInfo(label)) }) {
                                    Text(title)
                                }
                            }
                        }
                        if (!names.isNullOrEmpty()) Text("Saved", style = MaterialTheme.typography.labelLarge)
                        names.orEmpty().forEach { label ->
                            OutlinedButton(onClick = { submit("inspect", SecretInfo(label)) }, modifier = Modifier.fillMaxWidth()) {
                                Text(label)
                            }
                        }
                    }
                    else -> {
                        Text(if (item.usable) "Use once · " + item.purpose
                            else "Storage only. No service is connected to this name.")
                        if (item.saved && item.usable && !filled) {
                            Button(onClick = { submit("use", item) }, modifier = Modifier.fillMaxWidth()) { Text("Use saved once") }
                        }
                        Text(if (item.saved) "New value" else "Private value", style = MaterialTheme.typography.labelLarge)
                        BasicSecureTextField(
                            state = input, textObfuscationMode = TextObfuscationMode.Hidden,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password,
                                autoCorrectEnabled = false, imeAction = ImeAction.Done),
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant,
                                RoundedCornerShape(12.dp)).padding(16.dp).semantics {
                                // Compose 1.7 masks pixels but exposes the raw EditableText to inspection.
                                contentDescription = "Secret value"
                                password()
                                editableText = AnnotatedString("•".repeat(input.text.length))
                            },
                        )
                        Text("This field stays out of chat. Saving keeps an encrypted copy on your server. Server administrators can access it. Never enter an OTP, payment PIN or recovery phrase.",
                            style = MaterialTheme.typography.bodySmall)
                        if (item.usable) {
                            OutlinedButton(onClick = { submit("once", item) }, enabled = filled,
                                modifier = Modifier.fillMaxWidth()) { Text("Use once without saving") }
                        }
                        if (item.saved && prompt == null && !filled) {
                            TextButton(onClick = { deleting = true }) { Text("Delete secret", color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                busy -> Unit
                result != null -> TextButton(onClick = ::dismiss) { Text("Done") }
                deleting && item != null -> TextButton(onClick = { submit("delete", item) }) { Text("Delete") }
                item == null -> Button(enabled = secretName.matches(name), onClick = {
                    submit("inspect", SecretInfo(name))
                }) { Text("Next") }
                else -> Button(enabled = filled, onClick = { submit("save", item) }) {
                    Text(if (item.saved) "Replace saved value" else "Save securely")
                }
            }
        },
        dismissButton = {
            if (!busy && result == null) TextButton(onClick = ::dismiss) { Text("Cancel") }
        },
    )
}

private fun secretOutcome(status: String) = when (status) {
    "saved" -> "Saved securely. Nothing was run."
    "replaced" -> "Saved value replaced. Nothing was run."
    "deleted" -> "Deleted from Menaka."
    "verified" -> "Access verified. Saved values are unchanged."
    "used" -> "Completed once. Saved values are unchanged."
    "denied" -> "The service declined access. Check the key and its permissions."
    "changed", "expired" -> "The request changed or expired. Reopen Secrets to check."
    "invalid" -> "Enter a single line up to 4 KB."
    "full" -> "You have 50 saved secrets. Delete one first."
    "unpaired" -> "Couldn’t verify this phone. Nothing was sent."
    "offline" -> "Open Menaka’s private chat and reconnect. Nothing was sent."
    else -> "Couldn’t confirm the result. Check before trying again."
}
