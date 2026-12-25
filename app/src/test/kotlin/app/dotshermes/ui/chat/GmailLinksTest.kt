package app.dotshermes.ui.chat

import android.app.Application
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.LinkAnnotation
import app.dotshermes.data.gateway.previewLinks
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GmailLinksTest {
    private val app = mutableListOf<Intent>()
    private val web = mutableListOf<String>()
    private val fallback = object : UriHandler { override fun openUri(uri: String) { web.add(uri) } }
    private val handler = GmailLinks(fallback) { app.add(it) }
    private val base = "https://mail.google.com/mail/u/fiction%40example.org/"
    private val search = base + "#search/rfc822msgid%3Anote%2B1%40example.org"

    @Test fun threadPreservesAccountFragmentAndEscapes() {
        val links = listOf(base + "#all/18af0123456789ab",
            "https://mail.google.com/mail/u/1/#inbox/FMfcgzExample0123456789",
            "https://mail.google.com/mail/?authuser=1#label/A%20B/18af0123456789ab")
        links.forEach(handler::openUri)
        assertEquals(links, app.map { it.dataString })
        assertTrue(app.all { it.action == Intent.ACTION_VIEW && it.`package` == "com.google.android.gm" })
        assertTrue(web.isEmpty())
    }

    @Test fun sameExactTargetFromTextCardAndSharedLinks() {
        val text = linkedText(search, Color.Blue)
        val inline = text.getLinkAnnotations(0, text.length).single().item as LinkAnnotation.Url
        val body = "[Open email]($search)"
        val urls = listOf(inline.url, previewLinks(body).single().url, sharedUrls(body).single())
        assertEquals(List(3) { search }, urls)
        urls.forEach(handler::openUri)
        assertEquals(List(3) { "rfc822msgid:note+1@example.org" }, app.map { it.getStringExtra(SearchManager.QUERY) })
    }

    @Test fun exactSearchNeverUsesThreadIdAsHeader() {
        handler.openUri(search)
        val intent = app.single()
        assertEquals("com.google.android.gm", intent.`package`)
        assertEquals(Intent.ACTION_SEARCH, intent.action)
        assertEquals("rfc822msgid:note+1@example.org", intent.getStringExtra(SearchManager.QUERY))
        assertEquals("fiction@example.org", intent.getStringExtra("accountName"))
        assertTrue(web.isEmpty())
    }

    @Test fun unavailableOrRestrictedFallsBackOnceUnchanged() {
        GmailLinks(fallback) { throw ActivityNotFoundException() }.openUri(search)
        GmailLinks(fallback) { throw SecurityException() }.openUri(base + "#sent/18af0123456789ab")
        assertEquals(listOf(search, base + "#sent/18af0123456789ab"), web)
    }

    @Test fun noGenericGmailLaunchOrInjectedSearch() {
        val urls = listOf(base, base + "#inbox", base + "#search/rfc822msgid:18af0123456789ab",
            search + "%20OR%20is:unread", base + "?compose=x#all/18af0123456789ab",
            "https://mail.google.com.invalid/mail/u/0/#all/18af0123456789ab",
            "https://example.org/", search.replace("https:", "http:"))
        urls.forEach(handler::openUri)
        handler.openUri("intent://mail.google.com/#Intent;package=evil;end")
        assertTrue(app.isEmpty())
        assertEquals(urls, web)
    }
}
