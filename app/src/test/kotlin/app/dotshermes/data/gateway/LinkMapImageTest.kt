package app.dotshermes.data.gateway

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LinkMapImageTest {
    private val maps = "https://www.google.com/maps"

    @Test fun onlyExplicitDestinationsSupplyPins() {
        listOf("?q=12.3,-45.6", "/search/?query=12.3%2C-45.6", "/place/12.3,-45.6/@1,2,3z",
            "/place/Park/@1,2,3z/data=!4m1!3d12.3!4d-45.6!6s", "/dir/1,2/12.3,-45.6/@1,2,3z",
            "/dir/?origin=1,2&destination=12.3,-45.6", "?saddr=1,2&daddr=12.3,-45.6").forEach {
            assertEquals(it, 12.3 to -45.6, (maps + it).toHttpUrl().mapPin())
        }
        listOf("?center=1,2", "?ll=1,2", "/place/Park/@1,2,3z", "/dir/1,2/",
            "/dir/1,2/Park/data=!3d1!4d2", "/dir/?origin=1,2", "?q=1,2&q=3,4", "?query=1,2&q=1,2",
            "?query=1,2&query_place_id=other", "/dir/?destination=1,2&destination_place_id=other",
            "/place/Park/data=!3d1!4d2!3d3!4d4", "?query=Park", "?q=85.1,1", "?q=1,181", "/api/?q=1,2").forEach {
            assertNull(it, (maps + it).toHttpUrl().mapPin())
        }
        assertNull("https://example.org/maps?q=1,2".toHttpUrl().mapPin())
    }

    @Test fun cropUsesOnlyTheFourIntersectingTilesAtTheEquatorAndWrapsAtTheDateLine() {
        fun png(color: Int): ByteArray {
            val tile = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
            tile.eraseColor(color)
            val bytes = ByteArrayOutputStream()
            tile.compress(Bitmap.CompressFormat.PNG, 100, bytes)
            return bytes.toByteArray()
        }
        val red = png(Color.RED)
        val blue = png(Color.BLUE)
        val paths = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("https://tile.openstreetmap.org", request.url.toString().removeSuffix(request.url.encodedPath))
            assertTrue(request.header("User-Agent").orEmpty().startsWith("Menaka/"))
            assertNull(request.header("Referer"))
            paths += request.url.encodedPath
            val bytes = if (request.url.pathSegments[1] == "16383") red else blue
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(bytes.toResponseBody("image/png".toMediaType())).build()
        }.build()
        val map = centeredMap(0.0 to 0.0, client)
        assertEquals(512, map.width)
        assertEquals(256, map.height)
        assertEquals(Color.RED, map.getPixel(255, 128))
        assertEquals(Color.BLUE, map.getPixel(256, 128))
        assertEquals(listOf("/15/16383/16383.png", "/15/16384/16383.png",
            "/15/16383/16384.png", "/15/16384/16384.png"), paths)
        paths.clear()
        centeredMap(0.0 to -180.0, client)
        assertEquals(setOf("32767", "0"), paths.map { it.split('/')[2] }.toSet())
    }
}
