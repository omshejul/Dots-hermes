package app.dotshermes.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import androidx.annotation.StringRes
import app.dotshermes.R
import app.dotshermes.launcherShades

/**
 * Chaque dot a une seule couleur saturée qui teinte toute l'interface :
 * [base] pour le personnage et les bulles de l'utilisateur, [deep] pour l'ombre de la pâte,
 * [light] pour le fond pastel, [onBase] pour le texte posé sur [base].
 */
@Immutable
data class DotPalette(
    val id: String,
    @StringRes val name: Int,
    val base: Color,
    val deep: Color,
    val light: Color,
    val onBase: Color,
) {
    val custom get() = id.startsWith('#')
}

enum class DoodleDensity(@param:StringRes val label: Int, val spacing: Float) {
    Light(R.string.doodles_light, 1f),
    Medium(R.string.doodles_medium, .81f),
    Dense(R.string.doodles_dense, .66f),
}

internal fun Color.onAccent(): Color =
    if (ColorUtils.calculateContrast(android.graphics.Color.WHITE, toArgb()) >= 4.5) Color.White else Color.Black

// Keep links and controls readable, even for a white accent in light mode or black in dark mode.
internal fun Color.readableAccent(
    dark: Boolean,
    surface: Int = if (dark) 0xFF26262B.toInt() else 0xFFF2F2F6.toInt(),
): Color {
    val ink = if (dark) android.graphics.Color.WHITE else android.graphics.Color.BLACK
    for (step in 0..20) {
        val tint = ColorUtils.blendARGB(toArgb(), ink, step / 20f)
        if (ColorUtils.calculateContrast(tint, surface) >= 4.5) return Color(tint)
    }
    return Color(ink)
}

internal fun Color.hex() = "#" + (toArgb() and 0xFFFFFF).toString(16).padStart(6, '0').uppercase()

object DotPalettes {
    val Tangerine = DotPalette("tangerine", R.string.color_tangerine, Color(0xFFFF8A3D), Color(0xFFE5611C), Color(0xFFFFEDE0), Color.White)
    val Bubblegum = DotPalette("bubblegum", R.string.color_bubblegum, Color(0xFFC42B70), Color(0xFFA61E5C), Color(0xFFFFE6F0), Color.White)
    val Sky = DotPalette("sky", R.string.color_sky, Color(0xFF2F8CFF), Color(0xFF1764D6), Color(0xFFE3EEFF), Color.White)
    val Lime = DotPalette("lime", R.string.color_lime, Color(0xFF9AD83A), Color(0xFF6AAE18), Color(0xFFEFF8DE), Color(0xFF1F3300))
    val Sun = DotPalette("sun", R.string.color_sun, Color(0xFFFFC531), Color(0xFFE29E00), Color(0xFFFFF5D9), Color(0xFF3B2800))
    val Grape = DotPalette("grape", R.string.color_grape, Color(0xFF8E6BFF), Color(0xFF6844E8), Color(0xFFEEE8FF), Color.White)

    val all = listOf(Tangerine, Bubblegum, Sky, Lime, Sun, Grape)
    private val rgb = Regex("#[0-9A-Fa-f]{6}")

    fun fromId(id: String?): DotPalette =
        all.firstOrNull { it.id == id } ?: id?.let(::custom) ?: Sky

    fun custom(hex: String): DotPalette? {
        if (!rgb.matches(hex)) return null
        val base = Color(0xFF000000.toInt() or hex.drop(1).toInt(16))
        val pastel = Color(ColorUtils.blendARGB(base.toArgb(), android.graphics.Color.WHITE, .84f))
        return DotPalette(base.hex(), R.string.color_custom, base, base.readableAccent(false), pastel, base.onAccent())
    }

    // Only Android's packaged launcher and startup resources need quantization.
    private val iconSamples by lazy {
        (all.map { it.id to it.base } + launcherShades.keys.map { it to Color(android.graphics.Color.parseColor(it)) })
            .map { (id, color) -> id to color.convert(ColorSpaces.Oklab) }
    }

    fun iconFor(id: String): DotPalette {
        val palette = fromId(id)
        if (!palette.custom) return palette
        val target = palette.base.convert(ColorSpaces.Oklab)
        val closest = iconSamples.minBy { (_, swatch) ->
            val l = swatch.red - target.red
            val a = swatch.green - target.green
            val b = swatch.blue - target.blue
            l * l + a * a + b * b
        }
        return fromId(closest.first)
    }
}

/**
 * Neutres inspirés des couleurs système iOS, en clair et en sombre. [dark] est un état Compose :
 * le basculer recompose tout ce qui lit ces couleurs, sans les passer de composable en composable.
 */
object Ink {
    var dark by mutableStateOf(false)

    val Primary get() = primary(dark)
    fun primary(dark: Boolean) = if (dark) Color(0xFFF2F2F7) else Color(0xFF111114)
    val Secondary get() = if (dark) Color(0xFF98989F) else Color(0xFF8A8A8F)
    val Tertiary get() = if (dark) Color(0xFF55555B) else Color(0xFFC7C7CC)
    val Separator get() = if (dark) Color(0xFF2E2E33) else Color(0xFFE6E6EB)
    val Fill get() = if (dark) Color(0xFF26262B) else Color(0xFFF2F2F6)
    val AgentBubble get() = agentBubble(dark)
    fun agentBubble(dark: Boolean) = if (dark) Color(0xFF26262B) else Color(0xFFF0F0F4)
    val Grouped get() = if (dark) Color(0xFF0B0B0D) else Color(0xFFF5F5F8)

    /** Fond de l'écran. */
    val Surface get() = if (dark) Color(0xFF0E0E11) else Color.White

    /** Ce qui se pose dessus : cartes, pastilles, barres flottantes. */
    val Raised get() = raised(dark)
    fun raised(dark: Boolean) = if (dark) Color(0xFF1C1C20) else Color.White

    val Success get() = success(dark)
    val Warning get() = warning(dark)
    val Danger get() = danger(dark)
    fun success(dark: Boolean) = if (dark) Color(0xFF3DD26A) else Color(0xFF30C15A)
    fun warning(dark: Boolean) = if (dark) Color(0xFFFFA62B) else Color(0xFFE08A00)
    fun danger(dark: Boolean) = if (dark) Color(0xFFFF5A50) else Color(0xFFFF3B30)
}

/** Préférence d'affichage, réglée dans la fiche du dot. */
enum class ThemeMode(@StringRes val label: Int) { System(R.string.theme_auto), Light(R.string.theme_light), Dark(R.string.theme_dark) }
