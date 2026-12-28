import type { CSSProperties } from "preact";
import { useMemo, useState } from "preact/hooks";
import { MessageRow } from "../src/chat/Bubbles";
import { Sheet } from "../src/chat/ChatBrowser";
import { dayKey, dayLabel, formatDuration, formatFull, formatTime } from "../src/chat/format";
import { Icon } from "../src/chat/icons";
import { Markdown } from "../src/chat/Markdown";
import { excerpt, messageText, quotedText } from "../src/chat/navigation";
import { buildChatRows, type ChatRow } from "../src/chat/rows";
import { ToolTrail } from "../src/chat/ToolTrail";
import type { GatewayClient } from "../src/gateway/GatewayClient";
import { toMessage, toTool, type ChatMessage } from "../src/gateway/model";
import { Appearance, PageSwitch, Portrait, Search, Thread, useDark, useSaved, useSetting } from "./common";
import { wallpaper } from "./wallpaper";

type Event = Record<string, any>;
type Row = ChatRow | { type: "action"; key: string; event: Event };

// Bubbles normally act through the live gateway. Here they can only read a saved file.
const readOnly = {
  async fetchAttachment(id: string) {
    const response = await fetch("/chats/file/" + encodeURIComponent(id));
    if (!response.ok) throw new Error("Unavailable");
    return response.blob();
  },
  toggleReaction() {}, answerApproval() {}, answerClarify() {},
} as unknown as GatewayClient;

/** The app's own colors, from DotPalettes in Color.kt. */
const COLORS: Record<string, [name: string, base: string, deep: string, light: string, on: string]> = {
  sky: ["Sky", "#2f8cff", "#1764d6", "#e3eeff", "#fff"],
  bubblegum: ["Bubblegum", "#c42b70", "#a61e5c", "#ffe6f0", "#fff"],
  tangerine: ["Tangerine", "#ff8a3d", "#e5611c", "#ffede0", "#fff"],
  lime: ["Lime", "#9ad83a", "#6aae18", "#eff8de", "#1f3300"],
  sun: ["Sun", "#ffc531", "#e29e00", "#fff5d9", "#3b2800"],
  grape: ["Grape", "#8e6bff", "#6844e8", "#eee8ff", "#fff"],
};

function onColor(hex: string) {
  const [r, g, b] = [1, 3, 5].map((i) => {
    const c = parseInt(hex.slice(i, i + 2), 16) / 255;
    return c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
  });
  return 1.05 / (0.2126 * r + 0.7152 * g + 0.0722 * b + 0.05) >= 4.5 ? "#fff" : "#000";
}

function accent(color: string, dark: boolean): Record<string, string> {
  const custom = /^#[0-9a-f]{6}$/i.test(color);
  const [, base, deep, light, on] = custom
    ? ["", color, `color-mix(in srgb, ${color} 75%, black)`, `color-mix(in srgb, ${color} 16%, white)`, onColor(color)]
    : COLORS[color] ?? COLORS.sky;
  return {
    "--dot-base": base, "--dot-on-base": on,
    "--dot-deep": dark ? `color-mix(in srgb, ${base} 70%, white)` : deep,
    "--dot-light": dark ? `color-mix(in srgb, ${base} 26%, #1c1c20)` : light,
  };
}

/** Same test as GatewayProtocol.reminderKind: check-ins and background work share the reminder flag. */
function reminderKind(e: Event) {
  if (e.reminder !== true || e.role !== "agent" || e.final === false || e.personal_check === true || e.control === true ||
    e.turn != null || e.speaker != null || e.room != null) return null;
  return e.urgent === true ? "Alarm" : typeof e.checkin === "string" ? "Reminder" : null;
}

function buildRows(events: Event[]) {
  const messages = events.map(toMessage).filter((m): m is ChatMessage => !!m && !!(m.approval || m.clarify || m.kind !== "text" || m.text.trim()));
  const tools = events.flatMap((e) => (e.type === "tool" && toTool(e)) || []);
  const actions = events.filter((e) => e.type === "action");
  const rows: Row[] = [];
  let next = 0;
  const flush = (until: (e: Event) => boolean) => {
    while (next < actions.length && until(actions[next])) rows.push({ type: "action", key: actions[next].id, event: actions[next++] });
  };
  for (const row of buildChatRows(messages, tools, "idle")) {
    if (row.type === "day") flush((e) => e.ts < row.ts && dayKey(e.ts) !== dayKey(row.ts));
    if (row.type === "bubble") flush((e) => e.seq < row.message.seq);
    rows.push(row);
  }
  flush(() => true);
  return { rows, messages };
}

export function AppChat() {
  const saved = useSaved<{ events: Event[]; more: boolean }>("/chats/api/app");
  const [theme, setTheme] = useSetting("theme", "device");
  const [color, setColor] = useSetting("color", "sky");
  const dark = useDark(theme);
  const [open, setOpen] = useState<"search" | "look" | null>(null);
  const [target, setTarget] = useState<string | null>(null);
  const events = saved.data?.events ?? [];
  const { rows, messages } = useMemo(() => buildRows(events), [events]);
  const byId = useMemo(() => new Map(messages.map((m) => [m.id, m])), [messages]);
  const raw = useMemo(() => new Map(events.map((e) => [e.id, e])), [events]);
  const close = () => setOpen(null);

  return (
    <main class={`chat app-page ${dark ? "is-dark" : "is-light"}`}
      style={{ ...accent(color, dark), "--wallpaper": wallpaper(dark) } as CSSProperties}>
      <header class="app-header">
        <PageSwitch page="app" />
        <div class="app-identity"><Portrait size={62} /><h1>Menaka</h1></div>
        <div class="header-buttons">
          <button type="button" class="icon-btn" aria-label="Search" title="Search" onClick={() => setOpen("search")}><Icon name="search" size={19} /></button>
          <button type="button" class="icon-btn" aria-label="Appearance" title="Appearance" onClick={() => setOpen("look")}><Icon name="more" size={18} /></button>
        </div>
      </header>
      <Thread saved={saved} version={rows} target={target} clearTarget={() => setTarget(null)}>
        {rows.map((row) => {
          if (row.type === "day") return <div key={row.key} class="day-separator t-label-sm">{dayLabel(row.ts)}</div>;
          if (row.type === "tools") return <ToolTrail key={row.key} calls={row.calls} />;
          if (row.type === "action") return <Action key={row.key} event={row.event} />;
          if (row.type === "typing") return null;
          const { message } = row;
          return <Bubble key={row.key} row={row} event={raw.get(message.id!)!}
            original={message.replyTo ? byId.get(message.replyTo) : undefined} jump={setTarget} />;
        })}
      </Thread>
      {open === "search" && <Search saved={saved} person="Shruti" jump={setTarget} close={close}
        hits={() => messages.map((m) => ({ id: m.id!, role: m.role, ts: m.ts, text: m.text.includes("<") && m.role === "agent" ? cardText(m) : messageText(m) }))} />}
      {open === "look" && <Appearance theme={theme} setTheme={setTheme} close={close}>
        <div class="swatches" role="group" aria-label="Color">
          {Object.entries(COLORS).map(([id, [name, base]]) => <button type="button" key={id} title={name} aria-label={name}
            aria-pressed={id === color} style={{ background: base }} onClick={() => setColor(id)} />)}
          <label title="Custom color"><input type="color" aria-label="Custom color" value={color.startsWith("#") ? color : (COLORS[color] ?? COLORS.sky)[1]}
            onInput={(e) => setColor(e.currentTarget.value)} /></label>
        </div>
      </Appearance>}
    </main>
  );
}

/** Words inside a saved visual card, without its markup. */
function cardText(m: ChatMessage) {
  const page = new DOMParser().parseFromString(messageText(m).replace(/^(?:```|~~~).*$/gm, " "), "text/html");
  page.querySelectorAll("style,script,svg").forEach((el) => el.remove());
  page.querySelectorAll("div,p,li,td,h1,h2,h3,br").forEach((el) => el.append(" "));
  return (page.body.textContent ?? "").replace(/\s+/g, " ").trim();
}

function Bubble({ row, event, original, jump }: {
  row: Extract<ChatRow, { type: "bubble" }>; event: Event; original?: ChatMessage; jump: (id: string) => void;
}) {
  const m = row.message;
  const quote = m.replyTo ? quotedText(m) : undefined;
  const reminder = reminderKind(event);
  // The quote is already shown above the bubble, and the panel already says Reminder.
  const text = m.replyTo && original ? m.text.replace(/^(?:> ?[^\n]*\n)+\n/, "") : quote ? m.text.replace(/^> [^\n]+(?:\n\n|$)/, "")
    : reminder ? m.text.replace(/^Reminder: /, "") : m.text;
  // Without an ID a text bubble has no reaction hint. Files keep theirs for downloads.
  const shown: ChatMessage = { ...m, text, id: m.kind === "text" ? null : m.id };
  let body;
  if (event.audio_call && m.role === "agent") body = <Call call={event.audio_call} endedAt={m.ts} />;
  else if (reminder) body = (
    <div class="row is-agent"><div class="reminder">
      <time>{formatTime(m.ts)}</time>
      <div><strong>{reminder}</strong><Markdown message={shown} /></div>
    </div></div>
  );
  else if (m.kind === "file" && /^image\/(?:png|jpeg|gif|webp)$/.test(m.mime ?? "")) body = <Photo message={shown} />;
  else body = <MessageRow row={{ ...row, message: shown, showReceipt: false }} client={readOnly} online={false} />;
  return (
    <div class={`message-line${m.role === "user" ? " from-user" : ""}`} data-id={m.id} tabIndex={-1}>
      {m.replyTo && <button type="button" class="quoted" disabled={!original} onClick={() => jump(m.replyTo!)}>
        <Icon name="reply" /><span>{original ? excerpt(original) : quote ?? "Original message"}</span>
      </button>}
      {body}
      {!row.groupedWithNext && !reminder && <time class="when" title={formatFull(m.ts)}>{formatTime(m.ts)}</time>}
    </div>
  );
}

function Photo({ message }: { message: ChatMessage }) {
  const [missing, setMissing] = useState(false);
  const href = "/chats/file/" + encodeURIComponent(message.id!);
  return (
    <div class={`row ${message.role === "user" ? "is-user" : "is-agent"}`}>
      <div class={`attachment is-${message.role}`}>
        {missing ? <div class="photo-missing">{message.name || "Photo"} is no longer saved</div>
          : <a class="photo" href={href} target="_blank" rel="noopener"><img src={href} alt={message.name || "Photo"} onError={() => setMissing(true)} /></a>}
        {message.text && <div class={`bubble bubble-${message.role} attachment-caption`}><Markdown message={message} /></div>}
      </div>
    </div>
  );
}

function Call({ call, endedAt }: { call: Event; endedAt: number }) {
  const [open, setOpen] = useState(false);
  const title = call.missed ? "Missed audio call" : "Audio call";
  const length = formatDuration((call.duration_s ?? 0) * 1000);
  return (
    <div class="row is-agent">
      <button type="button" class={`call${call.missed ? " is-missed" : ""}`} aria-expanded={open} onClick={() => setOpen(true)}>
        <svg width="17" height="17" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M6.6 10.8a15 15 0 0 0 6.6 6.6l2.2-2.2a1 1 0 0 1 1-.25 11.4 11.4 0 0 0 3.6.58 1 1 0 0 1 1 1V20a1 1 0 0 1-1 1A17 17 0 0 1 3 4a1 1 0 0 1 1-1h3.5a1 1 0 0 1 1 1 11.4 11.4 0 0 0 .57 3.57 1 1 0 0 1-.25 1z" /></svg>
        <strong>{title}</strong>{!call.missed && <span>{length}</span>}<Icon name="chevron" size={16} class="to-right" />
      </button>
      {open && <Sheet title={title} close={() => setOpen(false)} small>
        <p class="t-secondary">{call.direction === "incoming" ? "Incoming" : "Outgoing"} · {formatFull(endedAt)}</p>
        <p>{call.summary || "No summary available."}</p>
      </Sheet>}
    </div>
  );
}

function Action({ event }: { event: Event }) {
  const [open, setOpen] = useState(false);
  return (
    <div class="action-row">
      <button type="button" aria-expanded={open} onClick={() => setOpen(true)}>{event.label}</button>
      {open && <Sheet title={event.label} close={() => setOpen(false)} small>
        <p class="t-secondary">{formatFull(event.ts)}</p>
        <p class="plain">{event.detail}</p>
      </Sheet>}
    </div>
  );
}
