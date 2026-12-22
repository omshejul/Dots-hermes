package app.dotshermes.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback

// Compose 1.7 exposes Android's light selection tick as TextHandleMove.
// The platform handles device support and the user's touch feedback settings.
@Composable
internal fun rememberChatTick(): () -> Unit {
    val haptics = LocalHapticFeedback.current
    return { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
}
