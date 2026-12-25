package app.dotshermes.device

import android.content.Context
import android.util.AtomicFile
import androidx.work.*
import app.dotshermes.AppContainer
import app.dotshermes.data.AgentLink
import app.dotshermes.push.QuickReply
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

internal data class SupportEntry(val id: String, val preview: String?, val comment: String, val failure: String?)

// A queue item is private to this installation and pairing. WorkManager only gets IDs.
// Never store a credential, a reusable signature, or a user-controlled file name.
internal object SupportOutbox {
    private val revision = MutableStateFlow(0L)
    private val sending = mutableSetOf<String>()

    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun root(context: Context, agent: String) = File(context.noBackupFilesDir, "support/${digest(agent)}")
    private fun folder(context: Context, link: AgentLink) =
        File(root(context, link.id), digest("${link.url}\u0000${link.remoteId}\u0000${link.token}"))
    private fun file(context: Context, link: AgentLink, id: String) = AtomicFile(File(folder(context, link), "$id.json"))

    private fun read(item: AtomicFile) = runCatching { JSONObject(String(item.readFully(), Charsets.UTF_8)) }.getOrNull()

    private fun write(item: AtomicFile, payload: JSONObject) {
        val stream = item.startWrite()
        try {
            stream.write(payload.toString().toByteArray())
            item.finishWrite(stream)
        } catch (e: Exception) {
            item.failWrite(stream)
            throw e
        }
        check(item.baseFile.exists())
        revision.update { it + 1 }
    }

    @Synchronized
    private fun list(context: Context, link: AgentLink) = folder(context, link).listFiles().orEmpty()
        .filter { it.extension == "json" }.sortedBy { it.lastModified() }.mapNotNull {
            val payload = read(AtomicFile(it)) ?: return@mapNotNull null
            SupportEntry(it.nameWithoutExtension, payload.optString("message").takeUnless { it.isBlank() || it == REFERENCE_ONLY },
                payload.getString("comment"), payload.optString("failure").ifBlank { null })
        }

    fun entries(context: Context, link: AgentLink): Flow<List<SupportEntry>> =
        revision.map { list(context, link) }.distinctUntilChanged().flowOn(Dispatchers.IO)

    @Synchronized
    fun clear(context: Context, agent: String) {
        root(context, agent).deleteRecursively()
        revision.update { it + 1 }
    }

    suspend fun discard(context: Context, link: AgentLink, id: String): Boolean = withContext(Dispatchers.IO) {
        synchronized(this@SupportOutbox) {
            if (id in sending || !validId(id)) return@synchronized false
            val item = file(context, link, id)
            item.delete()
            revision.update { it + 1 }
            !item.baseFile.exists()
        }
    }

    // An abrupt exit between the file commit and WorkManager's database commit leaves
    // a pending item. KEEP preserves the backoff of work already scheduled.
    fun restore(context: Context) {
        CoroutineScope(Dispatchers.IO).launch {
            if (!File(context.noBackupFilesDir, "support").exists()) return@launch
            for (link in AppContainer.agents.store.agents.value) {
                for (entry in list(context, link)) {
                    if (entry.failure == null) runCatching { schedule(context, link.id, entry.id) }
                }
            }
        }
    }

    private fun schedule(context: Context, agent: String, id: String) {
        val request = OneTimeWorkRequestBuilder<SupportWorker>()
            .setInputData(workDataOf("agent" to agent, "id" to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(5, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("support:$id", ExistingWorkPolicy.KEEP, request).result.get()
    }

    internal suspend fun save(context: Context, link: AgentLink, raw: String,
                              enqueue: (String) -> Unit = { schedule(context, link.id, it) }): String? =
        withContext(NonCancellable + Dispatchers.IO) {
            val id = UUID.randomUUID().toString()
            val item = file(context, link, id)
            try {
                synchronized(this@SupportOutbox) {
                    write(item, JSONObject(raw).put("submission_id", id))
                }
                enqueue(id)
                id
            } catch (_: Exception) {
                discard(context, link, id)
                null
            }
        }

    private fun validId(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)

    internal suspend fun deliver(context: Context, link: AgentLink, id: String,
                                 send: suspend (String) -> String? = { sendSigned(context, link, it) }): String =
        withContext(Dispatchers.IO) {
            if (!validId(id)) return@withContext "invalid"
            val item = file(context, link, id)
            val payload = synchronized(this@SupportOutbox) {
                val saved = read(item) ?: return@withContext "missing"
                if (saved.has("failure")) return@withContext saved.getString("failure")
                if (!sending.add(id)) return@withContext "queued"
                saved
            }
            try {
                val result = send(payload.put("ts", System.currentTimeMillis()).toString())
                synchronized(this@SupportOutbox) {
                    // Removing the pairing while the request was in flight must not resurrect it.
                    if (item.baseFile.exists()) when (result) {
                        "sent" -> { item.delete(); revision.update { it + 1 } }
                        "missing_message", "invalid", "unpaired" -> write(item, payload.put("failure", result))
                        else -> return@withContext "queued"
                    }
                }
                result ?: "queued"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "queued"
            } finally {
                synchronized(this@SupportOutbox) { sending.remove(id) }
            }
        }

    private suspend fun sendSigned(context: Context, link: AgentLink, raw: String): String? {
        if (AppContainer.agents.store.get(link.id) != link) return null
        val proof = PhoneSend.supportProof(context, link, raw) ?: return null
        if (AppContainer.agents.store.get(link.id) != link) return null
        val frame = JSONObject().put("type", "support").put("payload", raw).put("proof", proof)
        return QuickReply.request(link.id, frame, 35_000, expected = link.config)?.optString("status")
    }
}

class SupportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val agent = inputData.getString("agent") ?: return Result.failure()
        val id = inputData.getString("id") ?: return Result.failure()
        val link = AppContainer.agents.store.get(agent) ?: return Result.success()
        return if (SupportOutbox.deliver(applicationContext, link, id) == "queued") Result.retry() else Result.success()
    }
}
