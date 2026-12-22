package app.dotshermes.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.core.view.HapticFeedbackConstantsCompat
import androidx.core.view.ViewCompat

// Compose 1.7 exposes Android's light selection tick as TextHandleMove.
// The platform handles device support and the user's touch feedback settings.
@Composable
internal fun rememberChatTick(): () -> Unit {
    val haptics = LocalHapticFeedback.current
    return { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
}

// Use the system confirmation pattern (with AndroidX's fallback on older phones).
// Keep this separate from short taps so typing and successful completion feel different.
@Composable
internal fun rememberChatConfirm(): () -> Unit {
    val view = LocalView.current
    return { ViewCompat.performHapticFeedback(view, HapticFeedbackConstantsCompat.CONFIRM) }
}
