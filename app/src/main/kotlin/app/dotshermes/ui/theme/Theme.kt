package app.dotshermes.ui.theme

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import app.dotshermes.ui.dot.HairStyle
import app.dotshermes.ui.dot.LocalHairStyle
import app.dotshermes.ui.rememberToday

/** Palette du dot courant, déjà animée : changer de couleur fait glisser toute l'interface. */
val LocalDotPalette = compositionLocalOf { DotPalettes.Tangerine }

@Composable
fun DotsTheme(palette: DotPalette, dark: Boolean = false, content: @Composable () -> Unit) {
    // Avant le contenu : chaque couleur Ink lue pendant cette composition est déjà la bonne.
    Ink.dark = dark
    val spec = tween<Color>(durationMillis = 450)
    val base by animateColorAsState(palette.base, spec, label = "base")
    // En sombre, le pastel devient une teinte profonde de la couleur, et l'accent s'éclaircit pour rester lisible.
    val custom = palette.custom
    val accent = remember(palette, dark) {
        when {
            !dark -> palette.deep
            custom -> palette.base.readableAccent(true)
            else -> lerp(palette.base, Color.White, 0.3f)
        }
    }
    val deep by animateColorAsState(accent, spec, label = "deep")
    val light by animateColorAsState(if (dark) lerp(Color(0xFF1C1C20), palette.base, 0.26f) else palette.light, spec, label = "light")
    val onBase = if (base == palette.base) palette.onBase else base.onAccent()
    val animated = palette.copy(base = base, deep = deep, light = light, onBase = onBase)

    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = if (custom) deep else base,
        onPrimary = if (custom) deep.onAccent() else onBase,
        primaryContainer = light,
        secondary = deep,
        background = Ink.Surface,
        onBackground = Ink.Primary,
        surface = Ink.Raised,
        onSurface = Ink.Primary,
        surfaceVariant = Ink.Fill,
        onSurfaceVariant = Ink.Secondary,
        outline = Ink.Separator,
        outlineVariant = Ink.Separator,
        surfaceContainerLow = Ink.Grouped,
    )

    val style = HairStyle.on(rememberToday(startHour = HairStyle.START_HOUR))
    CompositionLocalProvider(LocalDotPalette provides animated, LocalHairStyle provides style) {
        MaterialTheme(colorScheme = scheme, typography = DotsTypography, content = content)
    }
}
