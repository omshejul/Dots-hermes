package app.dotshermes.data.gateway

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import okhttp3.Cache
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.math.*

private const val coord = """(-?[0-9]{1,3}(?:\.[0-9]+)?)"""
private val pair = Regex("$coord, *$coord")
private val marker = Regex("!3d$coord!4d$coord(?=!|$)")

// Never infer a destination from a camera, origin, waypoint or a text search.
internal fun HttpUrl.mapPin(): Pair<Double, Double>? {
    if (!mapsPage()) return null
    val action = pathSegments.getOrNull(1).orEmpty()
    if (action !in listOf("", "place", "dir", "search") || action.isEmpty() && pathSegments.size > 2) return null
    val stops = pathSegments.drop(2).takeWhile { !it.startsWith("@") && !it.startsWith("data=") }
    val route = action == "dir" || "destination" in queryParameterNames || "daddr" in queryParameterNames
    if ("destination_place_id" in queryParameterNames || "query_place_id" in queryParameterNames) return null
    val keys = if (route) listOf("destination", "daddr") else listOf("query", "q")
    val values = keys.flatMap(::queryParameterValues)
    if (values.size > 1) return null
    val path = if (route) stops.drop(1).lastOrNull { it.isNotEmpty() } else stops.firstOrNull()
    val label = if (values.isEmpty()) path?.replace('+', ' ') else values.first()
    val hit = pair.matchEntire(label.orEmpty().trim()) ?: run {
        if (route || action != "place" || values.isNotEmpty()) return null
        pathSegments.filter { it.startsWith("data=") }.flatMap { marker.findAll(it) }.singleOrNull() ?: return null
    }
    val lat = hit.groupValues[1].toDouble()
    val lon = hit.groupValues[2].toDouble()
    return if (lat in -85.0..85.0 && lon in -180.0..180.0) lat to lon else null
}

// OkHttp honors the tile server's expiry and validators. Only tile URLs go into this cache.
private var tiles: OkHttpClient? = null
@Synchronized private fun tileClient(context: Context) = tiles ?: LocalLinkPreview.client.newBuilder()
    .cache(Cache(context.cacheDir.resolve("osm-tiles"), 32L * 1024 * 1024)).build().also { tiles = it }

internal fun linkMapImage(context: Context, pin: Pair<Double, Double>) =
    try { centeredMap(pin, tileClient(context)) } catch (_: Exception) { null }

// Web Mercator at zoom 15. Fetch only the tiles intersecting this 512x256 crop (at most six).
internal fun centeredMap(pin: Pair<Double, Double>, client: OkHttpClient): Bitmap {
    val n = 1 shl 15
    val left = ((pin.second + 180) / 360 * n * 256).roundToInt() - 256
    val top = ((1 - asinh(tan(Math.toRadians(pin.first))) / PI) * n * 128).roundToInt() - 128
    val image = Bitmap.createBitmap(512, 256, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(image)
    val deadline = System.nanoTime() + 3_000_000_000L
    for (y in top / 256..(top + 255) / 256) for (x in left.floorDiv(256)..(left + 511).floorDiv(256)) {
        val request = Request.Builder().url("https://tile.openstreetmap.org/15/${x.mod(n)}/$y.png")
            .header("User-Agent", "Menaka/1.0 (+https://github.com/omshejul/Dots-hermes)")
            .header("Accept", "image/png").build()
        val call = client.newCall(request)
        call.timeout().deadlineNanoTime(deadline)
        call.timeout().throwIfReached()
        call.execute().use { response ->
            val body = requireNotNull(response.body)
            check(response.code == 200 && body.contentType()?.toString()?.substringBefore(';') == "image/png")
            check(!body.source().request(128 * 1024L + 1))
            val bytes = body.source().readByteArray()
            val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
            check(info.outWidth == 256 && info.outHeight == 256 && info.outMimeType == "image/png")
            val tile = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            canvas.drawBitmap(tile, (x * 256 - left).toFloat(), (y * 256 - top).toFloat(), null)
        }
    }
    return image
}
