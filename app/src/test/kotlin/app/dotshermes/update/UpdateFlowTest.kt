package app.dotshermes.update

import android.app.Application
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpdateFlowTest {
    @Test fun verifyBeforeOfferingAndReuseOnlyIntactDownloads() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val apk = "new build".toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
        var checks = 0
        var downloads = 0
        var offline = false
        var broken = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (offline) throw IOException("offline")
            val request = chain.request()
            val bytes = if (request.url.encodedPath.endsWith("latest.txt")) {
                checks++
                "99.0.1 ${apk.size} $hash".toByteArray()
            } else {
                downloads++
                if (broken) ByteArray(apk.size) else apk
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(bytes.toResponseBody()).build()
        }.build()
        val updater = AppUpdater(context, client, enabled = true) { "test" }
        val release = Release("99.0.1", apk.size.toLong(), hash)
        updater.install(release)
        assertEquals(UpdateState.Idle, updater.state.value)
        assertEquals(release, updater.check())
        assertEquals(UpdateState.Available(release), updater.state.value)
        updater.install(release.copy(version = "99.0.2"))
        assertEquals(UpdateState.Available(release), updater.state.value)
        assertEquals(release, updater.check())
        assertEquals(2, checks)
        assertEquals(1, downloads)
        offline = true
        val restored = AppUpdater(context, client, enabled = true) { "test" }
        assertEquals(UpdateState.Idle, restored.state.value)
        assertEquals(release, restored.check())
        File(context.cacheDir, "updates/Menaka-99.0.1.apk").writeBytes(ByteArray(apk.size))
        restored.install(release)
        assertEquals(release, (restored.state.value as UpdateState.Failed).release)
        assertEquals(1, downloads)
        assertNull(updater.check())
        assertNull((updater.state.value as UpdateState.Failed).release)
        offline = false
        broken = true
        assertNull(updater.check())
        assertEquals(release, (updater.state.value as UpdateState.Failed).release)
        updater.install(release)
        assertTrue(updater.state.value is UpdateState.Failed)
        broken = false
        assertEquals(release, updater.check())
        assertEquals(3, downloads)
        assertFalse(updater.canInstall())
        updater.install(release)
        assertEquals(UpdateState.NeedsPermission(release), updater.state.value)
        assertNull(updater.check())
        // Simulate Later while the settings-return check is suspended on IO.
        val returning = launch(start = CoroutineStart.UNDISPATCHED) { updater.install(release) }
        updater.onInstallAborted()
        returning.join()
        assertEquals(UpdateState.Available(release), updater.state.value)
        assertEquals(3, downloads)
    }
}
