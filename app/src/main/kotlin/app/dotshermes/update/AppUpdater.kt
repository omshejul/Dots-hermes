package app.dotshermes.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import app.dotshermes.BuildConfig
import app.dotshermes.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Credentials
import app.dotshermes.AppContainer
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val TAG = "AppUpdater"

/** Où en est la mise à jour de l'app : ce que montrent le dialogue, les réglages et la notification. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val release: Release) : UpdateState
    /** Android doit d'abord autoriser Hermes à installer des applis (une seule fois). */
    data class NeedsPermission(val release: Release) : UpdateState
    data class Downloading(val release: Release, val progress: Float) : UpdateState
    /** APK transmis à Android : il demande confirmation, ou installe directement si Hermes en est l'installateur. */
    data class Installing(val release: Release) : UpdateState
    data class Failed(val release: Release?, val reason: String) : UpdateState
}

class AppUpdater(
    private val context: Context,
    private val client: OkHttpClient = OkHttpClient.Builder().followRedirects(false).callTimeout(6, TimeUnit.MINUTES).build(),
    val enabled: Boolean = !BuildConfig.DEBUG,
    private val token: () -> String? = {
        AppContainer.agents.store.agents.value.firstOrNull {
                it.url.trimEnd('/') == "wss://menaka.theom.app/dots/ws"
            }?.token?.trim()
    },
) {
    val currentVersion: String = BuildConfig.VERSION_NAME

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val busy = Mutex()

    /** Hermes a-t-il le droit d'installer des applis (réglage « sources inconnues ») ? */
    fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    /** Only offer an APK after the entire download has been verified. */
    suspend fun check(): Release? {
        if (!enabled || !busy.tryLock()) return null
        try {
            if (_state.value is UpdateState.Installing || _state.value is UpdateState.NeedsPermission) return null
            _state.value = UpdateState.Checking
            val release = withContext(Dispatchers.IO) {
                try {
                    fetchLatest()
                } catch (e: IOException) {
                    val saved = parseRelease(prefs.getString(KEY_CACHED, "").orEmpty())
                    if (saved != null && isNewer(saved.version, currentVersion) && validApk(cached(saved), saved)) saved
                    else throw e
                }
            }
            if (!isNewer(release.version, currentVersion)) {
                prefs.edit().remove(KEY_CACHED).apply()
                _state.value = UpdateState.UpToDate
                return null
            }
            withContext(Dispatchers.IO) { download(release) }
            prefs.edit().putString(KEY_CACHED, "${release.version} ${release.apkSize} ${release.sha256}").apply()
            _state.value = UpdateState.Available(release)
            return release
        } catch (e: IOException) {
            Log.w(TAG, "Update check or download failed", e)
            val release = (_state.value as? UpdateState.Downloading)?.release
            val message = if (release != null) R.string.update_error_download else R.string.update_error_check
            _state.value = UpdateState.Failed(release, context.getString(message))
            return null
        } finally {
            if (_state.value == UpdateState.Checking || _state.value is UpdateState.Downloading) _state.value = UpdateState.Idle
            busy.unlock()
        }
    }

    /** La notification « mise à jour disponible » ne part qu'une fois par version. */
    fun markNotified(release: Release): Boolean {
        if (prefs.getString(KEY_NOTIFIED, null) == release.version) return false
        prefs.edit().putString(KEY_NOTIFIED, release.version).apply()
        return true
    }

    /** Only install the offered file. The system may have evicted it since the prompt appeared. */
    suspend fun install(release: Release) {
        if (!busy.tryLock()) return
        try {
            val offer = _state.value
            if (offer != UpdateState.Available(release) && offer != UpdateState.NeedsPermission(release)) return
            val apk = cached(release)
            val verified = withContext(Dispatchers.IO) { validApk(apk, release) }
            // The permission prompt can be dismissed while the file is being checked.
            if (_state.value != offer) return
            if (!verified) {
                _state.value = UpdateState.Failed(release, context.getString(R.string.update_error_checksum))
                return
            }
            if (!canInstall()) {
                _state.value = UpdateState.NeedsPermission(release)
                return
            }
            _state.value = UpdateState.Installing(release)
            withContext(Dispatchers.IO) { commit(apk) }
        } catch (e: SecurityException) {
            _state.value = UpdateState.Failed(release, context.getString(R.string.update_error_install))
        } catch (e: IOException) {
            Log.w(TAG, "Mise à jour impossible", e)
            _state.value = UpdateState.Failed(release, e.message ?: context.getString(R.string.update_error_download))
        } finally {
            busy.unlock()
        }
    }

    /** Écran système « Installer des applis inconnues » pour Hermes ; au retour, on relance [install]. */
    fun permissionSettingsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Résultat de la session d'installation (voir [InstallStatusReceiver]). */
    internal fun onInstallFailed(message: String?) {
        val release = (_state.value as? UpdateState.Installing)?.release
        _state.value = UpdateState.Failed(release, message ?: context.getString(R.string.update_error_install))
    }

    /** L'utilisateur a fermé la fenêtre de confirmation d'Android : la mise à jour reste proposée. */
    internal fun onInstallAborted() {
        when (val state = _state.value) {
            is UpdateState.Installing -> _state.value = UpdateState.Available(state.release)
            is UpdateState.NeedsPermission -> _state.value = UpdateState.Available(state.release)
            else -> Unit
        }
    }

    // -- Réseau et installation -------------------------------------------------------------------

    private fun request(file: String): Request {
        val key = token() ?: throw IOException("Pair the phone before updating")
        val password = MessageDigest.getInstance("SHA-256")
            .digest("dots-ota-v1:$key".toByteArray()).joinToString("") { "%02x".format(it) }
        return Request.Builder().url("https://menaka.theom.app/ota/$file")
            .header("Authorization", Credentials.basic("phone", password)).build()
    }

    private fun fetchLatest(): Release {
        client.newCall(request("latest.txt")).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Update HTTP ${response.code}")
            return parseRelease(response.body?.string().orEmpty()) ?: throw IOException("Invalid release")
        }
    }

    private fun cached(release: Release) = File(context.cacheDir, "updates/Menaka-${release.version}.apk")

    private fun download(release: Release): File {
        val ready = cached(release)
        if (validApk(ready, release)) return ready
        _state.value = UpdateState.Downloading(release, 0f)
        val dir = ready.parentFile!!.apply { mkdirs() }
        val target = File(dir, "update.part")
        val digest = MessageDigest.getInstance("SHA-256")
        client.newCall(request("Menaka-${release.version}.apk")).execute().use { response ->
            if (!response.isSuccessful) throw IOException(context.getString(R.string.update_error_download))
            val body = response.body ?: throw IOException(context.getString(R.string.update_error_download))
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (done + n > release.apkSize) throw IOException("Unexpected APK size")
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        done += n
                        val percent = (done * 100 / release.apkSize).toInt()
                        _state.value = UpdateState.Downloading(release, percent / 100f)
                    }
                }
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (target.length() != release.apkSize || actual != release.sha256) {
            target.delete()
            throw IOException(context.getString(R.string.update_error_checksum))
        }
        if (!target.renameTo(ready)) throw IOException("Could not save update")
        dir.listFiles()?.filter { it != ready && it.extension == "apk" }?.forEach { it.delete() }
        return ready
    }

    private fun commit(apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            // Mutable : Android y ajoute le statut et, au besoin, l'intent de confirmation.
            val status = PendingIntent.getBroadcast(
                context, sessionId, Intent(context, InstallStatusReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(status.intentSender)
        }
    }

    private companion object {
        const val KEY_CACHED = "verified_release"
        const val KEY_NOTIFIED = "notified_version"
    }
}

internal fun validApk(file: File, release: Release): Boolean {
    if (!file.isFile || file.length() != release.apkSize) return false
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) } == release.sha256
}
