package app.dotshermes.ui.chat

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.node.CustomNode
import org.commonmark.parser.beta.InlineContentParser
import org.commonmark.parser.beta.InlineContentParserFactory
import org.commonmark.parser.beta.ParsedInline
import org.commonmark.parser.beta.Scanner
import ru.noties.jlatexmath.JLatexMathAndroid
import ru.noties.jlatexmath.JLatexMathDrawable

internal class Equation(val source: String, val latex: String, val display: Boolean) : CustomNode()

internal object EquationParser : InlineContentParserFactory {
    override fun getTriggerCharacters() = setOf('$', '\\')
    override fun create() = InlineContentParser { state -> parse(state.scanner()) }

    private fun parse(scanner: Scanner): ParsedInline? {
        val start = scanner.position()
        val close = when {
            scanner.next("\\[") -> "\\]"
            scanner.next("\\(") -> "\\)"
            scanner.next("$$") -> "$$"
            scanner.next('$') -> "$"
            else -> return null
        }
        val display = close == "\\]" || close == "$$"
        if (!display && scanner.peek().isWhitespace()) return null
        val body = scanner.position()
        repeat(1024) {
            if (!scanner.hasNext() || (!display && scanner.peek() == '\n')) return null
            val end = scanner.position()
            if (scanner.next(close)) {
                val latex = scanner.getSource(body, end).content
                if (latex.isBlank() || (close == "$" && (latex.last().isWhitespace() || scanner.peek().isDigit()))) return null
                val equation = Equation(scanner.getSource(start, scanner.position()).content, latex.trim(), display)
                return ParsedInline.of(equation, scanner.position())
            }
            if (scanner.next('\\') && !scanner.hasNext()) return null
            scanner.next()
        }
        return null
    }
}

// Only typesetting commands. Do not allow macros, file access, external resources, or arbitrary dimensions.
private val mathCommands = """
    frac dfrac tfrac sqrt binom sum prod int iint iiint oint lim inf sup min max log ln exp sin cos tan cot
    sec csc arcsin arccos arctan sinh cosh tanh det gcd mod bmod pmod arg operatorname text mathrm mathit
    mathbf mathbb mathcal mathsf boldsymbol vec hat bar tilde dot ddot overline underline overbrace underbrace
    left right big Big bigg Bigg langle rangle lvert rvert vert Vert floor ceil lfloor rfloor lceil rceil
    cdot cdots dots ldots vdots ddots times div pm mp ast circ otimes oplus cap cup subset subseteq supset
    supseteq in notin emptyset exists forall land lor neg approx sim simeq equiv neq ne le ge leq geq ll gg
    propto mid parallel perp to mapsto gets implies iff rightarrow leftarrow leftrightarrow Rightarrow
    Leftarrow Leftrightarrow partial nabla infty degree ell Re Im alpha beta gamma delta epsilon varepsilon
    zeta eta theta vartheta iota kappa lambda mu nu xi pi varpi rho sigma tau upsilon phi varphi chi psi omega
    Gamma Delta Theta Lambda Xi Pi Sigma Upsilon Phi Psi Omega quad qquad limits nolimits displaystyle
    begin end
""".trim().split(Regex("""\s+""")).toSet()

private val commands = Regex("""\\([a-zA-Z]+|.)""")
private val environment = Regex("""\\(?:begin|end)\{(?:[pbvBV]?matrix|cases|aligned|gathered)\}""")

internal fun safeEquation(tex: String): Boolean {
    if (tex.isBlank() || tex.length > 1024 || "^^" in tex || '%' in tex) return false
    var nesting = 0
    for (c in tex) {
        if (c == '{' && ++nesting > 24) return false
        if (c == '}' && --nesting < 0) return false
    }
    if (nesting != 0) return false
    return commands.findAll(tex).all {
        val name = it.groupValues[1]
        when (name) {
            "begin", "end" -> environment.matchesAt(tex, it.range.first)
            else -> name in mathCommands || (name.length == 1 && name[0] in "\\,;: !|{}_%#&$")
        }
    }
}

// The Android port stores shared font and TeX state. Serialize construction away from composition.
@Synchronized
internal fun equationDrawable(context: Context, tex: String, size: Float, color: Int): JLatexMathDrawable? {
    if (!safeEquation(tex)) return null
    return try {
        JLatexMathAndroid.init(context)
        JLatexMathDrawable.builder(tex).textSize(size).color(color).build()
            .takeIf { it.intrinsicWidth in 1..16384 && it.intrinsicHeight in 1..4096 }
    } catch (_: Exception) {
        null
    } catch (_: StackOverflowError) {
        null
    }
}

@Composable
internal fun FormulaText(text: AnnotatedString, style: TextStyle, display: Boolean = false) {
    val tag = if (display) DISPLAY_EQUATION else EQUATION
    val math = remember(text, tag) { text.getStringAnnotations(tag, 0, text.length) }
    if (math.isEmpty()) {
        Text(text, style = style)
        return
    }
    val context = LocalContext.current.applicationContext
    val density = LocalDensity.current
    val px = with(density) { style.fontSize.toPx() }
    val color = style.color.toArgb()
    var drawings by remember(math, px, color) { mutableStateOf(emptyMap<String, JLatexMathDrawable?>()) }
    LaunchedEffect(math, px, color) {
        drawings = withContext(Dispatchers.Default) {
            math.map { it.item }.distinct().associateWith { equationDrawable(context, it, px, color) }
        }
    }
    val content = mutableMapOf<String, InlineTextContent>()
    val annotated = buildAnnotatedString {
        var from = 0
        for (range in math) {
            val image = drawings[range.item] ?: continue
            val width = with(density) { image.intrinsicWidth.toSp() }
            val height = with(density) { image.intrinsicHeight.toSp() }
            append(text.subSequence(from, range.start))
            val label = text.text.substring(range.start, range.end)
            appendInlineContent(range.item, label)
            content[range.item] = InlineTextContent(Placeholder(width, height, PlaceholderVerticalAlign.TextCenter)) {
                Canvas(Modifier.size(with(density) { width.toDp() }, with(density) { height.toDp() })
                    .semantics { contentDescription = range.item }) { image.draw(drawContext.canvas.nativeCanvas) }
            }
            from = range.end
        }
        append(text.subSequence(from, text.length))
    }
    Text(annotated, style = style, inlineContent = content,
        modifier = if (display) Modifier.horizontalScroll(rememberScrollState()) else Modifier)
}
