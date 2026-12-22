package app.dotshermes.ui.chat

import app.dotshermes.data.gateway.LinkMetadata
import app.dotshermes.data.gateway.isMapsLink
import app.dotshermes.data.gateway.previewLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaceLinkPreviewTest {
    private fun link(url: String) = previewLinks(url).single()

    @Test fun onlyMapsHostsAndPathsGetPlaceCards() {
        listOf("maps.google.com/?q=Delhi", "www.google.co.in/maps/place/Delhi", "google.com/maps",
            "maps.app.goo.gl/A12bc", "goo.gl/maps/AB123").forEach { assertTrue(it, isMapsLink(link("https://$it"))) }
        listOf("www.google.com/search?q=Delhi", "www.google.com/mapsplus", "maps.google.com.evil.test/maps",
            "goo.gl/AB123", "maps.app.goo.gl/abcde/more").forEach { assertFalse(it, isMapsLink(link("https://$it"))) }
    }

    @Test fun sharedLinksUseOnlyVettedMapsDestinationsForPlaceText() {
        val short = link("https://maps.app.goo.gl/abc123")
        val redirect = "https://www.google.com/maps/place/Caf%C3%A9+C%2B%2B,+Matia+Mahal,+Delhi/@0,0,14z"
        val metadata = LinkMetadata(title = "Google Maps", resolvedUrl = redirect)
        assertEquals(PlaceText("Café C++", "Matia Mahal, Delhi"), placeText(short, metadata))
        assertEquals(PlaceText("Café C++", "Matia Mahal, Delhi"),
            placeText(link("https://maps.google.com/?cid=12345"), metadata))
        assertEquals(PlaceText("", ""),
            placeText(short, metadata.copy(resolvedUrl = redirect.replace("www.google.com", "example.org"))))
    }

    @Test fun explicitLabelAndPublicDetailsSurviveGenericOrMissingMetadata() {
        val short = link("[Lunch stop](https://goo.gl/maps/abc123)")
        assertEquals(PlaceText("Lunch stop", ""), placeText(short, null))
        assertEquals(PlaceText("Lunch stop", ""), placeText(short, LinkMetadata(title = "Google Maps")))
        assertEquals(PlaceText("Café One · Old Delhi", ""),
            placeText(short, LinkMetadata(title = "Café One · Old Delhi - Google Maps")))
    }

    @Test fun opaquePlaceHasOneDomainUntilGoogleSuppliesRealDetails() {
        val cid = link("https://maps.google.com/maps?cid=12345678901234")
        assertEquals(PlaceText("", ""), placeText(cid, null))
        assertEquals(PlaceText("", ""), placeText(cid, LinkMetadata("Google Maps", "Find local businesses, view maps")))
        val details = LinkMetadata("Market Bakery · 24 Market Road, Central District", "★★★★☆ · Local bakery")
        assertEquals(PlaceText(details.title, details.description), placeText(cid, details))
    }

    @Test fun readDestinationWithoutUsingCameraOrOriginAsPlace() {
        val maps = "https://www.google.com/maps"
        assertEquals(PlaceText("Delhi", "India"), placeText(link("$maps/dir/Pune/Delhi,+India/@0,0,14z"), null))
        assertEquals(PlaceText("Red Fort", "Delhi"), placeText(link("$maps/search/?api=1&query=Red+Fort%2C+Delhi"), null))
        assertEquals(PlaceText("28.655,77.24", ""), placeText(link("$maps?q=28.655,77.24"), null))
        assertEquals(PlaceText("", ""), placeText(link("$maps/@0,0,14z"), null))
        assertEquals(PlaceText("", ""), placeText(link("$maps/dir/Origin/@0,0,14z"), null))
        assertEquals(PlaceText("Lunch", ""), placeText(link("[Lunch]($maps?q=place_id:Example12345)"), null))
    }
}
