package app.dotshermes.ui.dots

import app.dotshermes.data.model.SubDot
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.dot.DotAccessory
import app.dotshermes.ui.dot.DotSpecies
import app.dotshermes.ui.theme.DotPalettes

/** Apparence d'un sous-dot (gardée côté gateway) traduite pour la mascotte et le thème. */
fun SubDot.appearance(theme: DotAppearance): DotAppearance = DotAppearance(
    name = name,
    palette = DotPalettes.fromId(palette),
    accessory = DotAccessory.entries.firstOrNull { it.name == accessory } ?: DotAccessory.WingedCap,
    species = DotSpecies.entries.firstOrNull { it.name == species } ?: DotSpecies.Nuage,
    theme = theme.theme,
    doodles = theme.doodles,
)
