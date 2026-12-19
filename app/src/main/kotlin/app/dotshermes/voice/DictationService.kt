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
import app.dotshermes.push.QuickReply
import java.io.File
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

object Dictation {
    val revision = MutableStateFlow(0L)
    fun prefs(c: Context) = c.getSharedPreferences("dictation", 0)
    fun change() { revision.value = System.nanoTime() }
    fun start(c: Context): Boolean = runCatching {
        val agent = AppContainer.agents.activeId.value ?: return false
        if (prefs(c).contains("audio-$agent")) {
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

    fun queue(c: Context, agent: String, file: File) {
        prefs(c).edit().putString("audio-$agent", file.name).remove("failed-$agent").commit()
        change()
        val remote = AppContainer.agents.store.get(agent)?.remoteId ?: ""
        val request = OneTimeWorkRequestBuilder<DictationWorker>()
            .setInputData(workDataOf("agent" to agent, "file" to file.name, "remote" to remote))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        WorkManager.getInstance(c).enqueueUniqueWork("dictate-$agent", ExistingWorkPolicy.REPLACE, request)
    }
    fun discard(c: Context, agent: String) {
        val p = prefs(c)
        val name = p.getString("audio-$agent", null)
        p.edit().remove("audio-$agent").remove("failed-$agent").remove("text-$agent").remove("draft-$agent").apply()
        WorkManager.getInstance(c).cancelUniqueWork("dictate-$agent")
        if (name != null) File(c.filesDir, "dictation/$name").delete()
        change()
    }
}

class DictationService : Service() {
    private val recorder get() = AppContainer.voiceRecorder
    private var agent = ""
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "start") {
            if (recorder.state.value != null) return START_NOT_STICKY
            agent = intent.getStringExtra("agent").orEmpty()
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("dictation", "Dictation", NotificationManager.IMPORTANCE_LOW))
            fun action(name: String) = PendingIntent.getService(this, 0, Intent(this, DictationService::class.java)
                .setAction(name), PendingIntent.FLAG_IMMUTABLE)
            val notification = NotificationCompat.Builder(this, "dictation")
                .setSmallIcon(R.drawable.ic_stat_hermes).setContentTitle("Menaka is recording")
                .setContentText("Stop to transcribe into a draft").setUsesChronometer(true).setOngoing(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
                .addAction(0, "Stop", action("finish")).addAction(0, "Discard", action("discard")).build()
            if (!runCatching { startForeground(38, notification); recorder.start() }.getOrDefault(false)) {
                Toast.makeText(this, "Couldn’t start the microphone", Toast.LENGTH_SHORT).show()
                stopSelf()
            } else scope.launch { delay(MAX_VOICE_MS); finish() }
        } else if (intent?.action == "finish") finish()
        else { recorder.cancel(); stopSelf() }
        return START_NOT_STICKY
    }

    private fun finish() {
        val clip = recorder.stop()
        if (clip != null) Dictation.queue(this, agent, clip.file)
        else Toast.makeText(this, "Recording too short or unavailable", Toast.LENGTH_SHORT).show()
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        finish()
    }

    override fun onDestroy() {
        scope.cancel()
        recorder.cancel()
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
            val frame = JSONObject().put("type", "dictate").put("audio", Base64.getEncoder().encodeToString(file.readBytes()))
            QuickReply.request(agent, frame, 420000)?.optString("text")
        }.getOrNull()
        ensureActive()
        if (prefs.getString("audio-$agent", null) != name) return@withContext Result.success()
        if (text.isNullOrBlank()) {
            if (runAttemptCount < 1 && file.exists()) return@withContext Result.retry()
            prefs.edit().putBoolean("failed-$agent", true).commit()
        } else {
            val existing = prefs.getString("text-$agent", "").orEmpty()
            prefs.edit().remove("audio-$agent").putString("text-$agent", "$existing $text".trim()).commit()
            file.delete()
        }
        Dictation.change()
        Result.success()
    }
}
