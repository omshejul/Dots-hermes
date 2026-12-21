package app.dotshermes.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.NorthEast
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.dotshermes.data.gateway.LinkMetadata
import app.dotshermes.data.gateway.PreviewLink
import app.dotshermes.data.gateway.mapsPage
import app.dotshermes.ui.theme.Ink
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLDecoder

private val mapsSuffix = Regex("""\s*[-|–\u2014]\s*Google Maps$""", RegexOption.IGNORE_CASE)
private val coordinates = Regex("""-?\d{1,3}(?:\.\d+)?,\s*-?\d{1,3}(?:\.\d+)?""")

// Read the destination locally. Camera centers, route origins and opaque place IDs aren't place names.
private fun HttpUrl.destination(): String {
    val parts = encodedPathSegments.drop(1)
    val action = parts.firstOrNull().orEmpty()
    val stops = parts.drop(1).takeWhile { !it.startsWith("@") && !it.startsWith("data=") }
    val pathName = when (action) {
        "dir" -> stops.drop(1).lastOrNull { it.isNotEmpty() }
        "place", "search" -> stops.firstOrNull()
        else -> null
    }?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
    val name = when {
        action == "dir" || "daddr" in queryParameterNames -> queryParameter("destination") ?: queryParameter("daddr")
        action == "" || action == "place" || action == "search" -> queryParameter("query") ?: queryParameter("q")
        else -> null
    } ?: pathName
    return name.orEmpty().trim().takeUnless {
        it.startsWith("place_id:") || it.startsWith("@") || it.contains("://") || it.any(Char::isISOControl)
    }.orEmpty()
}

internal data class PlaceText(val title: String, val locality: String)

internal fun placeText(link: PreviewLink, metadata: LinkMetadata?): PlaceText {
    val original = link.lookup.toHttpUrlOrNull()
    val destination = original?.takeIf { it.mapsPage() }?.destination().orEmpty().ifBlank {
        metadata?.resolvedUrl?.toHttpUrlOrNull()?.takeIf { it.mapsPage() }?.destination().orEmpty()
    }
    val point = coordinates.matches(destination)
    val label = link.cardTitle(null).trim().takeUnless { it.equals("Google Maps", true) }.orEmpty()
    val pageTitle = metadata?.title.orEmpty().trim().replace(mapsSuffix, "")
        .takeUnless { it.equals("Google Maps", true) || it.equals(link.hostLabel, true) || it == link.url }.orEmpty()
    val title = pageTitle.substringBefore(" · ").ifBlank { label }.ifBlank {
        if (point) destination else destination.substringBefore(',').trim()
    }.ifBlank {
        // Retain a recognizable short link when no details were available, without exposing route data.
        link.hostLabel + if (original?.mapsPage() == true) "/maps" else original?.encodedPath.orEmpty()
    }
    val locality = pageTitle.substringAfter(" · ", "").ifBlank {
        if (point) destination else destination.substringAfter(',', "").trim()
    }.takeUnless { title.contains(it, ignoreCase = true) }.orEmpty()
    return PlaceText(title, locality)
}

@Composable
internal fun PlaceLinkCard(
    link: PreviewLink, metadata: LinkMetadata?, modifier: Modifier = Modifier,
) {
    val place = remember(link, metadata) { placeText(link, metadata) }
    val muted = Ink.Primary.copy(alpha = .74f)
    Column(modifier) {
        if (metadata != null && metadata.mapImage.isNotEmpty()) LinkMap(metadata)
        else LinkImage(metadata?.image.orEmpty())
        Column(Modifier.padding(horizontal = 11.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(Icons.Rounded.LocationOn, null, Modifier.size(15.dp), tint = Color(0xffef525a))
                Text("Google Maps", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Rounded.NorthEast, null, Modifier.size(15.dp), tint = muted)
            }
            Text(place.title, style = MaterialTheme.typography.titleSmall, color = Ink.Primary,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (place.locality.isNotBlank()) {
                Text(place.locality, style = MaterialTheme.typography.bodySmall, color = muted,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
