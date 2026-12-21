package app.dotshermes.data.gateway

import android.app.Application
import android.graphics.Bitmap
import okhttp3.MediaType.Companion.toMediaType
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
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalLinkPreviewTest {
    private val story = "https://example.com/story"
    private fun html(text: String) = Response.Builder().code(200).body(text.toResponseBody("text/html".toMediaType()))
    private fun redirect(to: String) = html("").code(302).header("Location", to)
    private fun fetch(url: String, respond: (String) -> Response.Builder): LinkMetadata {
        val fixture = LocalLinkPreview.client.newBuilder().addInterceptor {
            val request = it.request()
            assertNull(request.url.fragment)
            assertNull(request.header("Cookie"))
            assertNull(request.header("Authorization"))
            respond(request.url.toString()).request(request).protocol(Protocol.HTTP_1_1).message("OK").build()
        }.build()
        return LocalLinkPreview.fetch(previewLinks(url).single(), fixture)
    }

    @Test fun orderedPublicFallbacksResolveRelativeToFinalPage() {
        val png = ByteArrayOutputStream().also {
            Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        val seen = mutableListOf<String>()
        val result = fetch("$story#private") { url ->
            seen.add(url)
            when (url) {
                story -> redirect("/news/")
                "https://example.com/news/" -> html("""<title>Fallback</title>
                    <meta name="twitter:image" content="cover"><meta name="twitter:description" content="Details">
                    <meta property="og:title" content="A &amp; B"><meta property="og:image" content="//127.0.0.1/pic">
                    <meta property="og:image" content="bad"><meta property="og:image:url" content="bad#repeat">""")
                "https://example.com/news/bad" -> redirect("https://app.t3.codes/private")
                "https://example.com/news/cover" -> Response.Builder().code(200).body(png.toResponseBody("image/png".toMediaType()))
                else -> throw AssertionError(url)
            }
        }
        assertEquals(4, seen.size)
        assertEquals("A & B", result.title)
        assertEquals("Details", result.description)
        assertEquals(560, result.image?.width)
        assertEquals(280, result.image?.height)
    }

    @Test fun noThreadCrawlOrPrivateRedirects() {
        assertEquals(LinkMetadata(), fetch("https://app.t3.codes/private") { throw AssertionError(it) })
        for (unsafe in listOf("https://app.t3.codes/x", "http://other.test/", "https://192.168.1.2/",
            "https://other.test/?access_token=secret", "https://user:password@other.test/")) {
            assertEquals(LinkMetadata(), fetch(story) { assertEquals(story, it); redirect(unsafe) })
        }
        for (ip in listOf("127.0.0.1", "10.0.0.1", "169.254.169.254", "168.63.129.16", "100.64.0.1",
            "192.0.2.9", "::1", "fd00::1", "2002:7f00:1::", "2001:db8::1")) {
            assertFalse(ip, LocalLinkPreview.publicAddress(InetAddress.getByName(ip)))
        }
        assertTrue(LocalLinkPreview.publicAddress(InetAddress.getByName("1.1.1.1")))
    }

    @Test fun onlyTrustedMapsRedirectsExposeDestinationAndGenericLogosAreSkipped() {
        val short = "https://maps.app.goo.gl/Abcd123"
        val final = "https://www.google.com/maps/place/Park/data=!3d12.34!4d56.78"
        val result = fetch(short) {
            if (it == short) redirect("$final?utm_source=private#private")
            else html("""<title>Park</title><meta property="og:image" content="/branding/maps.png">""")
        }
        assertEquals(LinkMetadata(title = "Park", resolvedUrl = final), result)
        assertEquals("", fetch(story) { if (it == story) redirect(final) else html("") }.resolvedUrl)
        assertEquals("", fetch(short) { if (it == short) redirect(story) else html("") }.resolvedUrl)
    }
}
