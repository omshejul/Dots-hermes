package app.dotshermes.ui.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import dev.snipme.highlights.Highlights
import dev.snipme.highlights.model.ColorHighlight
import dev.snipme.highlights.model.SyntaxLanguage
import dev.snipme.highlights.model.SyntaxTheme

private val darkCode = SyntaxTheme.basic("dark", 0xf2f2f7, 0x89dbaf, 0x9fcaff, 0xffbf88, 0xb8b8c0)
private val lightCode = SyntaxTheme.basic("light", 0x111114, 0x11623c, 0x144da0, 0x903618, 0x545460)

internal fun highlightCode(block: MdBlock.Code, dark: Boolean): AnnotatedString {
    val language = when (val name = block.language.lowercase()) {
        "kt", "kts" -> SyntaxLanguage.KOTLIN
        "js", "jsx", "json" -> SyntaxLanguage.JAVASCRIPT
        "ts", "tsx" -> SyntaxLanguage.TYPESCRIPT
        "py" -> SyntaxLanguage.PYTHON
        "sh", "bash", "zsh" -> SyntaxLanguage.SHELL
        "rs" -> SyntaxLanguage.RUST
        "rb" -> SyntaxLanguage.RUBY
        "c++" -> SyntaxLanguage.CPP
        "c#", "cs" -> SyntaxLanguage.CSHARP
        else -> SyntaxLanguage.getByName(name) ?: return AnnotatedString(block.code)
    }
    val theme = if (dark) darkCode else lightCode
    return try {
        val highlights = Highlights.Builder(block.code, language, theme).build().getHighlights()
        buildAnnotatedString {
            append(block.code)
            for (highlight in highlights) {
                if (highlight !is ColorHighlight || highlight.rgb == theme.code) continue
                val (start, end) = highlight.location
                if (start in 0 until end && end <= length)
                    addStyle(SpanStyle(color = Color(highlight.rgb or 0xff000000.toInt())), start, end)
            }
        }
    } catch (_: Exception) {
        AnnotatedString(block.code)
    }
}
