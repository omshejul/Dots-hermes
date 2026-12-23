package app.dotshermes.ui.chat

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.Sensor
import android.hardware.SensorManager
import android.view.Surface
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import app.dotshermes.AppContainer
import app.dotshermes.data.model.*
import app.dotshermes.ui.*
import app.dotshermes.ui.theme.DoodleDensity
import app.dotshermes.ui.theme.DotsTheme
import app.dotshermes.ui.theme.Ink
import app.dotshermes.voice.Playback
import java.io.File
import java.time.Instant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSensorManager

class DoodleGestureTest {
    @Test fun tiltIgnoresNoiseAndTracksTheScreenAxes() {
        for (rotation in 0..3) {
            val gesture = DoodleGesture()
            gesture.sample(0, 0f, 0f, 1f, rotation)
            repeat(30) { gesture.sample(it * 40L, .01f, 0f, 1f, rotation) }
            assertEquals(Offset.Zero, gesture.tilt)
            repeat(30) { assertFalse(gesture.sample(1300L + it * 40L, .8f, 0f, .6f, rotation)) }
            val axis = when (rotation) {
                Surface.ROTATION_90 -> gesture.tilt.y
                Surface.ROTATION_180 -> gesture.tilt.x
                Surface.ROTATION_270 -> -gesture.tilt.y
                else -> -gesture.tilt.x
            }
            assertTrue(axis in 6.9f..7.3f)
        }
    }

    @Test fun onlyRepeatedOpposingStrokesReleaseTheDoodles() {
        val gesture = DoodleGesture()
        fun pulse(ms: Long, x: Float) = gesture.sample(ms, x, 0f, 1f, Surface.ROTATION_0)
        assertFalse(pulse(0, 0f))
        repeat(24) { assertFalse(pulse(it * 200L, if (it % 2 == 0) .55f else -.55f)) }
        assertFalse(pulse(5000, 2f))
        assertFalse(pulse(5040, -2f)) // short impact
        assertFalse(pulse(5080, 2f))
        assertFalse(pulse(5200, 2f))
        assertFalse(pulse(5700, -2f)) // too late
        assertFalse(pulse(5820, 2f))
        assertTrue(pulse(5940, -2f))
        assertFalse(pulse(6060, 2f))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class DoodleMotionTest {
    private var speed by mutableFloatStateOf(1f)
    @get:Rule val ui = createComposeRule(effectContext = object : MotionDurationScale {
        override val scaleFactor get() = speed
    })
    private val app get() = RuntimeEnvironment.getApplication()
    private val sensors get() = shadowOf(app.getSystemService(SensorManager::class.java))
    private val sensor = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)

    @Test fun missingSensorAndReducedMotionLeaveTheWallpaperStill() {
        var motion: DoodleMotion? = null
        ui.setContent { motion = rememberDoodleMotion() }
        ui.runOnIdle {
            assertNull(motion)
            sensors.addSensor(sensor)
            speed = 0f
        }
        ui.runOnIdle {
            assertNull(motion)
            assertTrue(sensors.listeners.isEmpty())
            speed = 1f
        }
        ui.runOnIdle {
            assertNotNull(motion)
            assertEquals(1, sensors.listeners.size)
            speed = 0f
        }
        ui.runOnIdle { assertTrue(sensors.listeners.isEmpty()) }
    }

    @Test fun visibleChatTiltsFallsAndReturnsToItsExactPattern() = render(dark = false)

    @Test
    @Config(qualifiers = "w390dp-h820dp-xhdpi")
    fun sparseDarkWallpaperMovesAtHigherDensity() = render(dark = true)

    private fun render(dark: Boolean) {
        AppContainer.init(app)
        sensors.addSensor(sensor)
        val now = Instant.parse("2026-11-03T03:40:45Z")
        val messages = listOf(
            ChatMessage("1", Sender.User, MessageContent.Text("When does the train leave?"), now),
            ChatMessage("2", Sender.Agent, MessageContent.Text("At 6:15. You have time for chai."), now),
        )
        val state = ChatUiState(rows = buildChatRows(messages, AgentActivity.Idle, zenMode = true), messageCount = 2)
        var uncovered by mutableStateOf(false)
        lateinit var view: View
        val prefix = if (dark) "gravity-dark" else "gravity"
        val look = DotAppearance(doodles = if (dark) DoodleDensity.Light else DoodleDensity.Dense)
        ui.setContent {
            view = LocalView.current
            DotsTheme(look.palette, dark) {
                ChatScreen(state, ConnectionState.Connected("test", 31), look, {}, {_,_->}, {_,_->}, {_,_->}, {},
                    VoiceControls(mutableStateOf(null), Playback(), {true}, {}, {}, {}, {_,_->}),
                    canRead = !dark, chatUncovered = uncovered)
            }
        }
        ui.runOnIdle {
            assertTrue(sensors.listeners.isEmpty())
            uncovered = true
        }
        ui.waitForIdle()
        assertTrue(sensors.hasListener(sensors.listeners.single(), sensor))
        fun sample(ms: Long, x: Float, z: Float) {
            val event = ShadowSensorManager.createSensorEvent(3, Sensor.TYPE_ACCELEROMETER)
            event.timestamp = ms * 1_000_000
            event.values[0] = x * SensorManager.GRAVITY_EARTH
            event.values[2] = z * SensorManager.GRAVITY_EARTH
            sensors.sendSensorEventToListeners(event, sensor)
        }
        fun frame(name: String, after: Long): Bitmap {
            ui.mainClock.advanceTimeBy(after)
            val image = ui.runOnIdle {
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            }
            File("build/zen-previews").apply { mkdirs() }.resolve("$prefix-$name.png").outputStream().use {
                image.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            // Compare only the wallpaper between the animated portrait and the conversation.
            return Bitmap.createBitmap(image, 0, image.height / 5, image.width, image.height / 3)
        }
        val home = frame("home", 600)
        ui.runOnIdle {
            sample(0, 0f, 1f)
            repeat(20) { sample(40L + it * 40L, .6f, .8f) }
        }
        ui.waitForIdle()
        val tilted = frame("tilt", 600)
        ui.mainClock.autoAdvance = false
        fun shake(ms: Long) = ui.runOnIdle {
            sample(ms, 2.6f, .8f)
            sample(ms + 120, -1.4f, .8f)
            sample(ms + 240, 2.6f, .8f)
        }
        shake(1000)
        val falling = frame("fall", 400)
        shake(1500) // A second gesture during the fall must not restart it.
        val pile = frame("pile", 750)
        val rising = frame("rise", 1700)
        val restored = frame("restored", 1500)
        assertFalse("tilt", home.sameAs(tilted))
        assertFalse("fall", falling.sameAs(tilted))
        val blank = Bitmap.createBitmap(pile.width, pile.height, Bitmap.Config.ARGB_8888)
        blank.eraseColor(Ink.Surface.toArgb())
        assertTrue("clear above the pile", pile.sameAs(blank))
        assertFalse(rising.sameAs(pile))
        assertTrue("restored", tilted.sameAs(restored))
        shake(6000)
        ui.mainClock.advanceTimeBy(400)
        ui.runOnIdle { uncovered = false }
        ui.mainClock.autoAdvance = true
        ui.runOnIdle { assertTrue(sensors.listeners.isEmpty()) }
        assertTrue("covered", home.sameAs(frame("covered", 400)))
    }
}
