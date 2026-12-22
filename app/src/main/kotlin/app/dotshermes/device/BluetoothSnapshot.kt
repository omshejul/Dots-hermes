package app.dotshermes.device

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass.Device
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal fun Context.hasBluetoothAccess(): Boolean {
    val permission = if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_CONNECT else Manifest.permission.BLUETOOTH
    return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}

// Generic hands-free devices could be a car or a headset. Never infer driving.
internal fun bluetoothKind(deviceClass: Int?) = when (deviceClass) {
    Device.AUDIO_VIDEO_CAR_AUDIO -> "car_audio"
    Device.AUDIO_VIDEO_HEADPHONES, Device.AUDIO_VIDEO_WEARABLE_HEADSET -> "headphones"
    Device.WEARABLE_WRIST_WATCH -> "watch"
    else -> "other"
}

@SuppressLint("MissingPermission")
private suspend fun Context.audioDevices(adapter: BluetoothAdapter, profile: Int): List<BluetoothDevice>? {
    if (profile != BluetoothProfile.LE_AUDIO &&
        adapter.getProfileConnectionState(profile) != BluetoothProfile.STATE_CONNECTED) return emptyList()
    val result = CompletableDeferred<List<BluetoothDevice>?>()
    val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(id: Int, proxy: BluetoothProfile) {
            try {
                if (result.isActive) result.complete(runCatching { proxy.connectedDevices }.getOrNull())
            } finally {
                // Android may deliver a proxy after the tool request was cancelled or timed out.
                runCatching { adapter.closeProfileProxy(id, proxy) }
            }
        }

        override fun onServiceDisconnected(id: Int) { result.complete(null) }
    }
    if (!adapter.getProfileProxy(applicationContext, listener, profile)) return null
    return try {
        withTimeoutOrNull(450) { result.await() }
    } finally {
        result.cancel()
    }
}

@SuppressLint("MissingPermission")
internal suspend fun Context.bluetoothSnapshot(): JSONObject {
    if (!hasBluetoothAccess()) return issue("android_permission_required")
    val manager = getSystemService(BluetoothManager::class.java) ?: return issue("bluetooth_unavailable")
    val adapter = manager.adapter ?: return issue("bluetooth_unavailable")
    val enabled = adapter.isEnabled
    val kinds = sortedSetOf<String>()
    var partial = false
    if (enabled) {
        val profiles = buildList {
            add(BluetoothProfile.GATT)
            add(BluetoothProfile.HEADSET)
            add(BluetoothProfile.A2DP)
            if (Build.VERSION.SDK_INT >= 33 && adapter.isLeAudioSupported() == BluetoothStatusCodes.FEATURE_SUPPORTED)
                add(BluetoothProfile.LE_AUDIO)
        }
        for (profile in profiles) {
            try {
                val devices = if (profile == BluetoothProfile.GATT) manager.getConnectedDevices(profile)
                    else audioDevices(adapter, profile)
                if (devices == null) partial = true
                else devices.mapTo(kinds) { bluetoothKind(it.bluetoothClass?.deviceClass) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                partial = true
            }
        }
    }
    if (!hasBluetoothAccess()) return issue("android_permission_required")
    if (enabled != adapter.isEnabled) return issue("bluetooth_changed")
    return JSONObject().put("enabled", enabled).put("connected_kinds", JSONArray(kinds)).put("partial", partial)
}
