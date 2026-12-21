package app.dotshermes.ui.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import app.dotshermes.ui.theme.DotPalette
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.hex
import app.dotshermes.ui.theme.onAccent
import app.dotshermes.ui.theme.readableAccent

internal enum class HtmlPreviewMode { Source, Render }

internal fun MdBlock.Code.htmlPreviewMode(): HtmlPreviewMode? {
    if (!isHtml || code.length > MAX_HTML_BYTES || code.isBlank() || '\u0000' in code) return null
    return if (language.equals("html-preview", ignoreCase = true)) HtmlPreviewMode.Render else HtmlPreviewMode.Source
}

internal const val MAX_HTML_BYTES = 128 * 1024
internal const val MIN_HTML_HEIGHT = 80
internal const val MAX_HTML_HEIGHT = 20_000

// The outer page can report a bounded measurement. No app object is exposed to JavaScript.
internal fun htmlHeight(title: String?): Int? =
    title?.takeIf { it.startsWith("height:") && it.length <= 12 }
        ?.substringAfter(':')?.toIntOrNull()?.takeIf { it in MIN_HTML_HEIGHT..MAX_HTML_HEIGHT }

internal fun htmlTheme(palette: DotPalette): String {
    val background = Ink.AgentBubble
    val accent = palette.base.readableAccent(Ink.dark)
    val info = DotPalettes.Sky.base.readableAccent(Ink.dark)
    fun Color.tint() = copy(alpha = .14f).compositeOver(background).hex()
    fun Color.pair(name: String) = "--$name:${hex()}; --$name-foreground:${onAccent().hex()};"
    return """
        :root {
          color-scheme: ${if (Ink.dark) "dark" else "light"};
          --background:${background.hex()}; --foreground:${Ink.Primary.hex()};
          --card:${Ink.Raised.hex()}; --card-foreground:var(--foreground);
          --popover:var(--card); --popover-foreground:var(--foreground);
          --muted:${Ink.Primary.copy(alpha = .07f).compositeOver(background).hex()};
          --muted-foreground:${Ink.Primary.copy(alpha = .72f).compositeOver(background).hex()};
          --secondary:var(--muted); --secondary-foreground:var(--foreground);
          --border:${Ink.Primary.tint()}; --ring:var(--accent);
          ${palette.base.pair("primary")} ${accent.pair("accent")} --accent-surface:${accent.tint()};
          ${Ink.Danger.pair("destructive")} --destructive-surface:${Ink.Danger.tint()};
          ${Ink.Warning.pair("warning")} --warning-surface:${Ink.Warning.tint()};
          ${Ink.Success.pair("success")} ${info.pair("info")}
          --code-background:var(--muted); --code-foreground:var(--foreground);
          --chart-1:var(--info); --chart-2:var(--success); --chart-3:var(--warning);
          --chart-4:${DotPalettes.Grape.base.hex()}; --chart-5:var(--destructive); --chart-6:${DotPalettes.Bubblegum.base.hex()};
          --radius:12px; --font-sans:system-ui,sans-serif; --font-mono:monospace;
        }
        html {padding:8px; color:var(--foreground); font:16px/1.4 var(--font-sans)}
        body {margin:0}
        html,body {background:transparent}
        input,select,textarea,button {font:inherit}
        pre,code {font-family:var(--font-mono)}
        img,video,svg,canvas {max-width:100%}
    """.trimIndent()
}

// srcdoc inherits the host policy. No remote resources, nested documents, workers or form posts.
private const val POLICY = "default-src 'none'; base-uri 'none'; form-action 'none'; " +
    "frame-src 'none'; object-src 'none'; connect-src 'none'; worker-src 'none'; " +
    "script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; font-src data:; media-src data:"

private val bootstrap = """
    (() => {
      // WebRTC can contact STUN servers outside the usual fetch controls.
      for (const key of ['RTCPeerConnection','webkitRTCPeerConnection','RTCIceGatherer'])
        Object.defineProperty(window, key, {value:undefined, configurable:false});
      addEventListener('click', e => {
        if (e.composedPath().some(n => n.href)) e.preventDefault();
      }, true);
      addEventListener('submit', e => e.preventDefault(), true);
      const root = document.documentElement;
      const measure = () => {
        const height = Math.ceil(root.getBoundingClientRect().height);
        parent.postMessage(Math.max(height, root.scrollHeight > innerHeight ? root.scrollHeight : 0), '*');
      };
      if (window.ResizeObserver) new ResizeObserver(measure).observe(root);
      else addEventListener('resize', measure);
      addEventListener('DOMContentLoaded', measure);
      addEventListener('load', measure);
    })();
""".trimIndent()

// Escape the entire child document as one attribute, including quotes, entities and end tags.
// Both full documents and fragments parse in standards mode, with user CSS following our defaults.
internal fun htmlDocument(source: String, theme: String): String {
    val child = """<!doctype html><meta charset="utf-8"><meta http-equiv="x-dns-prefetch-control" content="off"><style>$theme</style><script>$bootstrap</script>$source"""
        .replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
    return """
        <!doctype html><meta charset="utf-8">
        <meta http-equiv="Content-Security-Policy" content="$POLICY">
        <meta name="referrer" content="no-referrer">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <style>body{margin:0;overflow:hidden}iframe{display:block;border:0;width:100vw;height:100vh;transform-origin:0 0}</style>
        <script>
          let pending = 0, timer;
          addEventListener('message', e => {
            const frame = document.querySelector('iframe');
            if (!frame || e.source !== frame.contentWindow || e.origin !== 'null' ||
                !Number.isFinite(e.data) || e.data < 0) return;
            pending = Math.min($MAX_HTML_HEIGHT, Math.max($MIN_HTML_HEIGHT, Math.ceil(e.data)));
            if (!timer) timer = setTimeout(() => {
              document.title = 'height:' + pending;
              timer = null;
            }, 80);
          });
          function zoom(percent) {
            const style = document.querySelector('iframe').style;
            style.width = 10000 / percent + 'vw';
            style.height = 10000 / percent + 'vh';
            style.transform = 'scale(' + percent / 100 + ')';
          }
        </script>
        <iframe title="HTML" sandbox="allow-scripts" referrerpolicy="no-referrer"
          allow="camera 'none'; microphone 'none'; geolocation 'none'; clipboard-read 'none'; clipboard-write 'none'; fullscreen 'none'; payment 'none'"
          srcdoc="$child"></iframe>
    """.trimIndent()
}
