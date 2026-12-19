package app.dotshermes.places

import android.location.Geocoder
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.maps.android.compose.*
import androidx.compose.ui.graphics.Color
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.ConnectionResult
import app.dotshermes.BuildConfig

private fun Point.latLng() = LatLng(lat, lng)

internal const val RADIUS = 100f

@Suppress("DEPRECATION")
@Composable
internal fun MapPicker(initial: String, reminderPin: Point? = null, close: () -> Unit, save: (String, Point) -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val places = remember { Places(app) }
    val start = reminderPin ?: places.point(initial)
    var name by rememberSaveable { mutableStateOf(initial) }
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf(emptyList<Pair<String, Point>>()) }
    var hint by remember { mutableStateOf("Search or tap the map to drop a pin.") }
    var busy by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf(start) }
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val available = remember {
        BuildConfig.MAPS_CONFIGURED &&
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(app) == ConnectionResult.SUCCESS
    }
    val camera = rememberCameraPositionState {
        position = CameraPosition.fromLatLngZoom(start?.latLng() ?: LatLng(21.0, 78.0), if (start == null) 4f else 16f)
    }
    fun choose(p: Point) {
        keyboard?.hide()
        hint = ""
        pin = p
        results = emptyList()
        if (available) camera.position = CameraPosition.fromLatLngZoom(p.latLng(), 16f)
    }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = close) { Text("Cancel") }
                    val key = placeKey(name)
                    TextButton(enabled = key.isNotBlank() && (reminderPin != null || key != "here") && pin != null && !busy,
                        onClick = { pin?.let { save(key, it) } }) {
                        Text(if (reminderPin != null) "Use this pin" else if (places.point(key) == null) "Save place" else "Replace place")
                    }
                }
                if (reminderPin == null) OutlinedTextField(name, { name = it.take(40) }, Modifier.fillMaxWidth(),
                    enabled = initial.isEmpty(), singleLine = true, label = { Text("Place name") })
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    OutlinedTextField(query, { query = it; results = emptyList() }, Modifier.weight(1f),
                        enabled = !busy, singleLine = true, label = { Text("Address or landmark") })
                    TextButton(enabled = !busy && query.isNotBlank(), onClick = {
                        keyboard?.hide()
                        busy = true
                        scope.launch {
                            results = withTimeoutOrNull(12000) { withContext(Dispatchers.IO) {
                                runCatching { Geocoder(app).getFromLocationName(query.trim(), 5).orEmpty()
                                    .filter { it.hasLatitude() && it.hasLongitude() }.map {
                                        (it.getAddressLine(0) ?: it.featureName ?: query) to Point(it.latitude, it.longitude)
                                    }
                                }.getOrDefault(emptyList())
                            } }.orEmpty()
                            hint = if (results.isEmpty()) "No results. Try another address or tap the map." else "Choose a result."
                            busy = false
                        }
                    }) { Text(if (busy) "…" else "Search") }
                }
                if (results.isNotEmpty()) LazyColumn(Modifier.heightIn(max = 145.dp)) {
                    items(results) { (address, point) -> TextButton(onClick = { choose(point) }) { Text(address) } }
                }
                Text(if (pin != null && results.isEmpty() && !hint.startsWith("No results") && available) "${RADIUS.toInt()} m radius · Tap to move the pin" else hint,
                    style = MaterialTheme.typography.bodySmall)
                if (available) GoogleMap(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    cameraPositionState = camera,
                    uiSettings = MapUiSettings(mapToolbarEnabled = false),
                    onMapClick = { if (!busy) choose(Point(it.latitude, it.longitude)) },
                    onMapLongClick = { if (!busy) choose(Point(it.latitude, it.longitude)) }
                ) {
                    pin?.let { p ->
                        Circle(center = p.latLng(), radius = RADIUS.toDouble(), fillColor = Color(0x313C8DFF),
                            strokeColor = Color(0xFF286DEE), strokeWidth = 4f)
                        key(p) { Marker(state = remember { MarkerState(position = p.latLng()) }) }
                    }
                } else Text("Google Maps unavailable. Search for an address above.")
            }
        }
    }
}
