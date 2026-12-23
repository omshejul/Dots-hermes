package app.dotshermes.ui.dot

import androidx.compose.runtime.*
import androidx.compose.ui.MotionDurationScale
import kotlinx.coroutines.delay
import kotlin.math.sin
import kotlin.random.Random

// Travel is in the original 1254 px illustration's coordinates. Rotations are degrees.
internal data class PaperPose(
    val gazeX: Float = 0f, val gazeY: Float = 0f,
    val leftBrow: Float = 0f, val rightBrow: Float = 0f,
    val tilt: Float = 0f, val drop: Float = 0f, val smile: Float = 0f,
    val blink: Float = 0f, val swing: Float = 0f,
    val arch: Float = 0f, val wide: Float = 0f,
    val purse: Float = 0f, val frown: Float = 0f, val jaw: Float = 0f,
    val flush: Float = 0f, val wink: Float = 0f,
) {
    companion object {
        val Rest = PaperPose()
        fun forMood(mood: DotMood) = when (mood) {
            DotMood.Thinking -> PaperPose(-32f, -11f, 19f, -2f, -3f, -6f, purse = .11f)
            DotMood.Listening -> PaperPose(-10f, 1f, 7f, 16f, 3.6f, 3f, .16f)
            DotMood.Keyboard -> PaperPose(-15f, 31f, -5f, -5f, 1.2f, 22f, wide = -.14f)
            DotMood.Talking -> PaperPose(3f, 6f, 10f, 5f, -1.4f, 1f, .21f)
            DotMood.Loved -> PaperPose(7f, 14f, 13f, 15f, 3.8f, 12f, .72f, wide = -.42f, flush = .49f)
            DotMood.Happy -> PaperPose(-6f, -3f, 14f, 13f, 2.5f, -9f, .71f, wide = -.25f)
            DotMood.Sleeping -> PaperPose(tilt = 4f, drop = 20f, blink = 1f)
            DotMood.Warm -> PaperPose(-6f, 2f, 8f, 8f, 1.8f, -4f, .47f, wide = -.26f)
            DotMood.Curious -> PaperPose(9f, -6f, -2f, 23f, 4f, -5f, .07f, wide = .23f, purse = .22f)
            DotMood.Playful -> PaperPose(-17f, -7f, 23f, -4f, -4f, -9f, .62f, wide = -.21f)
            DotMood.Delighted -> PaperPose(-3f, 0f, 18f, 23f, 2f, -19f, .87f, wide = -.31f, jaw = .35f)
            DotMood.Surprised -> PaperPose(-7f, 0f, 24f, 23f, -1.6f, -13f, wide = .47f, purse = .49f, jaw = .37f)
            DotMood.Concerned -> PaperPose(-16f, 5f, -4f, 7f, -2f, 3f, arch = 8f, wide = -.16f, frown = .60f)
            DotMood.Sympathetic -> PaperPose(-8f, 7f, 8f, 7f, 3.6f, 12f, arch = 10f, wide = -.38f, frown = .68f)
            DotMood.Proud -> PaperPose(5f, -2f, 16f, 9f, -1.5f, -13f, .51f, wide = -.32f)
            DotMood.Relieved -> PaperPose(0f, 8f, 5f, 7f, 1.4f, 13f, .19f, .96f)
            DotMood.Focused -> PaperPose(-19f, 13f, -4f, -4f, -1.5f, 6f, arch = -6f, wide = -.39f, frown = .36f)
            DotMood.Amused -> PaperPose(5f, -2f, 14f, 12f, -3.1f, -14f, .89f, .84f, jaw = .46f)
            DotMood.Shy -> PaperPose(9f, 23f, 3f, 7f, 4f, 19f, .40f, wide = -.22f, flush = .63f)
            DotMood.Idle, DotMood.Quiet -> Rest
        }
    }
}

// Eyes lead the head. The hinged bell trails the tilt and overshoots only once.
internal fun poseAt(from: PaperPose, to: PaperPose, ms: Float): PaperPose {
    if (ms <= 0f) return from
    if (ms >= 720f) return to
    fun ease(start: Int, end: Int): Float {
        val t = ((ms - start) / (end - start)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }
    fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
    val gaze = ease(0, 112)
    val brow = ease(35, 264)
    val head = ease(84, 398)
    val pendulum = ease(90, 720)
    val swing = -sin(2f * Math.PI * pendulum).toFloat() * (1 - pendulum)
    return PaperPose(
        mix(from.gazeX, to.gazeX, gaze), mix(from.gazeY, to.gazeY, gaze),
        mix(from.leftBrow, to.leftBrow, brow), mix(from.rightBrow, to.rightBrow, brow),
        mix(from.tilt, to.tilt, head), mix(from.drop, to.drop, head),
        mix(from.smile, to.smile, ease(64, 360)), mix(from.blink, to.blink, ease(44, 247)),
        from.swing * (1 - head) + (to.tilt - from.tilt).coerceIn(-6f, 6f) * 3.2f * swing,
        mix(from.arch, to.arch, brow), mix(from.wide, to.wide, ease(70, 250)),
        mix(from.purse, to.purse, ease(84, 357)), mix(from.frown, to.frown, ease(50, 360)),
        mix(from.jaw, to.jaw, ease(97, 360)), mix(from.flush, to.flush, ease(122, 504)),
        mix(from.wink, to.wink, ease(44, 247)),
    )
}

private const val BlinkDuration = 305f

// Close quickly, hold both lids together for a few frames, then open more gently.
internal fun blinkAt(ms: Float): Float = when {
    ms <= 0f || ms >= BlinkDuration -> 0f
    ms < 85f -> smooth(ms / 85f)
    ms < 165f -> 1f
    else -> smooth((BlinkDuration - ms) / 140f)
}

private fun smooth(t: Float) = t * t * (3f - 2f * t)

// Ease from the first response to an expression she can hold while the message is read.
internal fun PaperPose.settle(mood: DotMood): PaperPose = when (mood) {
    DotMood.Proud -> copy(drop = -5f, tilt = .5f, smile = .42f, wide = -.12f)
    DotMood.Happy, DotMood.Loved, DotMood.Delighted, DotMood.Amused ->
        copy(gazeX = -4f, gazeY = 1f, blink = 0f, smile = .49f, tilt = 1f, drop = 0f, jaw = 0f, wide = -.16f)
    DotMood.Playful -> copy(tilt = -2f, smile = .41f)
    DotMood.Surprised -> copy(wide = .19f, purse = .15f, jaw = .09f, leftBrow = 11f, drop = -4f)
    DotMood.Relieved -> copy(blink = 0f, smile = .35f, wide = -.24f, drop = 3f)
    DotMood.Shy -> copy(gazeX = -8f, gazeY = 3f, tilt = 2f, flush = .35f, drop = 5f)
    else -> this
}

internal enum class QuietMoment {
    LookAside, Reflect, Exhale;

    fun frame(ms: Float): PaperPose {
        if (ms <= 0f || ms >= 3_400f) return PaperPose.Rest
        val held = when (this) {
            LookAside -> PaperPose(-32f, 5f, 5f, 1f, -1.9f, 4f)
            Reflect -> PaperPose(12f, -12f, 2f, 12f, 1.7f, -8f, purse = .08f)
            Exhale -> PaperPose(0f, 12f, -1f, -1f, 1f, 12f, wide = -.18f, purse = .11f)
        }
        // A short look, a pause, then she meets your eye again.
        val back = PaperPose(gazeX = -4f, smile = if (this == Exhale) .16f else .08f)
        val pose = when {
            ms < 920 -> poseAt(PaperPose.Rest, held, ms * 720f / 920f)
            ms < 1_790 -> held
            ms < 2_600 -> poseAt(held, back, (ms - 1_790) * 720f / 810f)
            else -> poseAt(back, PaperPose.Rest, (ms - 2_600) * .9f)
        }
        val breath = sin((ms / 3_400 * Math.PI)).toFloat()
        return pose.copy(drop = pose.drop - 9f * breath * breath)
    }
}

// The frame clock only runs during a gesture. A changed turn starts at the current pose.
@Composable
internal fun rememberPaperPose(mood: DotMood): State<PaperPose> {
    val pose = remember { mutableStateOf(PaperPose.Rest) }
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    var lastMoment by remember { mutableStateOf<QuietMoment?>(null) }
    suspend fun frames(duration: Float, draw: (Float) -> Unit) {
        val start = withFrameNanos { it }
        var ms = 0f
        while (ms < duration) {
            ms = withFrameNanos { (it - start) / (1_000_000f * scale) }
            draw(ms.coerceAtMost(duration))
        }
    }

    // A new message or keystroke can interrupt a turn, but never restart the blink timer.
    val lids = remember { mutableFloatStateOf(0f) }
    val sleeping = mood == DotMood.Sleeping
    LaunchedEffect(sleeping, scale) {
        lids.floatValue = 0f
        if (sleeping || scale <= 0f) return@LaunchedEffect
        delay(Random.nextLong(1_250, 1_850))
        while (true) {
            frames(BlinkDuration) { lids.floatValue = blinkAt(it) }
            delay(Random.nextLong(2_350, 4_350))
        }
    }
    LaunchedEffect(mood, scale) {
        if (scale <= 0f) {
            pose.value = PaperPose.Rest
            return@LaunchedEffect
        }
        suspend fun play(duration: Float, frame: (Float) -> PaperPose) {
            frames(duration) { pose.value = frame(it) }
        }
        val target = PaperPose.forMood(mood)
        val from = pose.value
        suspend fun turn(to: PaperPose, duration: Float = 720f) {
            val current = pose.value
            if (current != to) play(duration) { poseAt(current, to, it * 720f / duration) }
        }
        // Avoid flicker on instantly answered requests.
        if (mood == DotMood.Thinking && from == PaperPose.Rest) delay(160)
        turn(target, when (mood) {
            DotMood.Surprised, DotMood.Amused -> 465f
            DotMood.Proud, DotMood.Playful, DotMood.Delighted -> 545f
            else -> 720f
        })
        if (mood == DotMood.Sleeping) return@LaunchedEffect
        when (mood) {
            DotMood.Proud -> turn(target.copy(drop = 17f, blink = .42f, tilt = .5f), 365f)
            DotMood.Amused -> turn(target.copy(drop = 8f, jaw = .17f, tilt = -1.5f, blink = .23f), 370f)
            else -> Unit
        }
        turn(target.settle(mood))
        val held = pose.value
        var beats = Random.nextInt(4, 6)
        while (true) {
            delay(Random.nextLong(2_350, 4_350))
            if (mood == DotMood.Idle && --beats == 0) {
                val moment = QuietMoment.entries.filterNot { it == lastMoment }.random()
                lastMoment = moment
                play(3_400f, moment::frame)
                beats = Random.nextInt(4, 8)
                continue
            }
            if (mood == DotMood.Keyboard) {
                val scan = held.copy(gazeX = 6f, tilt = -1f)
                play(720f) { poseAt(held, scan, it) }
                play(720f) { poseAt(scan, held, it) }
            } else if (mood == DotMood.Listening) {
                turn(held.copy(drop = 18f, tilt = 2f), 415f)
                turn(held, 530f)
            } else if ((mood == DotMood.Idle || mood == DotMood.Thinking) && Random.nextInt(4) == 0) {
                val glance = held.glance(Random.Default)
                play(720f) { poseAt(held, glance, it) }
                delay(Random.nextLong(450, 1_100))
                play(720f) { poseAt(glance, held, it) }
            }
        }
    }
    return remember {
        derivedStateOf {
            val base = pose.value
            val blink = lids.floatValue
            if (blink == 0f) base else base.copy(blink = base.blink + (1f - base.blink) * blink)
        }
    }
}

internal fun PaperPose.glance(random: Random): PaperPose {
    val x = if (random.nextBoolean()) random.nextInt(-36, -17) else random.nextInt(8, 20)
    return copy(gazeX = x.toFloat(), gazeY = random.nextInt(-12, 16).toFloat(),
        tilt = if (x < 0) -1.5f else 1.5f, leftBrow = if (x < 0) 10f else 0f, rightBrow = if (x > 0) 12f else 0f)
}
