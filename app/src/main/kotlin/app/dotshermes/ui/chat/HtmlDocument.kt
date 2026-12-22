package app.dotshermes.ui.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import app.dotshermes.ui.theme.DotPalette
import app.dotshermes.ui.theme.DotPalettes
import app.dotshermes.ui.theme.Ink
import app.dotshermes.ui.theme.hex
import app.dotshermes.ui.theme.onAccent
import app.dotshermes.ui.theme.readableAccent

internal const val MAX_HTML_BYTES = 128 * 1024
internal fun String.isCardContent() = length <= MAX_HTML_BYTES && isNotBlank() && '\u0000' !in this &&
    toByteArray().size <= MAX_HTML_BYTES

internal const val MIN_HTML_HEIGHT = 80
internal const val MAX_HTML_HEIGHT = 20_000

// The outer page can report a bounded measurement. No app object is exposed to JavaScript.
internal fun htmlHeight(title: String?): Int? =
    title?.takeIf { it.startsWith("height:") && it.length <= 12 }
        ?.substringAfter(':')?.toIntOrNull()?.takeIf { it in MIN_HTML_HEIGHT..MAX_HTML_HEIGHT }

internal fun htmlTheme(palette: DotPalette, dark: Boolean = Ink.dark, fontScale: Float = 1f): String {
    val background = Ink.agentBubble(dark)
    val foreground = Ink.primary(dark)
    val accent = (if (dark) palette.base else palette.deep).readableAccent(dark, background.toArgb())
    val info = DotPalettes.Sky.base.readableAccent(dark, background.toArgb())
    val danger = Ink.danger(dark)
    val warning = Ink.warning(dark)
    fun Color.tint() = copy(alpha = .14f).compositeOver(background).hex()
    fun Color.pair(name: String) = "--$name:${hex()}; --$name-foreground:${onAccent().hex()};"
    return """
        :root {
          color-scheme: ${if (dark) "dark" else "light"} !important;
          --background:${background.hex()} !important; --foreground:${foreground.hex()} !important;
          --card:${Ink.raised(dark).hex()}; --card-foreground:var(--foreground);
          --popover:var(--card); --popover-foreground:var(--foreground);
          --muted:${foreground.copy(alpha = .07f).compositeOver(background).hex()};
          --muted-foreground:${foreground.copy(alpha = if (dark) .76f else .72f).compositeOver(background).hex()} !important;
          --secondary:var(--muted); --secondary-foreground:var(--foreground);
          --border:${foreground.tint()} !important; --ring:var(--accent);
          ${palette.base.pair("primary")} --accent:${accent.hex()} !important;
          --accent-foreground:${accent.onAccent().hex()}; --accent-surface:${accent.tint()};
          ${danger.pair("destructive")} --destructive-surface:${danger.tint()};
          ${warning.pair("warning")} --warning-surface:${warning.tint()};
          ${Ink.success(dark).pair("success")} ${info.pair("info")}
          --code-background:var(--muted); --code-foreground:var(--foreground);
          --chart-1:var(--info); --chart-2:var(--success); --chart-3:var(--warning);
          --chart-4:${DotPalettes.Grape.base.hex()}; --chart-5:var(--destructive); --chart-6:${DotPalettes.Bubblegum.base.hex()};
          --radius:12px; --font-sans:system-ui,sans-serif !important; --font-mono:monospace;
          font-size:${16 * fontScale}px !important; -webkit-text-size-adjust:100%;
        }
        input,select,textarea,button {font:inherit}
        pre,code {font-family:var(--font-mono)}
        img,video,svg,canvas {max-width:100%}
    """.trimIndent()
}

// Apply the same CSS to saved cards and script-free notifications. Override hardcoded
// page and prose styles, including inline declarations, without rewriting the source.
private const val GRAPHIC = ":is(svg,[role=img],.chart,.plot,.graph,.bar)"
private const val PROSE = ":where(:not($GRAPHIC,$GRAPHIC *))"
private val cardStyles = """
    html::-webkit-scrollbar {width:1px; height:1px}
    html::-webkit-scrollbar-thumb {background:var(--muted-foreground)}
    html,body {
      margin:0 !important; min-height:0 !important; height:auto !important;
      background:var(--background) !important; color:var(--foreground) !important;
      overflow-wrap:anywhere; box-sizing:border-box;
    }
    body,body > :is(main,article,section:only-child,div:only-child,.card,.wrap,.container,.page)$PROSE {
      margin:0 !important; padding:0 !important; width:auto !important; max-width:100% !important;
      background:transparent !important; border:none !important; box-shadow:none !important;
      color:var(--foreground) !important; font:1rem/1.4 var(--font-sans) !important;
    }
    :where(div,span,em,time):where(:not(:empty))$PROSE {
      color:inherit !important; background-color:transparent !important; font-family:inherit !important;
    }
    :is(header,footer,main,article,section,.card,.wrap,.container,.page,.row,.item,ol,ul,li,table,th,td,
        h1,h2,h3,h4,h5,h6,p,blockquote,address,dl,dd,dt,strong,b)$PROSE {
      color:var(--foreground) !important; background-color:transparent !important;
      font-family:var(--font-sans) !important; border-color:var(--border) !important;
    }
    :where(h1,h2,h3,h4,h5,h6,.title)$PROSE {
      font-size:1rem !important; font-weight:700 !important; line-height:1.25 !important;
      margin:0 !important; text-wrap:balance;
    }
    h1$PROSE,:is(body,header,main,article,.card) > .title$PROSE {font-size:1.25rem !important}
    :is(h2,h3,h4,h5,h6)$PROSE {margin-top:14px !important}
    :is(p,small,figcaption,dd,.desc,.description,.sub,.subtitle,.muted,.note,.meta,li > strong + span)$PROSE {
      font-size:.9375rem !important; line-height:1.4 !important; color:var(--muted-foreground) !important;
    }
    p$PROSE {margin:6px 0 0 !important}
    :is(li,.item,.row,section) p$PROSE {margin-top:2px !important}
    :is(ol,ul)$PROSE {padding:0 !important; padding-inline-start:1.45rem !important; margin:0 !important}
    li$PROSE {padding:10px 0 10px 3px !important; margin:0 !important; border:none !important}
    li + li$PROSE {border-top:1px solid var(--border) !important}
    li$PROSE::marker,:is(.num,.number,.rank,.marker,.idx)$PROSE {
      color:var(--accent) !important; font-weight:700 !important;
    }
    hr$PROSE {border:0 !important; height:1px !important; background:var(--border) !important; margin:12px 0 !important}
""".trimIndent()

// srcdoc inherits the host policy. No remote resources, nested documents, workers or form posts.
private const val POLICY = "default-src 'none'; base-uri 'none'; form-action 'none'; " +
    "frame-src 'none'; object-src 'none'; connect-src 'none'; worker-src 'none'; " +
    "script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; font-src data:; media-src data:"

private fun bootstrap(inline: Boolean) = """
    (() => {
      // WebRTC can contact STUN servers outside the usual fetch controls.
      for (const key of ['RTCPeerConnection','webkitRTCPeerConnection','RTCIceGatherer'])
        Object.defineProperty(window, key, {value:undefined, configurable:false});
      addEventListener('click', e => {
        if (e.composedPath().some(n => n.href)) e.preventDefault();
      }, true);
      addEventListener('submit', e => e.preventDefault(), true);
      const root = document.documentElement;
      const updateFade = () => {
        if ($inline) root.toggleAttribute('data-more-below', root.scrollHeight - scrollY > innerHeight + 1);
      };
      if ($inline) {
        let fraction = 0;
        const syncScroll = () => {
          scrollTo(0, fraction * Math.max(0, root.scrollHeight - innerHeight));
          updateFade();
        };
        addEventListener('message', e => {
          if (e.source !== parent || !Number.isFinite(e.data) || e.data < 0 || e.data > 1) return;
          fraction = e.data;
          syncScroll();
        });
        addEventListener('scroll', updateFade, {passive:true});
        addEventListener('resize', syncScroll);
      }
      const measure = () => {
        updateFade();
        const height = Math.ceil(root.getBoundingClientRect().height);
        parent.postMessage(Math.max(height, root.scrollHeight > innerHeight ? root.scrollHeight : 0), '*');
      };
      if (window.ResizeObserver) new ResizeObserver(measure).observe(root);
      else addEventListener('resize', measure);
      addEventListener('DOMContentLoaded', measure);
      addEventListener('load', measure);
    })();
""".trimIndent()

// The native chat bubble already supplies its own padding. Expanding the WebView for a
// clipboard capture removes the fade as soon as the full content fits.
private val inlineStyles = """
    html {padding:0 !important; scrollbar-width:none !important; scroll-behavior:auto !important}
    html::-webkit-scrollbar {display:none !important}
    html[data-more-below]::after {
      content:""; position:fixed; left:0; right:0; bottom:0; height:20px;
      background:linear-gradient(transparent,var(--background)); pointer-events:none; z-index:2147483647;
    }
""".trimIndent()

// Escape the entire child document as one attribute, including quotes, entities and end tags.
private fun cardChild(source: String, theme: String, inline: Boolean, script: String): String {
    val viewport = if (inline) inlineStyles else "html {padding:12px 14px !important}"
    return """<!doctype html><meta charset="utf-8"><meta http-equiv="x-dns-prefetch-control" content="off"><style>$theme $cardStyles $viewport</style>$script$source"""
        .replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
}

// A fixed viewport needs neither scripts nor any sandbox permissions.
internal fun notificationDocument(source: String, theme: String): String {
    val child = cardChild(source, "$theme *{box-sizing:border-box;max-width:100%}", inline = false, script = "")
    return """
        <!doctype html><meta charset="utf-8">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; base-uri 'none'; form-action 'none'; script-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <style>body{margin:0;overflow:hidden}iframe{display:block;border:0;width:100vw;height:100vh}</style>
        <iframe sandbox="" referrerpolicy="no-referrer" srcdoc="$child"></iframe>
    """.trimIndent()
}

internal fun htmlDocument(source: String, theme: String, inline: Boolean = false): String {
    val child = cardChild(source, theme, inline, "<script>${bootstrap(inline)}</script>")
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
        <iframe title="Preview" sandbox="allow-scripts" referrerpolicy="no-referrer"
          allow="camera 'none'; microphone 'none'; geolocation 'none'; clipboard-read 'none'; clipboard-write 'none'; fullscreen 'none'; payment 'none'"
          srcdoc="$child"></iframe>
    """.trimIndent()
}
