package app.dotshermes.ui.chat

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.request.CachePolicy
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

private const val maxImageBytes = 8L * 1024 * 1024

internal fun imageOriginAllowed(url: HttpUrl): Boolean {
    val host = url.host.trimEnd('.')
    return url.isHttps && url.port == 443 && host.any { !it.isDigit() && it != '.' } && ':' !in host &&
        '.' in host && !host.endsWith(".local") && !host.endsWith(".localhost")
}

internal fun publicImageAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isSiteLocalAddress ||
        address.isLinkLocalAddress || address.isMulticastAddress) return false
    val bytes = address.address
    val first = bytes[0].toInt() and 255
    if (bytes.size == 16) return first in 0x20..0x3f
    return first in 1..223 && !(first == 100 && (bytes[1].toInt() and 255) in 64..127)
}

// No ambient gateway credentials. Check the very addresses OkHttp will connect to, including
// literal IPs (which bypass Dns). Never follow a redirect to another origin or local address.
private fun imageLoader(context: Context): ImageLoader {
    val client = OkHttpClient.Builder()
        .followRedirects(false)
        .callTimeout(20, TimeUnit.SECONDS)
        .dns(object : Dns {
            override fun lookup(hostname: String) = Dns.SYSTEM.lookup(hostname)
                .filter(::publicImageAddress).ifEmpty { throw UnknownHostException() }
        })
        .addInterceptor { chain ->
            val request = chain.request()
            if (!imageOriginAllowed(request.url)) throw UnknownHostException()
            val response = chain.proceed(request)
            // Check the decoded bytes as well as Content-Length (chunked and compressed bodies).
            val body = response.body
            try {
                if (body != null && (body.contentLength() > maxImageBytes || body.source().request(maxImageBytes + 1)))
                    throw IOException("Image is too large")
            } catch (error: IOException) {
                response.close()
                throw error
            }
            response
        }.build()
    return ImageLoader.Builder(context).okHttpClient(client).diskCachePolicy(CachePolicy.DISABLED).build()
}

@Composable
internal fun RemoteImage(url: String, label: String, colors: MdColors) {
    var requested by remember(url) { mutableStateOf(false) }
    var failed by remember(url) { mutableStateOf(false) }
    if (!requested) {
        Column(Modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { requested = true }
            .sizeIn(minHeight = 48.dp).padding(vertical = 4.dp)) {
            Text(label, color = colors.ink, style = MaterialTheme.typography.bodyMedium)
            val action = if (failed) "Retry" else "Load image"
            Text("$action · ${url.toHttpUrl().host}", color = colors.link, style = MaterialTheme.typography.labelLarge)
        }
    } else {
        val context = LocalContext.current.applicationContext
        val loader = remember(context) { imageLoader(context) }
        DisposableEffect(loader) { onDispose { loader.shutdown() } }
        AsyncImage(url, label, imageLoader = loader,
            modifier = Modifier.heightIn(min = 48.dp, max = 280.dp).clip(RoundedCornerShape(10.dp)),
            onError = { failed = true; requested = false })
    }
}
