package app.dotshermes.ui.chat

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.dotshermes.ui.DotAppearance
import app.dotshermes.ui.displayName
import app.dotshermes.ui.dot.ClayDot
import app.dotshermes.ui.dot.DotMood

/** Mascotte et nom de qui parle, au-dessus de sa bulle dans un salon de groupe. */
@Composable
fun SpeakerHeader(look: DotAppearance, modifier: Modifier = Modifier) {
    Row(modifier.padding(start = 2.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        ClayDot(look.palette, Modifier.size(30.dp), mood = DotMood.Idle,
            accessory = look.accessory, species = look.species, showShadow = false)
        Spacer(Modifier.width(6.dp))
        Text(look.displayName, style = MaterialTheme.typography.labelMedium, color = look.palette.deep, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
