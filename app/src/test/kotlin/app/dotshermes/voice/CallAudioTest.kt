package app.dotshermes.voice

import android.app.Application
import android.hardware.display.DisplayManager
import android.media.AudioDeviceInfo
import android.media.AudioDeviceInfo.*
import android.media.AudioManager
import android.media.AudioRouting
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit.MILLISECONDS

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class CallAudioTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(AudioManager::class.java)
    private val phone = device(1, TYPE_BUILTIN_EARPIECE)
    private val speaker = device(2, TYPE_BUILTIN_SPEAKER)
    private val wired = device(3, TYPE_WIRED_HEADSET)
    private val track = Playback()

    // Robolectric's builder otherwise gives every device ID 0.
    private fun device(id: Int, type: Int, name: String = ""): AudioDeviceInfo {
        val info = AudioDeviceInfoBuilder.newBuilder().setType(type).build()
        val port = ReflectionHelpers.getField<Any>(info, "mPort")
        ReflectionHelpers.setField(ReflectionHelpers.getField<Any>(port, "mHandle"), "mId", id)
        ReflectionHelpers.setField(port, "mName", name)
        return info
    }

    private fun prepare() = CallAudio(app, manager, Handler(Looper.getMainLooper())).also { it.prepare() }
    private fun start() = CallAudio(app, manager, Handler(Looper.getMainLooper())).also { it.start(track) }
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, MILLISECONDS)

    @Test fun dialingSpeakerChoiceSurvivesSlowConnectionAndAppliesAtPlayback() {
        val audio = shadowOf(manager)
        audio.setAvailableCommunicationDevices(listOf(phone, speaker))
        manager.setCommunicationDevice(phone)
        val call = prepare()
        assertEquals(phone.id, call.routes.value.active?.id)
        assertTrue(call.selectOutput(speaker.id))
        assertEquals(speaker.id, call.routes.value.active?.id)
        assertNull(call.routes.value.pending)
        // A slow handshake must not consume the route switch timeout.
        audio.callOnCommunicationDeviceChangedListeners(phone)
        advance(6_000)
        assertSame(phone, manager.communicationDevice)
        assertEquals(speaker.id, call.routes.value.active?.id)
        assertFalse(call.routes.value.failed)
        call.start(track)
        assertSame(speaker, manager.communicationDevice)
        audio.callOnCommunicationDeviceChangedListeners(speaker)
        advance(6_000)
        assertEquals(speaker.id, call.routes.value.active?.id)
        assertNull(call.routes.value.pending)
        assertFalse(call.routes.value.failed)
        call.close()
    }

    @Test fun privateOutputHoldsTheFirstReplyUntilConfirmedOrExplicitlyOverridden() = runBlocking {
        val audio = shadowOf(manager)
        audio.setAvailableCommunicationDevices(listOf(phone, speaker, wired))
        manager.setCommunicationDevice(speaker)
        for (result in listOf("confirmed", "rejected", "timeout", "override")) {
            val call = prepare()
            assertTrue(call.selectOutput(wired.id))
            audio.lockCommunicationDevice(result == "rejected")
            call.start(track)
            val playback = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { call.awaitInitialOutput() }.isSuccess
            }
            if (result != "rejected") assertFalse(playback.isCompleted)
            when (result) {
                "confirmed" -> { audio.callOnCommunicationDeviceChangedListeners(wired); advance(1) }
                "timeout" -> advance(5_000)
                "override" -> assertTrue(call.selectOutput(speaker.id))
            }
            assertEquals(result, result == "confirmed" || result == "override", withTimeout(1000) { playback.await() })
            call.close()
            audio.lockCommunicationDevice(false)
            manager.setCommunicationDevice(speaker)
        }
    }

    @Test fun turningSpeakerBackOffBeforeConnectingKeepsThePhoneRoute() {
        shadowOf(manager).setAvailableCommunicationDevices(listOf(phone, speaker))
        manager.setCommunicationDevice(phone)
        val call = prepare()
        assertTrue(call.selectOutput(speaker.id))
        assertTrue(call.selectOutput(phone.id))
        assertEquals(phone.id, call.routes.value.active?.id)
        assertNull(call.routes.value.pending)
        call.start(track)
        assertSame(phone, manager.communicationDevice)
        assertNull(call.routes.value.pending)
        call.close()
    }

    @Test fun unpluggingSelectedHeadsetDuringDialingForgetsTheChoice() {
        val audio = shadowOf(manager)
        audio.setAvailableCommunicationDevices(listOf(phone, speaker))
        manager.setCommunicationDevice(phone)
        val call = prepare()
        audio.addAvailableCommunicationDevice(wired, true)
        assertTrue(call.selectOutput(wired.id))
        assertEquals(wired.id, call.routes.value.active?.id)
        audio.removeAvailableCommunicationDevice(wired, true)
        assertFalse(call.routes.value.outputs.any { it.id == wired.id })
        assertFalse(call.selectOutput(wired.id))
        audio.addAvailableCommunicationDevice(wired, true)
        call.start(track)
        assertSame(phone, manager.communicationDevice)
        assertNull(call.routes.value.pending)
        call.close()
    }

    @Test fun hangingUpWhileDialingDiscardsSelectionAndIgnoresLateCallbacks() {
        val audio = shadowOf(manager)
        audio.setAvailableCommunicationDevices(listOf(phone, speaker))
        manager.setCommunicationDevice(phone)
        val call = prepare()
        assertTrue(call.selectOutput(speaker.id))
        audio.callOnCommunicationDeviceChangedListeners(phone)
        call.close()
        audio.addAvailableCommunicationDevice(wired, true)
        advance(6_000)
        assertEquals(CallRoutes(), call.routes.value)
        assertFalse(call.selectOutput(speaker.id))
        assertSame(phone, manager.communicationDevice)
    }

    @Suppress("DEPRECATION")
    @Config(sdk = [28])
    @Test fun legacyDialingSelectionAppliesWhenPlaybackBecomesAvailable() {
        shadowOf(manager).setOutputDevices(listOf(phone, speaker))
        track.route(phone)
        val call = prepare()
        assertTrue(call.selectOutput(speaker.id))
        assertEquals(speaker.id, call.routes.value.active?.id)
        assertNull(call.routes.value.pending)
        assertFalse(manager.isSpeakerphoneOn)
        call.start(track)
        assertTrue(manager.isSpeakerphoneOn)
        track.route(speaker)
        assertEquals(speaker.id, call.routes.value.active?.id)
        assertNull(call.routes.value.pending)
        call.close()
        assertNull(track.listener)
    }

    @Test fun selectByDeviceIdAndRejectFailedOrDisconnectedRoutes() {
        val buds = device(4, TYPE_BLE_HEADSET, "Buds")
        val car = device(5, TYPE_BLUETOOTH_SCO, "Car")
        val audio = shadowOf(manager)
        audio.setAvailableCommunicationDevices(listOf(phone, speaker, buds, car))
        manager.setCommunicationDevice(phone)
        val call = start()
        assertEquals(listOf("Phone", "Speaker", "Buds", "Car"), call.routes.value.outputs.map { it.label })
        audio.lockCommunicationDevice(true)
        assertFalse(call.selectOutput(speaker.id))
        assertTrue(call.routes.value.failed)
        assertNull(call.routes.value.pending)
        assertEquals(OutputKind.Phone, call.routes.value.active?.kind)
        audio.lockCommunicationDevice(false)
        assertTrue(call.selectOutput(car.id))
        assertFalse(call.routes.value.failed)
        assertEquals(car.id, call.routes.value.pending)
        assertSame(car, manager.communicationDevice)
        assertEquals(phone.id, call.routes.value.active?.id)
        audio.callOnCommunicationDeviceChangedListeners(car)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(car.id, call.routes.value.active?.id)
        assertNull(call.routes.value.pending)
        audio.addAvailableCommunicationDevice(wired, true)
        assertTrue(call.routes.value.outputs.any { it.id == wired.id })
        audio.removeAvailableCommunicationDevice(car, true)
        assertNull(call.routes.value.active)
        assertFalse(call.selectOutput(car.id))
        assertTrue(call.selectOutput(phone.id))
        assertSame(phone, manager.communicationDevice)
        call.close()
    }

    @Test fun bluetoothTimeoutIsFixedAndRestoresPhoneEvenIfTheCallbackArrivesLate() {
        val buds = device(4, TYPE_BLE_HEADSET)
        val audio = shadowOf(manager)
        audio.setAvailableCommunicationDevices(listOf(phone, speaker, buds))
        manager.setCommunicationDevice(phone)
        val call = start()
        assertTrue(call.selectOutput(buds.id))
        advance(25_000)
        manager.setCommunicationDevice(phone)
        audio.addAvailableCommunicationDevice(wired, true)
        assertTrue(call.selectOutput(buds.id))
        advance(4_999)
        assertEquals(buds.id, call.routes.value.pending)
        manager.setCommunicationDevice(buds)
        advance(1)
        assertSame(phone, manager.communicationDevice)
        assertTrue(call.routes.value.failed)
        assertNull(call.routes.value.pending)
        audio.callOnCommunicationDeviceChangedListeners(buds)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(phone.id, call.routes.value.active?.id)
        call.close()
    }

    @Test fun pendingSwitchCanBeReplacedCancelledOrDisconnected() {
        val buds = device(4, TYPE_BLUETOOTH_SCO)
        val audio = shadowOf(manager)
        audio.setAvailableCommunicationDevices(listOf(phone, speaker, buds))
        manager.setCommunicationDevice(phone)
        val call = start()
        assertTrue(call.selectOutput(speaker.id))
        advance(4_999)
        assertTrue(call.selectOutput(buds.id))
        advance(1)
        assertEquals(buds.id, call.routes.value.pending)
        assertTrue(call.selectOutput(phone.id))
        assertNull(call.routes.value.pending)
        assertFalse(call.routes.value.failed)
        assertSame(phone, manager.communicationDevice)
        assertTrue(call.selectOutput(buds.id))
        audio.removeAvailableCommunicationDevice(buds, true)
        assertTrue(call.routes.value.failed)
        assertNull(call.routes.value.pending)
        assertSame(phone, manager.communicationDevice)
        audio.callOnCommunicationDeviceChangedListeners(phone)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(call.selectOutput(speaker.id))
        call.close()
        advance(30_000)
        assertEquals(CallRoutes(), call.routes.value)
    }

    @Test fun followSystemRouteAndOnlyTreatProximityBlankingAsActive() {
        val power = app.getSystemService(PowerManager::class.java)
        val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        shadowOf(power).setIsWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, true)
        val audio = shadowOf(manager)
        audio.setAvailableCommunicationDevices(listOf(phone, speaker, wired))
        manager.setCommunicationDevice(phone)
        val call = start()
        val lock = ShadowPowerManager.getLatestWakeLock()
        assertTrue(lock.isHeld)
        assertFalse(call.proximityActive)
        shadowOf(display).setState(Display.STATE_OFF)
        assertTrue(call.proximityActive)
        shadowOf(power).turnScreenOn(false)
        assertFalse(call.proximityActive)
        shadowOf(power).turnScreenOn(true)
        for (device in listOf(speaker, wired, phone)) {
            manager.setCommunicationDevice(device)
            audio.callOnCommunicationDeviceChangedListeners(device)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(device.id, call.routes.value.active?.id)
            assertEquals(device == phone, lock.isHeld)
        }
        audio.callOnCommunicationDeviceChangedListeners(phone)
        call.close()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(lock.isHeld)
        assertEquals(CallRoutes(), call.routes.value)
        assertFalse(call.selectOutput(speaker.id))
    }

    @Suppress("DEPRECATION")
    @Config(sdk = [28])
    @Test fun legacyRoutesFollowPlaybackAndHideUnsupportedOutputs() {
        val mediaOnly = device(4, TYPE_BLUETOOTH_A2DP)
        val headset = device(5, TYPE_BLUETOOTH_SCO)
        val audio = shadowOf(manager)
        audio.setOutputDevices(listOf(phone, speaker, mediaOnly, headset))
        track.route(phone)
        val call = start()
        assertEquals(listOf(OutputKind.Phone, OutputKind.Speaker), call.routes.value.outputs.map { it.kind })
        assertTrue(call.selectOutput(speaker.id))
        assertTrue(manager.isSpeakerphoneOn)
        assertEquals(phone.id, call.routes.value.active?.id)
        track.route(speaker)
        assertEquals(speaker.id, call.routes.value.active?.id)
        audio.setIsBluetoothScoAvailableOffCall(true)
        audio.addOutputDevice(wired, true)
        assertEquals(listOf(OutputKind.Speaker, OutputKind.Wired, OutputKind.Bluetooth),
            call.routes.value.outputs.map { it.kind })
        assertFalse(call.selectOutput(phone.id))
        assertTrue(call.selectOutput(wired.id))
        assertFalse(manager.isSpeakerphoneOn)
        track.route(wired)
        assertEquals(wired.id, call.routes.value.active?.id)
        audio.removeOutputDevice(wired, true)
        assertTrue(call.routes.value.outputs.any { it.id == phone.id })
        track.route(phone)
        assertTrue(call.selectOutput(speaker.id))
        advance(4_999)
        assertEquals(speaker.id, call.routes.value.pending)
        advance(1)
        assertFalse(manager.isSpeakerphoneOn)
        assertTrue(call.routes.value.failed)
        assertNull(call.routes.value.pending)
        call.close()
        assertNull(track.listener)
    }

    private class Playback : AudioRouting {
        var listener: AudioRouting.OnRoutingChangedListener? = null
        private var device: AudioDeviceInfo? = null
        fun route(output: AudioDeviceInfo) {
            device = output
            listener?.onRoutingChanged(this)
        }
        override fun getRoutedDevice() = device
        override fun getPreferredDevice(): AudioDeviceInfo? = null
        override fun setPreferredDevice(deviceInfo: AudioDeviceInfo?) = false
        override fun addOnRoutingChangedListener(listener: AudioRouting.OnRoutingChangedListener, handler: Handler) {
            this.listener = listener
        }
        override fun removeOnRoutingChangedListener(listener: AudioRouting.OnRoutingChangedListener) {
            this.listener = null
        }
    }
}
