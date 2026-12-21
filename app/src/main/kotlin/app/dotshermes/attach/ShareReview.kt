package app.dotshermes.attach

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.dotshermes.AppContainer
import app.dotshermes.data.AgentLink
import app.dotshermes.data.model.MessageContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** One review per Sharesheet launch. No chat draft, reply, or notification routing state is involved. */
internal class ShareReview(
    private val context: Context,
    intent: Intent,
    val owner: AgentLink?,
) : ViewModel() {
    private val staging = File(context.cacheDir, "incoming/${UUID.randomUUID()}")
    var text by mutableStateOf("")
    var files by mutableStateOf(emptyList<ImportedFile>())
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var ready by mutableStateOf(false)
        private set
    var sending by mutableStateOf(false)
        private set
    var finished by mutableStateOf(false)
        private set
    private var queued = 0
    val canSend get() = ready && !sending && !finished && (text.isNotBlank() || files.isNotEmpty()) &&
        text.length <= SHARE_TEXT_LIMIT && '\u0000' !in text

    init {
        val share = incomingShare(intent, context.packageName)
        when {
            owner == null -> error = "Connect Menaka to a chat before sharing."
            share == null -> error = "Can’t open this share. Choose up to 10 files or 16,000 characters of text."
            else -> {
                text = share.text
                if (share.streams.isEmpty()) ready = true
                else viewModelScope.launch {
                    try {
                        // Show and later queue exactly these bytes, even if the provider changes or disappears.
                        files = withContext(Dispatchers.IO) {
                            // Abandoned previews after process death are cache only. Never prune the outbox.
                            val cutoff = System.currentTimeMillis() - 86_400_000L
                            staging.parentFile?.listFiles()?.filter { it.lastModified() < cutoff }
                                ?.forEach { it.deleteRecursively() }
                            val attachments = Attachments(context)
                            share.streams.map { uri ->
                                check(context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED)
                                attachments.copyInto(uri, staging)
                            }
                        }
                        ready = true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: AttachmentTooLarge) {
                        error = "Each file must be 20 MB or smaller."
                    } catch (_: Exception) {
                        error = "Couldn’t read all the files. Share them again with read access."
                    } finally {
                        if (!ready) staging.deleteRecursively()
                    }
                }
            }
        }
    }

    fun send() {
        if (!canSend || owner == null) return
        sending = true
        error = null
        queueNext()
    }

    private fun queueNext() {
        val agents = AppContainer.agents
        if (owner == null || agents.activeId.value != owner.id || agents.store.get(owner.id)?.config != owner.config) {
            failed("The chat changed. Share again to choose the current chat.", retry = false)
            return
        }
        val first = files.firstOrNull()
        val body = if (first == null) MessageContent.Text(text.trim()) else {
            // Atomically move the reviewed copy outside temporary storage before the durable commit.
            val target = File(context.filesDir, "attachments/${UUID.randomUUID()}/${first.name}")
            if (!target.parentFile!!.mkdirs() || !first.file.renameTo(target)) {
                target.parentFile!!.delete()
                failed("Couldn’t save this file. Please share it again.", retry = false)
                return
            }
            MessageContent.File(first.name, first.mime, target.length(), target.path, text.trim())
        }
        agents.repo(owner.id).sendShared(owner.config, body) { saved ->
            if (!saved) {
                if (body is MessageContent.File) {
                    val target = File(body.localPath!!)
                    val restored = target.renameTo(first!!.file)
                    target.parentFile!!.deleteRecursively()
                    if (!restored) {
                        failed("Couldn’t save this file. Please share it again.", retry = false)
                        return@sendShared
                    }
                }
                failed("Couldn’t save this message. Try again.", retry = true)
            } else {
                queued++
                text = ""
                files = files.drop(1)
                if (files.isEmpty()) finished = true else queueNext()
            }
        }
    }

    private fun failed(reason: String, retry: Boolean) {
        error = if (queued == 0) reason else "$queued already queued. $reason"
        sending = false
        ready = retry
    }

    override fun onCleared() {
        staging.deleteRecursively()
    }
}
