import type { ComponentChildren } from "preact";
import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "preact/hooks";
import { Sheet } from "../src/chat/ChatBrowser";
import { formatFull } from "../src/chat/format";
import { Icon } from "../src/chat/icons";
import portrait from "./menaka.png";

const PAGE = 200;
const EVERYTHING = 1_000_000;
const REFRESH_MS = 4000;

export interface Saved<T> {
  data: T | null;
  error: string;
  loading: boolean;
  older: () => void;
  everything: () => void;
}

/** Reads the newest messages and checks for changes while the tab is visible. It never writes. */
export function useSaved<T extends { more: boolean }>(url: string): Saved<T> {
  const [limit, setLimit] = useState(PAGE);
  const [result, setResult] = useState<{ data: T; limit: number } | null>(null);
  const [error, setError] = useState("");
  useEffect(() => {
    let stopped = false;
    let timer = 0;
    let seen = "";
    async function check() {
      window.clearTimeout(timer);
      if (document.hidden) return;
      try {
        const response = await fetch(`${url}?limit=${limit}`, { headers: { "X-Seen": seen }, signal: AbortSignal.timeout(20_000) });
        if (stopped) return;
        if (response.status === 200) {
          const data = await response.json();
          if (stopped) return;
          seen = response.headers.get("X-Version") ?? "";
          setResult({ data, limit });
        }
        setError(response.ok ? "" : response.status === 403 ? "This tab’s link has expired. Open the link printed by the SSH command."
          : "Saved chats are unavailable right now. Retrying.");
      } catch {
        if (!stopped) setError("Connection lost. Reconnecting while the SSH command is running.");
      }
      if (!stopped) timer = window.setTimeout(check, REFRESH_MS);
    }
    check();
    document.addEventListener("visibilitychange", check);
    return () => {
      stopped = true;
      window.clearTimeout(timer);
      document.removeEventListener("visibilitychange", check);
    };
  }, [url, limit]);
  return {
    data: result?.data ?? null, error, loading: !result || result.limit < limit,
    older: () => setLimit((n) => n + PAGE), everything: () => setLimit(EVERYTHING),
  };
}

/** Per-browser preference. The page works without storage. */
export function useSetting(key: string, fallback: string) {
  const [value, setValue] = useState(() => {
    try { return localStorage.getItem("viewer." + key) ?? fallback; } catch { return fallback; }
  });
  return [value, (next: string) => {
    setValue(next);
    try { localStorage.setItem("viewer." + key, next); } catch { /* storage disabled */ }
  }] as const;
}

export function useDark(theme: string) {
  const media = useMemo(() => window.matchMedia("(prefers-color-scheme: dark)"), []);
  const [device, setDevice] = useState(media.matches);
  useEffect(() => {
    const change = () => setDevice(media.matches);
    media.addEventListener("change", change);
    return () => media.removeEventListener("change", change);
  }, [media]);
  const dark = theme === "dark" || (theme !== "light" && device);
  useLayoutEffect(() => { document.documentElement.dataset.theme = dark ? "dark" : "light"; }, [dark]);
  return dark;
}

export const Portrait = ({ size }: { size: number }) =>
  <span class="portrait" style={{ width: size, height: size }}><img src={portrait} alt="" /></span>;

export function PageSwitch({ page }: { page: "app" | "instagram" }) {
  return (
    <nav class="page-switch" aria-label="Chats">
      <a href="/" aria-current={page === "app" ? "page" : undefined}>App</a>
      <a href="/instagram" aria-current={page === "instagram" ? "page" : undefined}>Instagram</a>
    </nav>
  );
}

export function Choice({ label, value, options, onChange }: {
  label: string; value: string; options: [string, string][]; onChange: (value: string) => void;
}) {
  return (
    <div class="choice" role="group" aria-label={label}>
      {options.map(([id, name]) =>
        <button type="button" key={id} aria-pressed={id === value} onClick={() => onChange(id)}>{name}</button>)}
    </div>
  );
}

export function Appearance({ theme, setTheme, close, children }: {
  theme: string; setTheme: (theme: string) => void; close: () => void; children?: ComponentChildren;
}) {
  return (
    <Sheet title="Appearance" close={close} small>
      <Choice label="Theme" value={theme} onChange={setTheme} options={[["device", "Device"], ["light", "Light"], ["dark", "Dark"]]} />
      {children}
    </Sheet>
  );
}

/** Scrolls like a phone chat: opens at the newest message and keeps your place when older ones load. */
export function Thread({ saved, version, target, clearTarget, children }: {
  saved: Saved<{ more: boolean }>; version: unknown; target: string | null; clearTarget: () => void; children: ComponentChildren;
}) {
  const scroller = useRef<HTMLDivElement>(null);
  const stick = useRef(true);
  const [away, setAway] = useState(false);

  // Read before the update changes the page: the message at the top of the screen and its position.
  const box = scroller.current;
  let anchor: { node: Element; top: number } | null = null;
  if (box && !stick.current) {
    const edge = box.getBoundingClientRect().top;
    const node = Array.from(box.querySelectorAll("[data-id]")).find((el) => el.getBoundingClientRect().bottom > edge);
    if (node) anchor = { node, top: node.getBoundingClientRect().top };
  }

  function older() {
    const el = scroller.current;
    if (el && el.scrollTop < 600 && saved.data?.more && !saved.loading) saved.older();
  }

  useLayoutEffect(() => {
    const el = scroller.current!;
    if (stick.current) el.scrollTop = el.scrollHeight;
    else if (anchor?.node.isConnected) el.scrollTop += anchor.node.getBoundingClientRect().top - anchor.top;
    older();
  }, [version]);

  useEffect(() => {
    const el = scroller.current!;
    const observer = new ResizeObserver(() => { if (stick.current) el.scrollTop = el.scrollHeight; });
    observer.observe(el);
    observer.observe(el.firstElementChild!);
    return () => observer.disconnect();
  }, []);

  useLayoutEffect(() => {
    if (!target) return;
    const node = Array.from(scroller.current!.querySelectorAll<HTMLElement>("[data-id]")).find((el) => el.dataset.id === target);
    if (!node) return;
    stick.current = false;
    node.scrollIntoView({ block: "center" });
    node.focus({ preventScroll: true });
    scroller.current!.querySelector(".is-found")?.classList.remove("is-found");
    node.classList.add("is-found");
    clearTarget();
  }, [target, version]);

  return (
    <>
      <div class="thread" ref={scroller} tabIndex={0} aria-label="Messages" onScroll={() => {
        const el = scroller.current!;
        const below = el.scrollHeight - el.scrollTop - el.clientHeight;
        stick.current = below < 80;
        setAway(below > el.clientHeight);
        older();
      }}>
        <div class="thread-inner">
          {!saved.data ? <div class="thread-loading">{saved.error ? <p role="alert">{saved.error}</p> : <span class="spinner" />}</div> : <>
            <div class="thread-top t-label-sm t-secondary">
              {saved.data.more ? <span class="spinner" /> : "Start of the saved conversation"}
            </div>
            {children}
          </>}
        </div>
      </div>
      <div class="view-only">
        {away && <button type="button" class="icon-btn newest" aria-label="Go to newest" title="Go to newest"
          onClick={() => { scroller.current!.scrollTop = scroller.current!.scrollHeight; }}><Icon name="chevron" size={20} /></button>}
        <span role="status">{saved.data && saved.error ? saved.error : "View only. Reply from your phone."}</span>
      </div>
    </>
  );
}

export interface Hit { id: string; role: "user" | "agent"; ts: number; text: string }

export function Search({ saved, hits, person, jump, close }: {
  saved: Saved<{ more: boolean }>; hits: () => Hit[]; person: string; jump: (id: string) => void; close: () => void;
}) {
  const [words, setWords] = useState("");
  const [who, setWho] = useState("all");
  useEffect(() => { if (saved.data?.more) saved.everything(); }, []);
  const all = useMemo(hits, [saved.data]);
  const needle = words.trim().toLocaleLowerCase();
  const found = useMemo(() => all.filter((hit) => (who === "all" || hit.role === who) && hit.text.trim() &&
    hit.text.toLocaleLowerCase().includes(needle)).reverse(), [all, who, needle]);
  const shown = found.slice(0, 200);
  return (
    <Sheet title="Search" close={close}>
      <div class="browse-controls">
        <input autoFocus type="search" autoComplete="off" placeholder="Search messages" aria-label="Search messages" value={words}
          onInput={(e) => setWords(e.currentTarget.value)} />
      </div>
      <Choice label="Sender" value={who} onChange={setWho} options={[["all", "Everyone"], ["user", person], ["agent", "Menaka"]]} />
      <div class="browse-results">
        {!found.length && <p class="browse-empty" role="status">{saved.loading ? "Loading all messages…" : "No messages found"}</p>}
        {shown.map((hit) => {
          const at = hit.text.toLocaleLowerCase().indexOf(needle);
          const start = Math.max(0, at - 45);
          return (
            <div class="browse-item" key={hit.id}>
              <button type="button" class="browse-jump" onClick={() => { jump(hit.id); close(); }}>
                <span class="t-body-sm">{hit.role === "user" ? person : "Menaka"} · {formatFull(hit.ts)}</span>
                <span class="browse-summary">{(start ? "…" : "") + hit.text.slice(start, start + 220)}</span>
              </button>
            </div>
          );
        })}
        {found.length > shown.length && <p class="browse-empty">Showing the newest 200 of {found.length}. Add a word to narrow it down.</p>}
      </div>
    </Sheet>
  );
}
