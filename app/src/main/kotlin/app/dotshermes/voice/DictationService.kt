package app.dotshermes.voice

import android.app.*
import android.content.*
import android.os.IBinder
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.*
import app.dotshermes.AppContainer
import app.dotshermes.MainActivity
import app.dotshermes.R
import app.dotshermes.push.Notifications
import app.dotshermes.push.QuickReply
import java.io.File
import java.util.Base64
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

object Dictation {
    val revision = MutableStateFlow(0L)
    fun prefs(c: Context) = c.getSharedPreferences("dictation", 0)
    fun change() { revision.value = System.nanoTime() }
    fun start(c: Context): Boolean = runCatching {
        val agent = AppContainer.agents.activeId.value ?: return false
        if (prefs(c).contains("audio-$agent") || AppContainer.voiceRecorder.state.value != null) {
            Toast.makeText(c, "Finish or discard the current transcript first", Toast.LENGTH_SHORT).show()
            return false
        }
        ContextCompat.startForegroundService(c, Intent(c, DictationService::class.java).setAction("start").putExtra("agent", agent))
        true
    }.getOrDefault(false)

    fun finish(c: Context, discard: Boolean) {
        if (AppContainer.voiceRecorder.state.value != null)
            c.startService(Intent(c, DictationService::class.java).setAction(if (discard) "discard" else "finish"))
    }

    @Synchronized
    fun queue(c: Context, agent: String, file: File) {
        val p = prefs(c)
        if (p.getString("audio-$agent", null) != file.name) return
        val remote = p.getString("remote-$agent", null) ?: AppContainer.agents.store.get(agent)?.remoteId.orEmpty()
        val request = OneTimeWorkRequestBuilder<DictationWorker>()
            .setInputData(workDataOf("agent" to agent, "file" to file.name, "remote" to remote))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        p.edit().remove("failed-$agent").apply()
        WorkManager.getInstance(c).enqueueUniqueWork("dictate-$agent", ExistingWorkPolicy.REPLACE, request)
        change()
    }

    @Synchronized
    internal fun complete(c: Context, agent: String, file: File, text: String?) {
        val p = prefs(c)
        if (p.getString("audio-$agent", null) != file.name) return
        if (text.isNullOrBlank()) {
            p.edit().putBoolean("failed-$agent", true).commit()
        } else {
            val existing = p.getString("text-$agent", "").orEmpty()
            val saved = p.edit().remove("audio-$agent").remove("failed-$agent").remove("remote-$agent")
                .putString("text-$agent", "$existing $text".trim()).commit()
            if (saved) file.delete()
        }
        change()
    }

    @Synchronized
    fun takeDraft(c: Context, agent: String, draft: String): String {
        val p = prefs(c)
        val transcript = p.getString("text-$agent", null) ?: return draft
        val merged = listOf(draft, transcript).filter(String::isNotBlank).joinToString(" ")
        p.edit().putString("draft-$agent", merged).remove("text-$agent").apply()
        return merged
    }

    @Synchronized
    fun discard(c: Context, agent: String, clearChat: Boolean = false) {
        val p = prefs(c)
        val name = p.getString("audio-$agent", null)
        val edit = p.edit().remove("audio-$agent").remove("failed-$agent").remove("remote-$agent")
        if (clearChat) edit.remove("text-$agent").remove("draft-$agent")
        edit.apply()
        if (name != null) {
            WorkManager.getInstance(c).cancelUniqueWork("dictate-$agent")
            File(c.filesDir, "dictation/$name").delete()
        }
        change()
    }
}

class DictationService : Service() {
    private val recorder get() = AppContainer.voiceRecorder
    private var agent = ""
    private var capture: Job? = null
    private var discard = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "start") {
            if (capture != null) return START_NOT_STICKY
            agent = intent.getStringExtra("agent").orEmpty()
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("dictation", "Dictation", NotificationManager.IMPORTANCE_LOW))
            fun action(name: String) = PendingIntent.getService(this, 0, Intent(this, DictationService::class.java)
                .setAction(name), PendingIntent.FLAG_IMMUTABLE)
            val notification = NotificationCompat.Builder(this, "dictation")
                .setColor(Notifications.accent(agent))
                .setSmallIcon(R.drawable.ic_stat_hermes).setContentTitle("Menaka is recording")
                .setContentText("Live dictation · Stop to keep your draft").setUsesChronometer(true).setOngoing(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
                .addAction(0, "Stop", action("finish")).build()
            if (runCatching { startForeground(38, notification) }.isFailure) {
                stopSelf()
                return START_NOT_STICKY
            }
            val link = AppContainer.agents.store.get(agent)
            val prefs = Dictation.prefs(this)
            if (link?.remoteId.isNullOrBlank() || prefs.contains("audio-$agent")) {
                Toast.makeText(this, "Connect to Menaka before dictating", Toast.LENGTH_SHORT).show()
                stopSelf()
                return START_NOT_STICKY
            }
            val file = File(filesDir, "dictation/${UUID.randomUUID()}.pcm")
            file.parentFile?.mkdirs()
            // Mark the local copy recoverable before opening the microphone. Even an interrupted
            // process leaves Retry available on the next launch.
            if (!prefs.edit().putString("audio-$agent", file.name).putString("remote-$agent", link!!.remoteId)
                .putBoolean("failed-$agent", true).commit()) {
                unavailable(file)
                stopSelf()
                return START_NOT_STICKY
            }
            capture = scope.launch {
                try {
                    val text = recorder.record(link, file) {
                        val finishing = NotificationCompat.Builder(this@DictationService, "dictation")
                            .setColor(Notifications.accent(agent))
                            .setSmallIcon(R.drawable.ic_stat_hermes).setContentTitle(getString(R.string.dictation_finishing))
                            .setContentIntent(notification.contentIntent).setOngoing(true).setOnlyAlertOnce(true).build()
                        runCatching { nm.notify(38, finishing) }
                    }
                    ensureActive()
                    when {
                        file.length() == 0L -> unavailable(file)
                        text.isNullOrBlank() -> Dictation.queue(this@DictationService, agent, file)
                        else -> Dictation.complete(this@DictationService, agent, file, text)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (file.length() == 0L) unavailable(file)
                    else {
                        Dictation.complete(this@DictationService, agent, file, null)
                        Toast.makeText(this@DictationService, "Recording interrupted. Audio saved.", Toast.LENGTH_LONG).show()
                    }
                } finally {
                    if (discard) Dictation.discard(this@DictationService, agent)
                    recorder.reset()
                    Dictation.change()
                    stopSelf()
                }
            }
        } else if (capture == null) stopSelf()
        else if (intent?.action == "finish") recorder.stop()
        else if (intent?.action == "discard") {
            discard = true
            capture?.cancel()
        }
        return START_NOT_STICKY
    }

    private fun unavailable(file: File) {
        if (Dictation.prefs(this).getString("audio-$agent", null) == file.name) Dictation.discard(this, agent)
        Toast.makeText(this, "Couldn’t capture audio. Check microphone access.", Toast.LENGTH_SHORT).show()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        recorder.stop()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

class DictationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val agent = inputData.getString("agent")!!
        val name = inputData.getString("file")!!
        val file = File(applicationContext.filesDir, "dictation/$name")
        val prefs = Dictation.prefs(applicationContext)
        if (prefs.getString("audio-$agent", null) != name) return@withContext Result.success()
        val text = runCatching {
            val remote = inputData.getString("remote")
            check(!remote.isNullOrBlank() && remote == AppContainer.agents.store.get(agent)?.remoteId)
            if (file.extension == "pcm") {
                transcribeSaved(file) { bytes ->
                    ensureActive()
                    check(remote == AppContainer.agents.store.get(agent)?.remoteId)
                    val frame = JSONObject().put("type", "dictate").put("format", "pcm24")
                        .put("agent_id", remote).put("audio", Base64.getEncoder().encodeToString(bytes))
                    QuickReply.request(agent, frame, 150000)?.takeIf { it.optBoolean("ok") }?.getString("text")
                }
            } else {
                val frame = JSONObject().put("type", "dictate").put("audio", Base64.getEncoder().encodeToString(file.readBytes()))
                QuickReply.request(agent, frame, 420000)?.optString("text")
            }
        }.getOrNull()
        ensureActive()
        if (text.isNullOrBlank() && runAttemptCount < 2 && file.exists()) return@withContext Result.retry()
        Dictation.complete(applicationContext, agent, file, text)
        Result.success()
    }
}

/** Keep each request bounded. Split near a quiet moment and publish only after every part succeeds. */
internal suspend fun transcribeSaved(file: File, request: suspend (ByteArray) -> String?): String =
    RandomAccessFile(file, "r").use { input ->
        val parts = mutableListOf<String>()
        val block = BYTES_PER_SECOND / 20
        while (input.filePointer < input.length()) {
            val start = input.filePointer
            val remaining = input.length() - start
            val size = if (remaining <= 120 * BYTES_PER_SECOND) remaining.toInt() else {
                input.seek(start + 105 * BYTES_PER_SECOND)
                val sample = ByteArray(block)
                var quietest = Float.MAX_VALUE
                var cut = 105 * BYTES_PER_SECOND
                repeat(200) {
                    input.readFully(sample)
                    val level = peakLevel(sample, block)
                    if (level < quietest) {
                        quietest = level
                        cut = (input.filePointer - start).toInt() - block / 2
                    }
                }
                input.seek(start)
                cut
            }
            val bytes = ByteArray(size)
            input.readFully(bytes)
            parts += checkNotNull(request(bytes)?.trim()?.takeIf { it.isNotEmpty() })
        }
        parts.joinToString(" ").trim()
    }
