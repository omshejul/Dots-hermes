import type { ComponentChildren } from "preact";
import { useEffect, useMemo, useState } from "preact/hooks";
import { dayLabel, formatFull } from "../src/chat/format";
import { Icon } from "../src/chat/icons";
import { Appearance, PageSwitch, Portrait, Search, Thread, useDark, useSaved, useSetting } from "./common";

interface Message { id: string; role: "user" | "agent"; ts: number; kind: string; text: string; caption: string; url: string }
interface Page { messages: Message[]; more: boolean }

const PEOPLE = { shruti: { name: "Shruti", role: "owner" }, om: { name: "Om", role: "friend" } } as const;
type Person = keyof typeof PEOPLE;
const LABELS: Record<string, string> = { reel: "Reel", post: "Post", story: "Story", image: "Photo", video: "Video", audio: "Voice message", share: "Link" };

const chosen = () => {
  const id = location.hash.slice(1);
  return id in PEOPLE ? id as Person : null;
};

export function Instagram() {
  const [person, setPerson] = useState(chosen);
  const [theme, setTheme] = useSetting("theme", "device");
  const [look, setLook] = useState(false);
  useDark(theme);
  useEffect(() => {
    const change = () => setPerson(chosen());
    window.addEventListener("hashchange", change);
    return () => window.removeEventListener("hashchange", change);
  }, []);
  const current = person ?? "shruti";
  return (
    <main class={`chat ig-page${person ? " has-chat" : ""}`}>
      <aside class="ig-list">
        <div class="ig-top">
          <PageSwitch page="instagram" />
          <button type="button" class="icon-btn" aria-label="Appearance" title="Appearance" onClick={() => setLook(true)}><Icon name="more" size={18} /></button>
        </div>
        <h1>Messages</h1>
        {(Object.keys(PEOPLE) as Person[]).map((id) => <Preview key={id} id={id} current={id === current} />)}
      </aside>
      <Conversation key={current} person={PEOPLE[current]} />
      {look && <Appearance theme={theme} setTheme={setTheme} close={() => setLook(false)} />}
    </main>
  );
}

function summary(m: Message) {
  if (m.kind === "reaction") return `Reacted ${m.text}`;
  const label = m.kind === "text" ? "" : LABELS[m.kind] ?? "";
  return words(m) || (label ? `Sent a ${label.toLowerCase()}` : m.url);
}

function Preview({ id, current }: { id: Person; current: boolean }) {
  const { name, role } = PEOPLE[id];
  const { data, error } = useSaved<Page>(`/chats/api/instagram/${role}`);
  const last = data?.messages.at(-1);
  return (
    <a class="ig-preview" href={"#" + id} aria-current={current ? "true" : undefined}>
      <Portrait size={56} />
      <span><strong>{name} and Menaka</strong>
        <span>{last ? `${last.role === "user" ? name : "Menaka"}: ${summary(last)}` : data ? "No messages yet" : error ? "Unavailable" : "Loading…"}</span></span>
    </a>
  );
}

const HOUR = 3_600_000;

function Conversation({ person }: { person: typeof PEOPLE[Person] }) {
  const saved = useSaved<Page>(`/chats/api/instagram/${person.role}`);
  const [searching, setSearching] = useState(false);
  const [target, setTarget] = useState<string | null>(null);
  const messages = saved.data?.messages ?? [];
  const rows = useMemo(() => messages.map((m, i) => {
    const joins = (other?: Message) => !!other && other.role === m.role && other.kind !== "reaction" && m.kind !== "reaction" &&
      Math.abs(other.ts - m.ts) < HOUR;
    const before = messages[i - 1];
    return { m, first: !joins(before), last: !joins(messages[i + 1]), stamp: !before || m.ts - before.ts >= HOUR };
  }), [saved.data]);
  return (
    <section class="ig-chat" aria-label={`${person.name} and Menaka`}>
      <header class="ig-header">
        <a class="icon-btn ig-back" href="#" aria-label="All chats"><Icon name="chevron" size={22} /></a>
        <Portrait size={44} />
        <h2>Menaka<span>{person.name}’s chat</span></h2>
        <button type="button" class="icon-btn" aria-label="Search" title="Search" onClick={() => setSearching(true)}><Icon name="search" size={19} /></button>
      </header>
      <Thread saved={saved} version={rows} target={target} clearTarget={() => setTarget(null)}>
        {saved.data && !messages.length && <p class="thread-empty">No messages yet</p>}
        {rows.map(({ m, first, last, stamp }) => (
          <div key={m.role + m.id}>
            {stamp && <div class="ig-stamp">{dayLabel(m.ts)}</div>}
            {m.kind === "reaction"
              ? <div class="ig-reaction" data-id={m.id} tabIndex={-1}>{m.role === "user" ? person.name : "Menaka"} reacted {m.text}</div>
              : <div class={`ig-row from-${m.role}${first ? " is-first" : ""}${last ? " is-last" : ""}`} data-id={m.id} tabIndex={-1} title={formatFull(m.ts)}>
                {m.role === "agent" && <span class="ig-face">{last && <Portrait size={28} />}</span>}
                <div class="ig-content"><Share message={m} role={person.role} />{words(m) && <div class="ig-bubble">{linked(words(m))}</div>}</div>
              </div>}
          </div>
        ))}
      </Thread>
      {searching && <Search saved={saved} person={person.name} jump={setTarget} close={() => setSearching(false)}
        hits={() => messages.map((m) => ({ id: m.id, role: m.role, ts: m.ts, text: [summary(m), m.caption].filter(Boolean).join(" · ") }))} />}
    </section>
  );
}

/** Their own words. A shared link already has its card. */
const words = (m: Message) => (m.url ? m.text.replace(m.url, "") : m.text).trim();

const web = (url: string) => {
  try {
    const parsed = new URL(url);
    return /^https?:$/.test(parsed.protocol) ? parsed : null;
  } catch {
    return null;
  }
};

/** Media is not saved. The server fetches the post's public preview without an account, and the picture opens the original. */
function Share({ message: { id, kind, url, caption }, role }: { message: Message; role: string }) {
  const [open, setOpen] = useState(false);
  const [missing, setMissing] = useState(false);
  if (!url && (kind === "text" || !(kind in LABELS))) return null;
  const link = web(url);
  const instagram = !!link && /(?:^|\.)instagram\.com$/.test(link.hostname);
  const title = kind === "text" ? "Link" : LABELS[kind] ?? "Link";
  const long = caption.length > 140 || caption.split("\n").length > 3;
  return (
    <div class="ig-share">
      {link && instagram && !missing && /\/(?:reels?|p|tv)\//.test(link.pathname) &&
        <a class="ig-picture" href={link.href} target="_blank" rel="noopener noreferrer" aria-label={`Open ${title.toLowerCase()} on Instagram`}>
          <img src={`/chats/preview/${role}/${encodeURIComponent(id)}`} alt="" loading="lazy" onError={() => setMissing(true)} />
          {kind !== "post" && <span><Icon name="play" size={26} /></span>}
        </a>}
      <div class="ig-share-title">
        <span class="ig-share-icon"><Icon name={{ reel: "play", video: "play", audio: "audio", image: "image", post: "image", story: "image" }[kind] ?? "web"} size={18} /></span>
        <span><strong>{title}</strong>{link
          ? <a href={link.href} target="_blank" rel="noopener noreferrer">{instagram ? "Open on Instagram" : link.hostname}</a>
          : <small>Not saved here. Open Instagram to see it.</small>}</span>
      </div>
      {caption && <p class={open ? "" : "is-short"}>{caption}</p>}
      {long && <button type="button" aria-expanded={open} onClick={() => setOpen(!open)}>{open ? "Show less" : "Show more"}</button>}
    </div>
  );
}

function linked(text: string): ComponentChildren {
  return text.split(/(https?:\/\/[^\s<>"]+)/).map((part, i) => {
    const link = i % 2 ? web(part) : null;
    return link ? <a key={i} href={link.href} target="_blank" rel="noopener noreferrer">{part}</a> : part;
  });
}
