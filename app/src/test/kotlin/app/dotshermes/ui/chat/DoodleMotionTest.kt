package app.dotshermes.ui.chat

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.Sensor
import android.hardware.SensorManager
import android.view.Surface
import android.view.View
import androidx.activity.BackEventCompat
import androidx.activity.addCallback
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.dotshermes.ui.dot.ClayDot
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

    @Test fun goodbyeTracksBackRewindsAndHandsCommitToTheSystem() {
        var exits = 0
        val back = OnBackPressedDispatcher { exits++ }
        var visible by mutableStateOf(true)
        lateinit var view: View
        ui.setContent {
            view = LocalView.current
            val hostLifecycle = LocalLifecycleOwner.current.lifecycle
            val owner = remember { object : OnBackPressedDispatcherOwner {
                override val lifecycle = hostLifecycle
                override val onBackPressedDispatcher = back
            } }
            CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides owner) {
                val look = DotAppearance()
                ClayDot(look.palette, Modifier.padding(20.dp).size(PortraitSize).then(rememberGoodbye(visible)),
                    species = look.species)
            }
        }
        fun event(p: Float) = BackEventCompat(0f, 0f, p, BackEventCompat.EDGE_LEFT)
        fun frame(name: String): Bitmap {
            ui.mainClock.advanceTimeBy(32)
            val image = ui.runOnIdle {
                Bitmap.createBitmap(104, 104, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            }
            File("build/zen-previews").apply { mkdirs() }.resolve("goodbye-$name.png").outputStream().use {
                image.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            return image
        }
        ui.waitForIdle()
        ui.mainClock.autoAdvance = false
        ui.runOnIdle {
            var closed = false
            val overlay = back.addCallback { closed = true }
            back.onBackPressed()
            assertTrue(closed)
            assertEquals(0, exits)
            overlay.remove()
        }
        val home = frame("home")
        ui.runOnIdle {
            back.dispatchOnBackStarted(event(0f))
            back.dispatchOnBackProgressed(event(.35f))
        }
        val early = frame("early")
        assertFalse(home.sameAs(early))
        ui.runOnIdle { back.dispatchOnBackProgressed(event(.9f)) }
        val late = frame("late")
        assertFalse(early.sameAs(late))
        ui.runOnIdle { back.dispatchOnBackCancelled() }
        val returning = frame("return")
        assertFalse(home.sameAs(returning))
        ui.mainClock.advanceTimeBy(220)
        assertTrue(home.sameAs(frame("restored")))
        ui.runOnIdle {
            assertEquals(0, exits)
            back.dispatchOnBackStarted(event(0f))
            back.dispatchOnBackProgressed(event(.7f))
            back.onBackPressed()
            assertEquals(1, exits)
        }
        assertTrue(home.sameAs(frame("commit")))
        ui.mainClock.autoAdvance = true
        val prefs = app.getSharedPreferences("optional_features", 0)
        ui.runOnIdle { prefs.edit().putBoolean("goodbye", false).apply() }
        ui.runOnIdle {
            assertFalse(back.hasEnabledCallbacks())
            prefs.edit().remove("goodbye").apply()
        }
        ui.runOnIdle { assertTrue(back.hasEnabledCallbacks()); speed = 0f }
        ui.runOnIdle { assertFalse(back.hasEnabledCallbacks()); speed = 1f; visible = false }
        ui.runOnIdle { assertFalse(back.hasEnabledCallbacks()) }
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
        val prefs = app.getSharedPreferences("optional_features", 0)
        ui.runOnIdle { prefs.edit().putBoolean("doodle_motion", false).apply() }
        ui.runOnIdle {
            assertTrue(sensors.listeners.isEmpty())
            prefs.edit().remove("doodle_motion").apply()
        }
        ui.runOnIdle { assertEquals(1, sensors.listeners.size) }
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
