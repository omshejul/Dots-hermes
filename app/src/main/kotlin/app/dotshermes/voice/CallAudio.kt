// Adapted from AudioSwitch's CommunicationDeviceScanner and AudioSwitch (Apache-2.0).
// Menaka keeps device IDs and reports the actual route separately from requests.
// See assets/call-audio-notices.txt for the upstream sources and license.
package app.dotshermes.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioDeviceInfo.*
import android.media.AudioManager
import android.media.AudioRouting
import android.os.Build
import android.os.Handler
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

internal enum class OutputKind { Phone, Speaker, Wired, Bluetooth, Other }
internal data class CallOutput(val id: Int, val kind: OutputKind, val label: String)
internal data class CallRoutes(
    val outputs: List<CallOutput> = emptyList(),
    val active: CallOutput? = null,
    val pending: Int? = null,
    val failed: Boolean = false,
)

private fun AudioDeviceInfo.output(): CallOutput {
    val name = productName.toString().trim().takeUnless { it.isEmpty() || it == Build.MODEL }
    return when (type) {
        TYPE_BUILTIN_EARPIECE -> CallOutput(id, OutputKind.Phone, "Phone")
        TYPE_BUILTIN_SPEAKER -> CallOutput(id, OutputKind.Speaker, "Speaker")
        TYPE_WIRED_HEADPHONES, TYPE_WIRED_HEADSET -> CallOutput(id, OutputKind.Wired, "Wired headphones")
        TYPE_USB_HEADSET, TYPE_USB_DEVICE -> CallOutput(id, OutputKind.Wired, name ?: "USB headset")
        TYPE_BLUETOOTH_SCO, TYPE_BLUETOOTH_A2DP, TYPE_BLE_HEADSET, TYPE_BLE_SPEAKER, TYPE_HEARING_AID ->
            CallOutput(id, OutputKind.Bluetooth, name ?: "Bluetooth")
        else -> CallOutput(id, OutputKind.Other, name ?: "Audio device")
    }
}

/** All callbacks run on the call's main handler. Audio focus and mode belong to VoiceCall. */
@Suppress("DEPRECATION")
internal class CallAudio(
    private val context: Context,
    private val manager: AudioManager,
    private val main: Handler,
) : AudioDeviceCallback() {
    private val proximity = CallProximity(context)
    val proximityActive get() = proximity.active
    private val state = MutableStateFlow(CallRoutes())
    val routes = state.asStateFlow()
    private var observing = false
    private var dialingOutput: Int? = null
    private var privateStart = false
    private var playback: AudioRouting? = null
    private var unsubscribe: (() -> Unit)? = null
    private val trackChanged = AudioRouting.OnRoutingChangedListener { refresh() }
    private var previousOutput: Int? = null
    private val timeout = Runnable { failSwitch(state.value) }

    // Discover outputs while dialing without opening the mic, changing Android's route
    // or starting a switch timeout that could expire before the server answers.
    fun prepare() {
        if (observing) return
        observing = true
        if (Build.VERSION.SDK_INT >= 31) unsubscribe = watchCommunicationDevice()
        manager.registerAudioDeviceCallback(this, main)
        refresh()
    }

    fun start(track: AudioRouting) {
        prepare()
        playback = track
        if (Build.VERSION.SDK_INT < 31) {
            track.addOnRoutingChangedListener(trackChanged, main)
            val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            val sticky = context.registerReceiver(scoReceiver, filter)
            scoConnected = sticky?.scoState() == AudioManager.SCO_AUDIO_STATE_CONNECTED
            unsubscribe = { context.unregisterReceiver(scoReceiver) }
        }
        val choice = dialingOutput
        dialingOutput = null
        // Read the real route first so a failed request can restore it.
        refresh()
        if (choice != null && choice != state.value.active?.id) selectOutput(choice)
    }

    // The playback thread waits for Android's routing callback, never the UI thread.
    // A rejected private route must not play the first reply aloud on speaker.
    suspend fun awaitInitialOutput() {
        if (!privateStart) return
        val route = routes.first { it.pending == null }
        check(route.active != null && (!route.failed || route.active.kind != OutputKind.Speaker))
    }

    @RequiresApi(31)
    private fun watchCommunicationDevice(): () -> Unit {
        val listener = AudioManager.OnCommunicationDeviceChangedListener { refresh() }
        manager.addOnCommunicationDeviceChangedListener({ main.post(it) }, listener)
        return { manager.removeOnCommunicationDeviceChangedListener(listener) }
    }

    override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refresh()
    override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refresh()

    private fun devices(): List<AudioDeviceInfo> {
        if (Build.VERSION.SDK_INT >= 31) return manager.availableCommunicationDevices
        val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        // Before Android 12, disabling the speaker routes to wired audio whenever it is plugged in.
        val wired = devices.firstOrNull { it.type == TYPE_WIRED_HEADSET || it.type == TYPE_WIRED_HEADPHONES ||
            it.type == TYPE_USB_HEADSET || it.type == TYPE_USB_DEVICE }
        return devices.filter {
            when (it.type) {
                TYPE_BUILTIN_SPEAKER -> true
                TYPE_BUILTIN_EARPIECE -> wired == null
                TYPE_BLUETOOTH_SCO -> manager.isBluetoothScoAvailableOffCall
                else -> it == wired
            }
        }
    }

    private fun refresh() {
        if (!observing) return
        val track = playback
        val old = state.value
        val current = runCatching {
            val outputs = devices().map { it.output() }.sortedBy { it.kind }
            if (scoRequested && outputs.none { it.kind == OutputKind.Bluetooth }) stopSco()
            val active = when {
                Build.VERSION.SDK_INT >= 31 -> manager.communicationDevice?.id
                track != null -> track.routedDevice?.id
                else -> {
                    val kind = when {
                        manager.isBluetoothScoOn -> OutputKind.Bluetooth
                        manager.isSpeakerphoneOn -> OutputKind.Speaker
                        outputs.any { it.kind == OutputKind.Wired } -> OutputKind.Wired
                        else -> OutputKind.Phone
                    }
                    outputs.firstOrNull { it.kind == kind }?.id
                }
            }
            old.copy(outputs = outputs, active = outputs.firstOrNull { it.id == active })
        }.getOrDefault(old.copy(outputs = emptyList(), active = null))
        if (track == null) {
            val choice = current.outputs.firstOrNull { it.id == dialingOutput }
            val removed = dialingOutput != null && choice == null
            if (removed) dialingOutput = null
            state.value = current.copy(active = choice ?: current.active, failed = removed || current.failed)
            return
        }
        proximity.setEarpiece(current.active?.kind == OutputKind.Phone)
        when {
            current.pending == null -> state.value = current
            current.pending == current.active?.id -> {
                main.removeCallbacks(timeout)
                state.value = current.copy(pending = null)
            }
            current.outputs.none { it.id == current.pending } -> failSwitch(current)
            else -> state.value = current
        }
    }

    fun selectOutput(id: Int): Boolean {
        if (!observing) return false
        val current = state.value
        if (playback == null) {
            val choice = current.outputs.firstOrNull { it.id == id } ?: return false
            dialingOutput = id
            privateStart = choice.kind != OutputKind.Speaker
            state.value = current.copy(active = choice, failed = false)
            return true
        }
        if (current.pending == id) return true
        main.removeCallbacks(timeout)
        previousOutput = current.active?.id
        val target = current.outputs.firstOrNull { it.id == id }
        if (target == null || !request(id)) {
            failSwitch(current)
            if (current.pending == null && Build.VERSION.SDK_INT >= 31) refresh()
            return false
        }
        // A request for the current route supersedes an in-flight switch. Otherwise wait
        // for Android's callback. Querying the route immediately can block the UI.
        val pending = id.takeUnless { it == previousOutput }
        state.value = current.copy(pending = pending, failed = false)
        if (pending != null) main.postDelayed(timeout, if (target.kind == OutputKind.Bluetooth) 30_000L else 5_000L)
        return true
    }

    private fun failSwitch(current: CallRoutes) {
        main.removeCallbacks(timeout)
        // Cancel the platform request too, so a slow headset cannot take over after timeout.
        if (current.pending != null || Build.VERSION.SDK_INT < 31) {
            if (previousOutput?.let { request(it) } != true) {
                if (Build.VERSION.SDK_INT >= 31) runCatching { manager.clearCommunicationDevice() }
                else {
                    stopSco()
                    runCatching { manager.isSpeakerphoneOn = false }
                }
            }
        }
        state.value = current.copy(pending = null, failed = true)
    }

    private fun request(id: Int): Boolean = runCatching {
        val device = devices().firstOrNull { it.id == id } ?: return@runCatching false
        if (Build.VERSION.SDK_INT >= 31) return@runCatching manager.setCommunicationDevice(device)
        if (device.type == TYPE_BLUETOOTH_SCO) {
            manager.isSpeakerphoneOn = false
            if (!scoRequested) {
                manager.startBluetoothSco()
                scoRequested = true
            }
            if (scoConnected) manager.isBluetoothScoOn = true
        } else {
            stopSco()
            if (manager.isBluetoothScoOn) manager.isBluetoothScoOn = false
            manager.isSpeakerphoneOn = device.type == TYPE_BUILTIN_SPEAKER
        }
        true
    }.getOrDefault(false)

    private var scoRequested = false
    private var scoConnected = false
    private fun Intent.scoState() = getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR)
    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (playback == null || isInitialStickyBroadcast) return
            val status = intent.scoState()
            scoConnected = status == AudioManager.SCO_AUDIO_STATE_CONNECTED
            if (!scoRequested) return
            if (scoConnected) runCatching { manager.isBluetoothScoOn = true }
            else if (status != AudioManager.SCO_AUDIO_STATE_CONNECTING) {
                stopSco()
                if (state.value.pending != null) failSwitch(state.value)
            }
            refresh()
        }
    }

    private fun stopSco() {
        if (!scoRequested) return
        scoRequested = false
        runCatching { manager.isBluetoothScoOn = false }
        runCatching { manager.stopBluetoothSco() }
    }

    fun close() {
        if (!observing) return
        observing = false
        dialingOutput = null
        val track = playback
        playback = null
        main.removeCallbacks(timeout)
        proximity.setEarpiece(false)
        runCatching { manager.unregisterAudioDeviceCallback(this) }
        runCatching { unsubscribe?.invoke() }
        if (Build.VERSION.SDK_INT < 31) runCatching { track?.removeOnRoutingChangedListener(trackChanged) }
        stopSco()
        state.value = CallRoutes()
    }
}
