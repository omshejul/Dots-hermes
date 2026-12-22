package app.dotshermes.ui.chat

import app.dotshermes.data.gateway.LinkMetadata
import app.dotshermes.data.gateway.PreviewLink
import app.dotshermes.data.gateway.mapsPage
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

internal data class PlaceText(val title: String, val description: String)

internal fun placeText(link: PreviewLink, metadata: LinkMetadata?): PlaceText {
    val original = link.lookup.toHttpUrlOrNull()
    val destination = original?.takeIf { it.mapsPage() }?.destination().orEmpty().ifBlank {
        metadata?.resolvedUrl?.toHttpUrlOrNull()?.takeIf { it.mapsPage() }?.destination().orEmpty()
    }
    val point = coordinates.matches(destination)
    val label = link.cardTitle(null).trim().takeUnless { it.equals("Google Maps", true) }.orEmpty()
    val pageTitle = metadata?.title.orEmpty().trim().replace(mapsSuffix, "")
        .takeUnless { it.equals("Google Maps", true) || it.equals(link.hostLabel, true) || it == link.url }.orEmpty()
    val title = pageTitle.ifBlank { label }.ifBlank {
        if (point) destination else destination.substringBefore(',').trim()
    }
    val description = metadata?.description.orEmpty().trim()
        .takeUnless { it.startsWith("Find local businesses", true) || it.equals("Google Maps", true) }.orEmpty()
        .ifBlank { if (point) destination else destination.substringAfter(',', "").trim() }
        .takeUnless { title.contains(it, ignoreCase = true) || it.equals(link.hostLabel, true) }.orEmpty()
    return PlaceText(title, description)
}
