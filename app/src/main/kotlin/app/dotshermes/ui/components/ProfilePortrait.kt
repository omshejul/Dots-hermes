package app.dotshermes.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.dot.ClayDot
import app.dotshermes.ui.dot.DotSpecies
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.LocalDotPalette

@Composable
fun ProfilePortrait(name: String, look: DotAppearance, size: Dp, modifier: Modifier = Modifier, status: String? = null) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        val portrait = Modifier.size(size)
        ClayDot(look.palette, if (look.species == DotSpecies.Menaka) portrait
            else portrait.clip(CircleShape).background(Color(0xFFF9E4CF)),
            accessory = look.accessory, species = look.species)
        Spacer(Modifier.height(5.dp))
        Text(name, style = MaterialTheme.typography.titleMedium, color = Ink.Primary,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (status != null) {
            Text(status, style = MaterialTheme.typography.labelMedium, color = LocalDotPalette.current.deep)
        }
    }
}
