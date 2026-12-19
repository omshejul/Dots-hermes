package app.dotshermes.places

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.dotshermes.BuildConfig
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.maps.android.compose.*
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private fun Point.latLng() = LatLng(lat, lng)

internal const val RADIUS = 100f

internal fun Location.usablePin(now: Long): Point? {
    if (!hasAccuracy() || accuracy !in 0f..RADIUS ||
        now - elapsedRealtimeNanos !in 0L..30_000_000_000L ||
        latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
    return Point(latitude, longitude)
}

internal fun Context.canLocate() = fineLocation() ||
    checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

@SuppressLint("MissingPermission")
private suspend fun Context.locate(): Location? = suspendCancellableCoroutine { continuation ->
    val cancel = CancellationTokenSource()
    continuation.invokeOnCancellation { cancel.cancel() }
    val request = CurrentLocationRequest.Builder().setPriority(Priority.PRIORITY_HIGH_ACCURACY)
        .setMaxUpdateAgeMillis(10000).setDurationMillis(15000).build()
    try {
        LocationServices.getFusedLocationProviderClient(this).getCurrentLocation(request, cancel.token)
            .addOnCompleteListener { result ->
                if (continuation.isActive) continuation.resume(if (result.isSuccessful) result.result else null)
            }
    } catch (_: RuntimeException) {
        continuation.resume(null)
    }
}

@Suppress("DEPRECATION")
@Composable
internal fun MapPicker(initial: String, reminderPin: Point? = null, close: () -> Unit, save: (String, Point) -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val places = remember { Places(app) }
    val start = remember(initial, reminderPin) { reminderPin ?: places.point(initial) }
    var name by rememberSaveable { mutableStateOf(initial) }
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf(emptyList<Pair<String, Point>>()) }
    var hint by remember { mutableStateOf("") }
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
    var permitted by remember { mutableStateOf(app.canLocate()) }
    var locating by remember {
        mutableStateOf(available && start == null && app.fineLocation() &&
            LocationManagerCompat.isLocationEnabled(app.getSystemService(LocationManager::class.java)))
    }
    var fix by remember { mutableStateOf<Location?>(null) }
    var settings by remember { mutableStateOf<Intent?>(null) }
    var retry by remember { mutableStateOf(false) }
    val locationSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        retry = true
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permitted = app.canLocate()
        if (permitted) retry = true else {
            hint = "Allow location in Settings or tap the map."
            settings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}"))
        }
    }
    LifecycleResumeEffect(Unit) {
        permitted = app.canLocate()
        onPauseOrDispose { locating = false; fix = null }
    }
    fun stopLocating() {
        locating = false
        fix = null
        settings = null
        hint = ""
    }
    fun centre(p: Point, zoom: Float = 16f) {
        if (!available) return
        scope.launch {
            if (camera.projection == null) {
                camera.position = CameraPosition.fromLatLngZoom(p.latLng(), zoom)
                return@launch
            }
            camera.animate(CameraUpdateFactory.newLatLngZoom(p.latLng(), zoom), 500)
        }
    }
    fun choose(p: Point) {
        keyboard?.hide()
        stopLocating()
        pin = p
        results = emptyList()
        centre(p, camera.position.zoom.coerceAtLeast(16f))
    }
    fun locate(ask: Boolean) {
        keyboard?.hide()
        results = emptyList()
        stopLocating()
        permitted = app.canLocate()
        when {
            !permitted && ask -> permission.launch(arrayOf(
                Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
            !permitted -> hint = "Location access is off. You can still tap the map."
            !LocationManagerCompat.isLocationEnabled(app.getSystemService(LocationManager::class.java)) -> {
                hint = "Turn on your phone’s location."
                settings = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            }
            else -> locating = true
        }
    }
    LaunchedEffect(retry) {
        if (retry) { retry = false; locate(false) }
    }
    LaunchedEffect(locating) {
        if (!locating) return@LaunchedEffect
        val current = withTimeoutOrNull(17000) { app.locate() }
        if (!locating) return@LaunchedEffect
        locating = false
        if (current == null) {
            hint = "Can’t find you yet. Try again or tap the map."
        } else if (!app.fineLocation()) {
            centre(Point(current.latitude, current.longitude), 13f)
            hint = "Approximate area. Allow precise location to use it as a pin."
            settings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}"))
        } else {
            val point = current.usablePin(android.os.SystemClock.elapsedRealtimeNanos())
            if (point == null) hint = "Location isn’t accurate enough. Try again or tap the map."
            else {
                fix = current
                centre(point, 17f)
            }
        }
    }
    LaunchedEffect(fix) {
        val current = fix ?: return@LaunchedEffect
        delay((30000L - (android.os.SystemClock.elapsedRealtimeNanos() - current.elapsedRealtimeNanos) / 1000000L).coerceAtLeast(0))
        fix = null
    }
    LaunchedEffect(camera) {
        snapshotFlow { camera.isMoving && camera.cameraMoveStartedReason == CameraMoveStartedReason.GESTURE }
            .collect { if (it) stopLocating() }
    }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = close) { Text("Cancel") }
                    val key = placeKey(name)
                    TextButton(enabled = key.isNotBlank() && (reminderPin != null || key != "here") && pin != null && !busy && !locating && fix == null,
                        onClick = { pin?.let { save(key, it) } }) {
                        Text(if (reminderPin != null) "Use this pin" else if (places.point(key) == null) "Save place" else "Replace place")
                    }
                }
                if (reminderPin == null) OutlinedTextField(name, { name = it.take(40) }, Modifier.fillMaxWidth(),
                    enabled = initial.isEmpty(), singleLine = true, label = { Text("Place name") })
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    OutlinedTextField(query, { query = it; results = emptyList(); stopLocating() }, Modifier.weight(1f),
                        enabled = !busy, singleLine = true, label = { Text("Address or landmark") })
                    TextButton(enabled = !busy && query.isNotBlank(), onClick = {
                        keyboard?.hide()
                        stopLocating()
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(when {
                        locating -> "Finding your location…"
                        hint.isNotBlank() -> hint
                        fix != null -> "Your location · accurate to ${fix!!.accuracy.toInt().coerceAtLeast(1)} m"
                        pin != null -> "100 m radius · Tap to move the pin"
                        else -> "Search or tap the map to drop a pin."
                    }, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    settings?.let { intent ->
                        TextButton(onClick = {
                            runCatching { locationSettings.launch(intent) }.onFailure {
                                settings = null
                                hint = "Open Location in your phone settings."
                            }
                        }) { Text("Settings") }
                    }
                }
                if (available) Box(Modifier.weight(1f).fillMaxWidth()) {
                    GoogleMap(
                        modifier = Modifier.fillMaxSize(),
                        cameraPositionState = camera,
                        properties = MapProperties(isMyLocationEnabled = permitted && app.canLocate()),
                        uiSettings = MapUiSettings(mapToolbarEnabled = false, myLocationButtonEnabled = false, zoomControlsEnabled = false),
                        onMapClick = { if (!busy) choose(Point(it.latitude, it.longitude)) },
                        onMapLongClick = { if (!busy) choose(Point(it.latitude, it.longitude)) }
                    ) {
                        pin?.let { p ->
                            Circle(center = p.latLng(), radius = RADIUS.toDouble(), fillColor = Color(0x313C8DFF),
                                strokeColor = Color(0xFF286DEE), strokeWidth = 4f)
                            key(p) { Marker(state = remember { MarkerState(position = p.latLng()) }) }
                        }
                    }
                    LocatorControls(pin != null, locating, fix != null, busy,
                        onLocate = { locate(true) },
                        onReturn = {
                            stopLocating()
                            results = emptyList()
                            pin?.let { centre(it) }
                        },
                        onUse = {
                            val point = fix?.usablePin(android.os.SystemClock.elapsedRealtimeNanos())
                            if (point == null || !app.fineLocation()) locate(true) else choose(point)
                        })
                } else Text("Google Maps unavailable. Search for an address above.")
            }
        }
    }
}


@Composable
internal fun BoxScope.LocatorControls(
    hasPin: Boolean, locating: Boolean, hasFix: Boolean, busy: Boolean,
    onLocate: () -> Unit, onReturn: () -> Unit, onUse: () -> Unit
) {
    Column(Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 36.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.End) {
        if (hasPin) FloatingActionButton(onClick = onReturn, modifier = Modifier.size(48.dp),
            shape = CircleShape, containerColor = MaterialTheme.colorScheme.surface) {
            Icon(Icons.Filled.LocationOn, "Back to pin", tint = Color(0xFFE4483D))
        }
        FloatingActionButton(onClick = { if (!busy && !locating) onLocate() },
            modifier = Modifier.size(48.dp), shape = CircleShape, containerColor = MaterialTheme.colorScheme.surface) {
            if (locating) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            else Icon(Icons.Filled.MyLocation, "My location", tint = Color(0xFF4285F4))
        }
    }
    if (hasFix) Button(onClick = onUse,
        modifier = Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = 36.dp, end = 68.dp)) {
        Text("Use my location")
    }
}
