package app.dotshermes.ui.chat

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.platform.UriHandler

private const val gmail = "com.google.android.gm"
private val mailbox = Regex("""/mail(?:/u/([^/]+))?/?""")
private val address = Regex("""[a-zA-Z0-9._+=-]+@[a-zA-Z0-9.-]+""")
private val conversation = Regex(
    """(?:(?:inbox|all|sent|starred|important|spam|trash|snoozed)|(?:label|category|search)/[^?#]+)/[a-zA-Z0-9_-]{12,128}"""
)

// Gmail does not guarantee a public thread deep link. Never synthesize a mailbox or
// turn a Gmail API id into a Message-ID. Only request the exact URL or one exact search.
private fun gmailIntent(url: String): Intent? {
    val uri = Uri.parse(url)
    if (!uri.scheme.equals("https", true) || !uri.encodedAuthority.equals("mail.google.com", true)) return null
    val path = mailbox.matchEntire(uri.encodedPath.orEmpty()) ?: return null
    val account = Uri.decode(path.groupValues[1])
    if (account.isNotEmpty() && !account.all { it in '0'..'9' } && !address.matches(account)) return null
    val fragment = uri.fragment.orEmpty()
    if (conversation.matches(fragment) && (uri.query == null ||
            uri.query.orEmpty().matches(Regex("""authuser=[a-zA-Z0-9._+@=-]+""")))) {
        return Intent(Intent.ACTION_VIEW, uri).setPackage(gmail)
    }
    if (uri.query != null || !fragment.startsWith("search/rfc822msgid:")) return null
    val id = fragment.substringAfter(':')
    if (id.length > 512 || !address.matches(id)) return null
    return Intent(Intent.ACTION_SEARCH).setPackage(gmail).apply {
        putExtra(SearchManager.QUERY, "rfc822msgid:$id")
        // A web account index isn't an Android account name. Gmail may ignore this hint.
        if ('@' in account) putExtra("accountName", account)
    }
}

internal class GmailLinks(
    private val fallback: UriHandler,
    private val launch: (Intent) -> Unit,
) : UriHandler {
    override fun openUri(uri: String) {
        val url = webTarget(uri) ?: return
        val intent = gmailIntent(url)
        if (intent != null) {
            try {
                launch(intent)
                return
            } catch (_: ActivityNotFoundException) {
                // App missing or this version doesn't handle the requested action.
            } catch (_: SecurityException) {
                // Restricted handler or work profile.
            }
        }
        fallback.openUri(url)
    }
}
