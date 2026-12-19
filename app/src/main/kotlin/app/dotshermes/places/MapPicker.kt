package app.dotshermes.places

import android.content.Intent
import android.location.Geocoder
import android.net.Uri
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polygon
import java.io.File

internal const val RADIUS = 100f

@Suppress("DEPRECATION")
@Composable
internal fun MapPicker(initial: String, close: () -> Unit, save: (String, Point) -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val places = remember { Places(app) }
    val start = places.point(initial)
    var name by rememberSaveable { mutableStateOf(initial) }
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf(emptyList<Pair<String, Point>>()) }
    var hint by remember { mutableStateOf("Search or tap the map to drop a pin.") }
    var busy by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf(start) }
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val map = remember {
        Configuration.getInstance().apply {
            userAgentValue = "Menaka/Android (${app.packageName})"
            osmdroidBasePath = File(app.cacheDir, "places")
            osmdroidTileCache = File(osmdroidBasePath, "tiles")
            expirationExtendedDuration = 7L * 86400000
        }
        MapView(context).apply {
            setTileSource(XYTileSource("MenakaOSM", 0, 19, 256, ".png", arrayOf("https://tile.openstreetmap.org/")))
            setMultiTouchControls(true)
            controller.setZoom(if (start == null) 4.0 else 16.0)
            controller.setCenter(start?.let { GeoPoint(it.lat, it.lng) } ?: GeoPoint(21.0, 78.0))
        }
    }
    val circle = remember { Polygon(map).apply {
        fillPaint.color = 0x313C8DFF
        outlinePaint.color = 0xFF286DEE.toInt()
        outlinePaint.strokeWidth = 4f
        infoWindow = null
    } }
    val marker = remember { Marker(map).apply { setAnchor(0.5f, 1f); infoWindow = null } }
    fun choose(p: Point) {
        keyboard?.hide()
        hint = ""
        pin = p
        results = emptyList()
        map.controller.setZoom(16.0)
        map.controller.setCenter(GeoPoint(p.lat, p.lng))
    }
    DisposableEffect(map) {
        map.overlays.add(MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean { choose(Point(p.latitude, p.longitude)); return true }
            override fun longPressHelper(p: GeoPoint) = singleTapConfirmedHelper(p)
        }))
        map.onResume()
        onDispose { map.onPause(); map.onDetach() }
    }
    LaunchedEffect(pin) {
        pin?.let {
            val center = GeoPoint(it.lat, it.lng)
            marker.position = center
            circle.points = Polygon.pointsAsCircle(center, RADIUS.toDouble())
            if (!map.overlays.contains(marker)) map.overlays.addAll(listOf(circle, marker))
            map.invalidate()
        }
    }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = close) { Text("Cancel") }
                    val key = placeKey(name)
                    TextButton(enabled = key.isNotBlank() && key != "here" && pin != null && !busy,
                        onClick = { pin?.let { save(key, it) } }) {
                        Text(if (places.point(key) == null) "Save place" else "Replace place")
                    }
                }
                OutlinedTextField(name, { name = it.take(40) }, Modifier.fillMaxWidth(),
                    enabled = initial.isEmpty(), singleLine = true, label = { Text("Place name") })
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    OutlinedTextField(query, { query = it; results = emptyList() }, Modifier.weight(1f),
                        enabled = !busy, singleLine = true, label = { Text("Address or landmark") })
                    TextButton(enabled = !busy && query.isNotBlank(), onClick = {
                        keyboard?.hide()
                        busy = true
                        pin = null
                        map.overlays.remove(marker)
                        map.overlays.remove(circle)
                        map.invalidate()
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
                Text(if (pin != null && results.isEmpty() && !hint.startsWith("No results")) "${RADIUS.toInt()} m radius · Tap to move the pin" else hint,
                    style = MaterialTheme.typography.bodySmall)
                AndroidView(factory = { map }, modifier = Modifier.weight(1f).fillMaxWidth())
                TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.openstreetmap.org/copyright"))) }) {
                    Text("© OpenStreetMap contributors")
                }
            }
        }
    }
}
