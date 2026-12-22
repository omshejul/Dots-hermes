package app.dotshermes.data.gateway

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.dotshermes.ui.chat.publicImageAddress
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

internal object LocalLinkPreview {
    private val rasters = setOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/avif")
    private val mapsLogo = Regex("/(?:branding|logos?|tactile/basepage)/|/[^/]*(?:logo|favicon|pegman|maps_[0-9]+)[^/]*$", RegexOption.IGNORE_CASE)

    // Check every address OkHttp can actually connect to, including mixed DNS answers.
    internal fun publicAddress(ip: InetAddress): Boolean {
        if (!publicImageAddress(ip)) return false
        val (a, b, c, d) = ip.address.map { it.toInt() and 255 }
        if (ip.address.size == 16) {
            val prefix = (a shl 8) or b
            val subnet = (c shl 8) or d
            return prefix != 0x2002 && !(prefix == 0x2001 && (subnet < 0x200 || subnet == 0xdb8)) &&
                !(prefix == 0x3fff && subnet < 0x1000)
        }
        return ip.hostAddress != "168.63.129.16" && !(a == 192 && (b == 0 && c in setOf(0, 2) || b == 88 && c == 99)) &&
            !(a == 198 && (b in 18..19 || b == 51 && c == 100)) && !(a == 203 && b == 0 && c == 113)
    }

    val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
        .callTimeout(3, TimeUnit.SECONDS).dns(object : Dns {
            override fun lookup(hostname: String) = Dns.SYSTEM.lookup("$hostname.").also { addresses ->
                if (addresses.isEmpty() || !addresses.all(::publicAddress)) throw UnknownHostException()
            }
        }).build()

    private fun HttpUrl.safe(): HttpUrl? = newBuilder().fragment(null).build()
        .takeIf { eligible(it.toString(), "")?.isThreadLink == false }

    private fun OkHttpClient.get(start: HttpUrl, deadline: Long): Response? {
        var url = start
        repeat(4) {
            if (System.nanoTime() >= deadline) return null
            // Some sites (including Maps) serve a generic JS shell to ordinary HTTP clients.
            val call = newCall(Request.Builder().url(url)
                .header("User-Agent", "Menaka-LinkPreview/1.0 (compatible; WhatsApp)")
                .build())
            call.timeout().deadlineNanoTime(deadline)
            val response = call.execute()
            if (!response.isRedirect) return response
            response.use { url = url.resolve(it.header("Location") ?: return null)?.safe() ?: return null }
        }
        return null
    }

    private fun Response.thumbnail(): Bitmap? {
        val body = body ?: return null
        if (code != 200 || body.contentType()?.toString()?.substringBefore(';') !in rasters ||
            body.contentLength() > 1_048_576 || body.source().request(1_048_577)) return null
        val bytes = body.source().readByteArray()
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val edge = maxOf(opts.outWidth, opts.outHeight)
        if (opts.outMimeType !in rasters || edge !in 1..4096 || opts.outWidth * opts.outHeight > 6_000_000) return null
        opts.inJustDecodeBounds = false
        opts.inSampleSize = 1
        while (edge / opts.inSampleSize > 1120) opts.inSampleSize *= 2
        val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val scale = 560f / maxOf(image.width, image.height)
        return if (scale >= 1) image else Bitmap.createScaledBitmap(image,
            (image.width * scale).toInt().coerceAtLeast(1), (image.height * scale).toInt().coerceAtLeast(1), true)
    }

    fun load(context: Context, link: PreviewLink): LinkMetadata {
        val data = fetch(link, client)
        if (data.image != null || !isMapsLink(link)) return data
        val pin = link.lookup.toHttpUrlOrNull()?.mapPin() ?: data.resolvedUrl.toHttpUrlOrNull()?.mapPin() ?: return data
        return data.copy(mapImage = linkMapImage(context, pin))
    }

    internal fun fetch(link: PreviewLink, http: OkHttpClient): LinkMetadata {
        val start = link.lookup.toHttpUrlOrNull()?.safe() ?: return LinkMetadata()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        val page = try { http.get(start, deadline) } catch (_: Exception) { null } ?: return LinkMetadata()
        val url = page.request.url
        val maps = isMapsLink(link) && url.mapsPage()
        val resolved = if (maps && start != url) {
            val destination = url.newBuilder()
            val fields = setOf("q", "query", "query_place_id", "destination", "destination_place_id", "daddr")
            (url.queryParameterNames - fields).forEach { destination.removeAllQueryParameters(it) }
            destination.build().toString()
        } else ""
        val head = page.use {
            val mime = it.body?.contentType()?.toString()?.substringBefore(';')
            if (mime in rasters) return LinkMetadata(image = it.thumbnail(), resolvedUrl = resolved)
            if (it.code != 200 || mime !in listOf("text/html", "application/xhtml+xml")) return LinkMetadata(resolvedUrl = resolved)
            // YouTube and other script-heavy pages can publish the card late in the head.
            val prefix = it.peekBody(256 * 1024L).string()
            val html = if (prefix.contains("</head>", true) || prefix.contains("<body", true)) prefix
                else it.peekBody(1280 * 1024L).string()
            Jsoup.parse(html, url.toString()).head()
        }
        val tags = head.select("meta[content]").groupBy({
            it.attr("property").ifBlank { it.attr("name") }.ifBlank { it.attr("itemprop") }.trim().lowercase()
        }, { it.attr("content").trim() })
        fun values(vararg keys: String) = keys.asSequence().flatMap { tags[it].orEmpty() }.filter { it.isNotBlank() }
        val base = head.baseUri().toHttpUrlOrNull() ?: url
        val images = values("og:image:secure_url", "og:image", "og:image:url", "twitter:image", "twitter:image:src", "image", "thumbnailurl")
            .plus(head.select("link[rel=image_src][href],link[itemprop=image][href],link[itemprop=thumbnailUrl][href]").map { it.attr("href") })
            .filter { it.length in 1..2048 }.mapNotNull { base.resolve(it)?.safe() }
            .filterNot { it == url || maps && mapsLogo.containsMatchIn(it.encodedPath) }
            .distinct().take(3)
        fun picture(target: HttpUrl) = try { http.get(target, deadline)?.use { it.thumbnail() } } catch (_: Exception) { null }
        val image = images.firstNotNullOfOrNull(::picture)
        // Some media sites only advertise a JSON oEmbed card. Never embed the returned HTML.
        val embed = if (image == null) head.selectFirst("link[rel=alternate][type=application/json+oembed][href]")
            ?.absUrl("href")?.toHttpUrlOrNull()?.safe()?.takeIf { it.host == url.host }?.let { endpoint ->
                try {
                    http.get(endpoint, deadline)?.use {
                        if (it.code == 200) JSONObject(it.peekBody(64 * 1024L).string()) else null
                    }
                } catch (_: Exception) { null }
            } else null
        return LinkMetadata(
            title = (values("og:title", "twitter:title", "headline").firstOrNull() ?: embed?.optString("title").orEmpty()
                .ifBlank { head.select("title").text() }
                .ifBlank { head.selectFirst("meta[itemprop=name]")?.attr("content").orEmpty() }).take(180),
            description = values("og:description", "twitter:description", "description").firstOrNull().orEmpty().take(320),
            image = image ?: embed?.optString("thumbnail_url")?.toHttpUrlOrNull()?.safe()?.let(::picture),
            resolvedUrl = resolved,
        )
    }
}
