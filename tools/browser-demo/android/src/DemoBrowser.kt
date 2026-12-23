package app.dotshermes

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.UUID

internal suspend fun demoRequest(context: Context): Request? = withContext(Dispatchers.IO) {
    val prefs = context.getSharedPreferences("test-browser", Context.MODE_PRIVATE)
    val id = prefs.getString("device", null) ?: UUID.randomUUID().toString().takeIf {
        prefs.edit().putString("device", it).commit()
    } ?: return@withContext null
    Request.Builder().url("wss://menaka.theom.app/dots/test-browser")
        .header("Authorization", "Bearer " + BuildConfig.BROWSER_TEST_TOKEN)
        .header("X-Menaka-Test-Device", id).build()
}
