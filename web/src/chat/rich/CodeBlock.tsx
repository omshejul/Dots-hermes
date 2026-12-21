import { useLayoutEffect, useRef, useState } from "preact/hooks";
import { CopyButton } from "./CopyButton";
import { labels } from "./strings";

const LIMIT = 256 * 1024;
const permissions = ["camera", "microphone", "geolocation", "payment", "usb", "clipboard-read", "clipboard-write", "fullscreen", "display-capture", "autoplay"]
  .map((feature) => feature + " 'none'").join("; ");

// Only a trusted, locally bundled script is parsed by the browser. User content
// arrives as data after load. The frame inherits the host's script-src 'self'.
const runtime = new URL("/menaka-preview.js", location.origin);
const srcdoc = `<!doctype html><meta charset="utf-8"><meta name="referrer" content="no-referrer">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src ${runtime}; style-src 'unsafe-inline'; img-src data:; font-src data:; base-uri 'none'; form-action 'none'; connect-src 'none'; frame-src 'none'">
<script defer src="${runtime}"></script><body></body>`;

function HtmlFrame({ text, zoom, initial }: { text: string; zoom: number; initial: number }) {
  const frame = useRef<HTMLIFrameElement>(null);
  const [height, setHeight] = useState(initial);
  const [limited, setLimited] = useState(false);
  useLayoutEffect(() => {
    const el = frame.current!;
    let timeout: number | undefined;
    let lastResize = 0;
    let consecutive = 0;
    function receive(event: MessageEvent) {
      if (!el.contentWindow || event.source !== el.contentWindow || event.origin !== "null") return;
      if (event.data?.type !== "menaka:height") return;
      if (!Number.isFinite(event.data.height)) return;
      window.clearTimeout(timeout);
      // Viewport-relative children can otherwise grow the frame on every layout.
      const now = performance.now();
      consecutive = now - lastResize < 120 ? consecutive + 1 : 0;
      lastResize = now;
      if (consecutive < 8) setHeight(Math.max(80, Math.min(20000, Math.ceil(event.data.height))));
      if (event.data.limited) setLimited(true);
    }
    const theme = el.closest(".chat") ?? document.documentElement;
    function update() {
      const css = getComputedStyle(theme);
      const variables = Object.fromEntries(["ink-primary", "ink-secondary", "ink-surface", "ink-fill", "ink-separator",
        "dot-base", "dot-deep", "dot-light", "dot-on-base", "font", "font-mono"].map((key) => [key, css.getPropertyValue("--" + key)]));
      el.contentWindow?.postMessage({ type: "menaka:theme", variables }, "*");
    }
    function init() {
      window.clearTimeout(timeout);
      timeout = window.setTimeout(() => setLimited(true), 4000);
      update();
      el.contentWindow?.postMessage({ type: "menaka:render", text }, "*");
    }
    const observer = new MutationObserver(update);
    observer.observe(theme, { attributes: true, attributeFilter: ["class", "style"] });
    window.addEventListener("message", receive);
    el.addEventListener("load", init);
    return () => {
      window.clearTimeout(timeout);
      observer.disconnect();
      window.removeEventListener("message", receive);
      el.removeEventListener("load", init);
    };
  }, [text]);
  return (
    <>
      <iframe ref={frame} title={labels.preview} sandbox="allow-scripts" allow={permissions} loading="lazy"
        referrerpolicy="no-referrer" srcDoc={srcdoc} style={{ height, zoom, "--mobile-height": initial + "px" }} />
      {limited && <div role="status" class="md-limited">{labels.limited}</div>}
    </>
  );
}

function Source({ text, language }: { text: string; language: string }) {
  const ref = useRef<HTMLElement>(null);
  useLayoutEffect(() => {
    const el = ref.current!;
    el.textContent = text;
    let stale = false;
    if (language && text.length <= 48_000) {
      import("./highlight").then(({ highlight }) => {
        if (!stale) highlight(el, text, language);
      }).catch(() => {}); // Plain text remains available.
    }
    return () => { stale = true; };
  }, [text, language]);
  return <pre><code ref={ref} /></pre>;
}

export function CodeBlock({ text, lang = "", auto, preview, final }: {
  text: string; lang?: string; auto: boolean; preview: boolean; final: boolean;
}) {
  const [language, ...options] = lang.trim().toLowerCase().split(/\s+/);
  const html = ["html", "html-preview"].includes(language);
  const allowed = preview && text.length > 0 && text.length <= LIMIT;
  const [mode, setMode] = useState<boolean>();
  const rendered = allowed && (mode ?? auto);
  const [expanded, setExpanded] = useState(false);
  const [zoom, setZoom] = useState(1);
  const dialog = useRef<HTMLDialogElement>(null);
  const heightOption = options.find((v) => /^height=\d+$/.test(v));
  const initial = Math.max(80, Math.min(2000, heightOption ? Number(heightOption.slice(7)) : 400));

  function expand(next: boolean) {
    const el = dialog.current!;
    el.close();
    if (next) el.showModal();
    else {
      el.show();
      setZoom(1);
    }
    setExpanded(next);
  }

  const content = (
    <>
      <div class="md-code-bar">
        <span>{html ? "HTML" : language || labels.code}</span>
        {expanded && <div class="md-zoom">
          <button type="button" aria-label={labels.zoomOut} disabled={zoom <= 0.5} onClick={() => setZoom(zoom - 0.25)}>−</button>
          <button type="button" aria-label={labels.reset} onClick={() => setZoom(1)}>{zoom * 100}%</button>
          <button type="button" aria-label={labels.zoomIn} disabled={zoom >= 2} onClick={() => setZoom(zoom + 0.25)}>+</button>
        </div>}
        {allowed && !expanded && <button type="button" class="md-copy" onClick={() => setMode(!rendered)}>
          {rendered ? labels.source : labels.render}
        </button>}
        {!expanded && <CopyButton text={text} />}
        {rendered && <button type="button" aria-label={expanded ? labels.shrink : labels.expand} onClick={() => expand(!expanded)}>
          <svg width="16" height="16" viewBox="0 0 16 16" fill="none" stroke="currentColor" aria-hidden="true">
            <path d={expanded ? "M2 6h4V2m8 8h-4v4M2 10h4v4M14 6h-4V2" : "M2 6V2h4m8 8v4h-4M6 14H2v-4M10 2h4v4"} />
          </svg>
        </button>}
      </div>
      {rendered
        ? <HtmlFrame key={text} text={text} zoom={zoom} initial={initial} />
        : <Source text={text} language={final ? (html ? "html" : language) : ""} />}
    </>
  );
  return rendered ? (
    <dialog ref={dialog} open class="md-code md-preview" aria-label={labels.preview} onCancel={(e) => {
      e.preventDefault();
      expand(false);
    }}>{content}</dialog>
  ) : <div class="md-code">{content}</div>;
}

export function AttachmentPreview({ load }: { load: () => Promise<Blob | null> }) {
  const [source, setSource] = useState<string>();
  const [busy, setBusy] = useState(false);
  if (source) return <CodeBlock text={source} lang="html-preview" auto preview final />;
  return <button type="button" class="md-image" disabled={busy} onClick={async () => {
    setBusy(true);
    try {
      const blob = await load();
      setSource(blob && blob.size <= LIMIT ? await blob.text() : "");
    } catch {
      setSource("");
    } finally {
      setBusy(false);
    }
  }}>{source === "" ? labels.limited : labels.preview}</button>;
}
