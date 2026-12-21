import DOMPurify from "dompurify";
import { runScripts } from "./scripts";

const base = `
:root {
  --background: var(--ink-surface); --foreground: var(--ink-primary);
  --muted: var(--ink-fill); --muted-foreground: #65656d;
  --card: var(--background); --card-foreground: var(--foreground);
  --popover: var(--card); --popover-foreground: var(--foreground);
  --secondary: var(--muted); --secondary-foreground: var(--foreground);
  --border: var(--ink-separator); --ring: var(--dot-base);
  --primary: var(--dot-base); --primary-foreground: var(--dot-on-base);
  --accent: var(--dot-deep); --accent-foreground: var(--dot-on-base); --accent-surface: var(--dot-light);
  --destructive: #c32d25; --destructive-surface: #ffe8e6; --destructive-foreground: white;
  --warning: #985500; --warning-surface: #fff5d9; --warning-foreground: white;
  --success: #167a40; --success-foreground: white; --info: #1764d6; --info-foreground: white;
  --chart-1: var(--accent); --chart-2: #1764d6; --chart-3: #167a40;
  --chart-4: #6844e8; --chart-5: #dd3a80; --chart-6: #985500;
  --code-background: var(--muted); --font-sans: var(--font); --radius: 12px;
}
html { padding: 8px; overscroll-behavior: contain; }
body { display: flow-root; margin: 0; font: 15px/1.4 var(--font-sans); color: var(--foreground); }
html,body { height: auto !important; min-height: 0 !important; }
*, *::before, *::after { box-sizing: border-box; }
input,button,select,textarea { font: inherit; font-size: 16px; }
code,pre { font-family: var(--font-mono); }
img,svg,canvas { max-width: 100%; }
table,pre { display: block; overflow-x: auto; }
`;

function render(text: string) {
  const scripts: string[] = [];
  const handlers: [Element, string, string][] = [];
  let limited = false;
  function report() {
    const height = document.documentElement.getBoundingClientRect().height;
    parent.postMessage({ type: "menaka:height", height, limited }, "*");
  }
  function warn() {
    limited = true;
    report();
  }

  // Extract code as text before the sanitizer removes the script and event
  // attributes. It never goes back into a browser script or an HTML sink.
  DOMPurify.addHook("uponSanitizeElement", (node, data) => {
    if (data.tagName === "script" && node instanceof Element) {
      if (node.hasAttribute("src")) limited = true;
      else if (!node.getAttribute("type") || /^(?:module|(?:application|text)\/javascript)$/i.test(node.getAttribute("type") || "")) scripts.push(node.textContent || "");
    }
  });
  DOMPurify.addHook("uponSanitizeAttribute", (node, data) => {
    if (/^on(?:click|input|change)$/.test(data.attrName)) handlers.push([node, data.attrName, data.attrValue]);
    if (data.attrName === "src" && !/^data:image\/(png|gif|jpeg|webp);base64,/i.test(data.attrValue)) data.keepAttr = false;
    if (data.attrName === "type" && /^(?:file|password|image)$/i.test(data.attrValue)) data.keepAttr = false;
  });
  const fragment = DOMPurify.sanitize(text, {
    RETURN_DOM_FRAGMENT: true, FORCE_BODY: true,
    USE_PROFILES: { html: true, svg: true },
    FORBID_TAGS: ["meta", "base", "link", "form", "iframe", "object", "embed", "audio", "video", "source", "foreignObject", "use", "template"],
    FORBID_ATTR: ["href", "xlink:href", "srcset", "formaction", "action", "target", "ping", "autofocus", "download", "contenteditable", "poster", "background"],
  });
  DOMPurify.removeAllHooks();
  const style = document.createElement("style");
  style.textContent = base;
  document.head.append(style);
  document.body.replaceChildren(fragment);
  document.addEventListener("submit", (event) => event.preventDefault());
  new ResizeObserver(report).observe(document.documentElement);
  report();
  if (scripts.length || handlers.length) runScripts(scripts, handlers, warn).catch(warn);
}

let started = false;
window.addEventListener("message", ({ source, data }) => {
  if (window === parent || source !== parent || window.origin !== "null") return;
  if (data?.type === "menaka:theme") {
    for (const [key, value] of Object.entries(data.variables)) document.documentElement.style.setProperty("--" + key, String(value));
  } else if (!started && data?.type === "menaka:render" && typeof data.text === "string" && data.text.length <= 256 * 1024) {
    started = true;
    render(data.text);
  }
});
