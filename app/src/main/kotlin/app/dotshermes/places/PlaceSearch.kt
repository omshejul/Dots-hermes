package app.dotshermes.places

import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import app.dotshermes.BuildConfig
import com.google.android.gms.maps.model.LatLng
import com.google.android.libraries.places.api.Places as GooglePlaces
import com.google.android.libraries.places.api.model.AutocompleteSessionToken
import com.google.android.libraries.places.api.model.CircularBounds
import com.google.android.libraries.places.api.model.Place
import com.google.android.libraries.places.api.net.FetchPlaceRequest
import com.google.android.libraries.places.api.net.FindAutocompletePredictionsRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

internal data class PlaceMatch(val title: String, val address: String, val id: String = "", val point: Point? = null)

@Suppress("DEPRECATION")
internal class PlaceSearch(private val app: Context) {
    private val client by lazy {
        if (!GooglePlaces.isInitialized()) {
            val key = app.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_META_DATA)
                .metaData.getString("com.google.android.geo.API_KEY")
            GooglePlaces.initializeWithNewPlacesApiEnabled(app, requireNotNull(key))
        }
        GooglePlaces.createClient(app)
    }
    private var session: AutocompleteSessionToken? = null
    fun reset() { session = null }

    suspend fun suggest(query: String, near: LatLng?): List<PlaceMatch> {
        if (!BuildConfig.MAPS_CONFIGURED) return emptyList()
        val token = session ?: AutocompleteSessionToken.newInstance().also { session = it }
        val request = FindAutocompletePredictionsRequest.builder().setQuery(query).setSessionToken(token)
        // Prefer places in the visible city, without filtering out a different city typed by name.
        if (near != null) request.setLocationBias(CircularBounds.newInstance(near, 20000.0))
        return client.findAutocompletePredictions(request.build()).await().autocompletePredictions.map {
            PlaceMatch(it.getPrimaryText(null).toString(), it.getSecondaryText(null).toString(), it.placeId)
        }
    }

    suspend fun resolve(match: PlaceMatch): Point? {
        match.point?.let { return it }
        val request = FetchPlaceRequest.builder(match.id, listOf(Place.Field.LOCATION)).setSessionToken(session).build()
        reset()
        return client.fetchPlace(request).await().place.location?.let { Point(it.latitude, it.longitude) }
    }

    suspend fun verified(match: PlaceMatch): PlaceMatch? {
        val fields = listOf(Place.Field.ID, Place.Field.DISPLAY_NAME, Place.Field.FORMATTED_ADDRESS,
            Place.Field.LOCATION, Place.Field.TYPES)
        val request = FetchPlaceRequest.builder(match.id, fields).setSessionToken(session).build()
        reset()
        val place = client.fetchPlace(request).await().place
        if (place.id != match.id || place.placeTypes.orEmpty().none {
                it in setOf("establishment", "point_of_interest", "premise", "street_address")
            }) return null
        val pin = place.location ?: return null
        return PlaceMatch(place.displayName.orEmpty(), place.formattedAddress.orEmpty(), match.id,
            Point(pin.latitude, pin.longitude))
    }

    suspend fun addresses(query: String) = withContext(Dispatchers.IO) {
        Geocoder(app).getFromLocationName(query, 5).orEmpty().filter { it.hasLatitude() && it.hasLongitude() }
            .map { PlaceMatch(it.featureName ?: query, it.getAddressLine(0).orEmpty(), point = Point(it.latitude, it.longitude)) }
    }
}
