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
            assertTrue(request.url.isHttps)
            assertEquals("Menaka-LinkPreview/1.0 (compatible; WhatsApp)", request.header("User-Agent"))
            respond(request.url.toString()).request(request).protocol(Protocol.HTTP_1_1).message("OK").build()
        }.build()
        return LocalLinkPreview.fetch(previewLinks(url).single(), fixture)
    }

    private fun cover(): Response.Builder {
        val data = ByteArrayOutputStream().also {
            Bitmap.createBitmap(480, 480, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, it)
        }.toByteArray()
        return Response.Builder().code(200).body(data.toResponseBody("image/jpeg".toMediaType()))
    }

    @Test fun restaurantCardUsesThePublishedPhotoAndFullDetailsEvenWithoutCoordinates() {
        val place = "https://maps.google.com/maps?cid=123456789"
        val image = "https://lh3.googleusercontent.com/places/front"
        val result = fetch(place) {
            when (it) {
                place -> html("""<meta content="Café · 24 Market Road" property="og:title">
                    <meta content="$image" property="og:image">
                    <meta content="★★★★☆ · Bakery" property="og:description">""")
                image -> cover()
                else -> throw AssertionError(it)
            }
        }
        assertEquals("Café · 24 Market Road", result.title)
        assertEquals("★★★★☆ · Bakery", result.description)
        assertEquals(480, result.image?.width)
        assertNull(result.mapImage)
    }

    @Test fun deepVideoTagsAndRelativeImageMetadataUsePublicBase() {
        val result = fetch(story) {
            when (it) {
                story -> html("""<head><base href="/media/"><script>${" ".repeat(850_000)}</script>
                    <meta itemprop="name" content="Video"><link itemprop="thumbnailUrl" href="photo.jpg">
                    <meta name="description" content="Episode 1"></head>""")
                "https://example.com/media/photo.jpg" -> cover()
                else -> throw AssertionError(it)
            }
        }
        assertEquals("Video", result.title)
        assertEquals("Episode 1", result.description)
        assertNotNull(result.image)
    }

    @Test fun directPicturesLoadAndUnavailableImagesKeepTheTitleAndDescription() {
        assertNotNull(fetch("http://example.com/cover.jpg") {
            assertEquals("https://example.com/cover.jpg", it)
            cover()
        }.image)
        assertEquals(LinkMetadata("Story", "Text"), fetch(story) {
            if (it == story) html("""<title>Story</title><meta name="description" content="Text">
                <meta property="og:image" content="/missing.jpg">""")
            else html("no image").code(404)
        })
    }

    @Test fun instagramThumbnailsKeepTheirCacheIdWithoutAdmittingOtherKeys() {
        val image = "https://scontent.cdninstagram.com/photo.jpg?ig_cache_key=example"
        val result = fetch("https://www.instagram.com/share/fixture") {
            when (it) {
                "https://www.instagram.com/share/fixture" -> html("""<meta property="og:image" content="$image">""")
                image -> cover()
                else -> throw AssertionError(it)
            }
        }
        assertNotNull(result.image)
        assertNull(eligible(image.replace("cdninstagram.com", "cdninstagram.com.example"), ""))
        assertNull(eligible("$image&api_key=private", ""))
    }

    @Test fun onlyUsePublicDataFromDiscoveredJsonMediaCards() {
        fun video(endpoint: String) = fetch(story) {
            when (it) {
                story -> html("""<title>Video site</title>
                    <link rel="alternate" type="application/json+oembed" href="$endpoint">""")
                "https://example.com/embed" -> Response.Builder().code(200).body("""
                    {"title":"Trail ride","thumbnail_url":"https://images.example.com/frame.jpg",
                     "html":"<iframe src='https://x.example.com/'></iframe>"}
                    """.trimIndent().toResponseBody("application/json".toMediaType()))
                "https://images.example.com/frame.jpg" -> cover()
                else -> throw AssertionError(it)
            }
        }
        val result = video("/embed")
        assertEquals("Trail ride", result.title)
        assertNotNull(result.image)
        assertEquals(LinkMetadata("Video site"), video("https://another.example.com/embed"))
        assertEquals(LinkMetadata("Video site"), video("/embed?token=secret"))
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
