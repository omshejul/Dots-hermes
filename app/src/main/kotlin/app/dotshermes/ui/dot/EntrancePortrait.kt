package app.dotshermes.ui.dot

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import app.dotshermes.ui.DotAppearance

@Composable
internal fun EntrancePortrait(look: DotAppearance, size: Dp, variant: Int, progress: State<Float>) {
    val pose = remember(variant, progress) { derivedStateOf { entrancePose(variant, progress.value) } }
    MenakaAvatar(look.palette, Modifier.size(size), entrance = pose)
}

private val warm = PaperPose.forMood(DotMood.Warm)
private val settingsRest = warm.copy(smile = .46f, tilt = 0f, drop = 1f)
private val peek = PaperPose.forMood(DotMood.Playful).copy(gazeX = -19f, gazeY = 4f, tilt = -5f, smile = .79f)
private val hello = PaperPose.forMood(DotMood.Delighted).copy(smile = .94f, jaw = .58f, tilt = 4.3f, flush = .6f)

private val greetings = listOf(
    PaperPose.forMood(DotMood.Happy).copy(tilt = 6f, smile = .88f, jaw = .22f),
    PaperPose.forMood(DotMood.Playful).copy(tilt = -6f, smile = .88f),
    PaperPose.forMood(DotMood.Sleeping),
    PaperPose.forMood(DotMood.Curious).copy(gazeY = -18f, wide = .5f),
    PaperPose.forMood(DotMood.Loved).copy(blink = .99f, smile = .92f, drop = 20f, tilt = 6f, flush = 1f),
    PaperPose.forMood(DotMood.Surprised).copy(wide = .82f, jaw = .65f, purse = .75f),
    PaperPose.forMood(DotMood.Relieved).copy(drop = 42f, smile = .46f, blink = 1f, tilt = 2f),
    PaperPose.forMood(DotMood.Delighted).copy(jaw = .76f, smile = 1f, tilt = -5f, drop = -31f),
)

internal fun entrancePose(variant: Int, progress: Float): PaperPose {
    val t = progress.coerceIn(0f, 1f) * if (variant == 8) 1650f else 1200f
    fun phase(a: PaperPose, b: PaperPose, start: Int, span: Int) = poseAt(a, b, (t - start) * 720f / span)

    if (variant == 8) return when {
        t < 395 -> phase(settingsRest, peek, 0, 395)
        t < 865 -> phase(peek, hello, 395, 470).copy(blink = blinkAt((t - 411) * 1.31f))
        else -> phase(hello, settingsRest, 865, 716)
    }

    val greeting = greetings.getOrNull(variant) ?: return PaperPose.Rest
    if (variant == 2) return phase(greeting, warm.copy(tilt = -3f), 120, 805)
    val target = if (variant == 3) greeting.copy(
        gazeX = -36f + 51f * (t / 570f).coerceAtMost(1f), tilt = -5f + t / 80f,
    ) else greeting
    val pose = when {
        t < 480 -> phase(PaperPose.Rest, target, 0, 470)
        t < 605 -> target
        else -> phase(target, warm, 605, 550)
    }
    return when (variant) {
        0 -> pose.copy(blink = blinkAt((t - 325) * 1.6f))
        1 -> pose.copy(wink = blinkAt((t - 176) * .75f))
        7 -> pose.copy(blink = blinkAt((t - 300) * 1.3f))
        else -> pose
    }
}
