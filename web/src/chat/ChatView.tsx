import type { Ref } from "preact";
import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "preact/hooks";
import { ClayDot, type DotMood } from "../dot/ClayDot";
import { paletteStyle } from "../dot/palettes";
import type { GatewayClient } from "../gateway/GatewayClient";
import { MAIN_CHAT, type GatewaySnapshot } from "../gateway/model";
import { useGateway } from "../gateway/registry";
import type { AccessoryId, PaletteId, SpeciesId, WebAgent } from "../types";
import { captionFits, validFile, type Draft, type Reply } from "../gateway/composition";
import { a } from "./actionStrings";
import { TypingBubble } from "./Bubbles";
import { ChatBrowser } from "./ChatBrowser";
import { ActionRow, SelectionBar, type ChatActions } from "./MessageActions";
import type { Section } from "./navigation";
import { dayLabel, formatSize } from "./format";
import { Icon } from "./icons";
import { DraftPreview, LinkPreviewToggle, PreviewSettings } from "./rich/LinkCards";
import { buildChatRows } from "./rows";
import { t } from "./strings";
import { ToolTrail } from "./ToolTrail";
import "./actions.css";

/** Humeur de la mascotte selon l'activité (ChatScreen.kt `toMood`), endormie hors ligne. */
function moodOf(s: GatewaySnapshot): DotMood {
  if (s.status !== "online") return "sleeping";
  if (s.activity === "thinking") return "thinking";
  if (s.activity === "typing") return "talking";
  return "idle";
}

function statusLabel(s: GatewaySnapshot): string {
  if (s.status === "connecting") return t.connecting;
  if (s.status === "offline") return t.offline;
  if (s.activity === "thinking") return t.thinking;
  if (s.activity === "typing") return t.typing;
  return t.online;
}

/** Nom et mascotte d'un dot : le principal (apparence choisie dans l'app) ou un sous-dot. */
export interface DotLook {
  chat: string;
  name: string;
  species: SpeciesId;
  palette: PaletteId;
  accessory: AccessoryId;
}

function looksOf(agent: WebAgent, snapshot: GatewaySnapshot): DotLook[] {
  const main: DotLook = {
    chat: MAIN_CHAT,
    name: agent.name || snapshot.serverName || "Hermes",
    species: agent.species,
    palette: agent.palette,
    accessory: agent.accessory,
  };
  return [main, ...snapshot.dots.map((d) => ({ chat: d.id, name: d.name, species: d.species, palette: d.palette, accessory: d.accessory }))];
}

/**
 * La conversation ouverte d'un agent : en-tête (posé sur le fil, en dégradé du blanc vers le
 * transparent, comme l'app), fil et champ de saisie, teintés par la palette du dot ouvert.
 */
export function ChatView({ agent, client }: { agent: WebAgent; client: GatewayClient }) {
  const snapshot = useGateway(client)!;
  const looks = looksOf(agent, snapshot);
  const look = looks.find((l) => l.chat === snapshot.activeChat) ?? looks[0];
  return <Conversation key={`${look.chat}:${snapshot.cleared}`} {...{ client, snapshot, look, looks }} />;
}

function Conversation({ client, snapshot, look, looks }: {
  client: GatewayClient; snapshot: GatewaySnapshot; look: DotLook; looks: DotLook[];
}) {
  const [section, browse] = useState<Section | null>(null);
  const [requested, setRequested] = useState<Set<string>>(new Set());
  const selected = useMemo(() => new Set(snapshot.messages.flatMap((m) => m.id && requested.has(m.id) ? [m.id] : [])),
    [requested, snapshot.messages]);
  const [target, setTarget] = useState<string | null>(null);
  const [chosen, setReply] = useState(() => client.getDraft().reply);
  const reply = client.current(chosen);
  function changeReply(next?: Reply) {
    client.setDraft({ ...client.getDraft(), reply: next });
    setReply(next);
  }
  const deselect = () => setRequested(new Set());
  const actions: ChatActions = {
    selected,
    select(id) {
      const next = new Set(selected);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      setRequested(next);
    },
    reply: (id, quote) => changeReply({ id, quote }),
    jump(id) {
      browse(null);
      setTarget(id);
    },
  };
  useEffect(() => {
    if (!selected.size) return;
    const escape = (e: KeyboardEvent) => { if (e.key === "Escape") deselect(); };
    window.addEventListener("keydown", escape);
    return () => window.removeEventListener("keydown", escape);
  }, [selected.size]);
  const header = useRef<HTMLElement>(null);
  const [headerHeight, setHeaderHeight] = useState(0);

  // Le fil passe sous l'en-tête : il commence juste en dessous, quelle que soit sa hauteur
  // (le sélecteur de dots l'agrandit).
  useLayoutEffect(() => {
    const el = header.current;
    if (!el) return;
    const measure = () => setHeaderHeight(el.offsetHeight);
    measure();
    if (typeof ResizeObserver === "undefined") return;
    const observer = new ResizeObserver(measure);
    observer.observe(el);
    return () => observer.disconnect();
  }, []);

  return (
    <section class="chat" style={{ ...paletteStyle(look.palette), "--header-h": `${headerHeight}px` }}>
      <PreviewSettings client={client} online={snapshot.status === "online"}>
        <ChatHeader headerRef={header} {...{ look, looks, client, snapshot, browse }} />
        <Thread {...{ client, snapshot, look, actions, target }} clearTarget={() => setTarget(null)} />
        {selected.size ? <SelectionBar {...{ selected, client, snapshot }} close={deselect} /> :
          <Composer client={client} reply={reply} clearReply={() => changeReply()} name={look.name} />}
        {section && <ChatBrowser initial={section} {...{ client, snapshot }} name={look.name} jump={actions.jump} close={() => browse(null)} />}
      </PreviewSettings>
    </section>
  );
}

function ChatHeader({
  headerRef,
  browse,
  look,
  looks,
  client,
  snapshot,
}: {
  headerRef: Ref<HTMLElement>;
  browse: (section: Section) => void;
  look: DotLook;
  looks: DotLook[];
  client: GatewayClient;
  snapshot: GatewaySnapshot;
}) {
  const [menuOpen, setMenuOpen] = useState(false);
  const busy = snapshot.status === "online" && snapshot.activity !== "idle";

  useEffect(() => {
    if (!menuOpen) return;
    const close = () => setMenuOpen(false);
    const escape = (e: KeyboardEvent) => { if (e.key === "Escape") close(); };
    window.addEventListener("click", close);
    window.addEventListener("keydown", escape);
    return () => {
      window.removeEventListener("click", close);
      window.removeEventListener("keydown", escape);
    };
  }, [menuOpen]);

  return (
    <header class="chat-header" ref={headerRef}>
      <div class="chat-header-side">
        <button class="icon-btn" type="button" aria-label={a.browse} title={a.browse} onClick={() => browse("messages")}>
          <Icon name="search" size={19} />
        </button>
        {snapshot.marks.pin.size > 0 && <button class="bare pinned-count" type="button" title={a.pinned}
          aria-label={a.pinned} onClick={() => browse("pinned")}><Icon name="pin" />{snapshot.marks.pin.size}</button>}
      </div>
      <div class="chat-identity">
        <ClayDot species={look.species} palette={look.palette} accessory={look.accessory} mood={moodOf(snapshot)} size={56} />
        <div class="chat-name t-title-sm">{look.name}</div>
        <div class={`chat-status is-${snapshot.status}${busy ? " is-busy" : ""}`} aria-live="polite">
          {statusLabel(snapshot)}
        </div>
      </div>
      <div class="chat-header-side is-end">
        {busy && (
          <button type="button" class="stop-btn" onClick={() => client.stop()}>
            <Icon name="stop" size={12} />
            {t.stop}
          </button>
        )}
        <div class="menu-anchor">
          <button
            type="button"
            class="icon-btn"
            aria-label={t.more}
            aria-expanded={menuOpen}
            onClick={(e) => {
              e.stopPropagation();
              setMenuOpen(!menuOpen);
            }}
          >
            <Icon name="more" size={18} />
          </button>
          {menuOpen && (
            <div class="menu" role="menu">
              <LinkPreviewToggle />
              {(["media", "links", "files", "pinned", "starred"] as const).map((section) =>
                <button type="button" role="menuitem" key={section} class="menu-item" onClick={() => { setMenuOpen(false); browse(section); }}>
                  <Icon name={{ media: "image", links: "web", files: "read", pinned: "pin", starred: "star" }[section]} />
                  {a[section]}
                </button>)}

              <button
                type="button"
                role="menuitem"
                class="menu-item is-danger"
                onClick={() => {
                  if (window.confirm(t.logoutConfirm(looks[0].name))) client.logout();
                }}
              >
                <Icon name="logout" size={16} />
                {t.logout}
              </button>
            </div>
          )}
        </div>
      </div>
      {looks.length > 1 && <DotSwitcher looks={looks} client={client} snapshot={snapshot} />}
    </header>
  );
}

/**
 * Sélecteur des dots de l'agent : le principal puis ses sous-dots, chacun avec sa mascotte, une
 * pastille de non lus et un point quand il travaille. Sur l'app, on balaie la mascotte ; ici, on clique.
 */
function DotSwitcher({ looks, client, snapshot }: { looks: DotLook[]; client: GatewayClient; snapshot: GatewaySnapshot }) {
  return (
    <nav class="dot-switcher" aria-label={t.dots}>
      {looks.map((l) => {
        const selected = l.chat === snapshot.activeChat;
        const info = snapshot.chats[l.chat];
        const unread = selected ? 0 : info?.unread ?? 0;
        const busy = snapshot.status === "online" && (info?.activity ?? "idle") !== "idle";
        return (
          <button
            key={l.chat}
            type="button"
            class={`dot-chip${selected ? " is-selected" : ""}`}
            style={paletteStyle(l.palette)}
            aria-current={selected ? "true" : undefined}
            title={l.name}
            onClick={() => client.selectChat(l.chat)}
          >
            <ClayDot species={l.species} palette={l.palette} accessory={l.accessory} mood={busy ? "thinking" : "idle"} size={26} shadow={false} />
            <span class="dot-chip-name">{l.name}</span>
            {busy && <span class="dot-chip-busy" aria-label={t.thinking} />}
            {unread > 0 && <span class="dot-chip-unread">{unread > 99 ? "99+" : unread}</span>}
          </button>
        );
      })}
    </nav>
  );
}

/** Distance du bas en dessous de laquelle le fil suit les nouveaux messages. */
const STICK_PX = 80;
/** Distance du haut à partir de laquelle on demande la page précédente. */
const PREFETCH_PX = 400;

function Thread({ client, snapshot, look, actions, target, clearTarget }: {
  client: GatewayClient; snapshot: GatewaySnapshot; look: DotLook; actions: ChatActions;
  target: string | null; clearTarget: () => void;
}) {
  const [missing, setMissing] = useState(false);
  const [away, setAway] = useState(false);
  const byId = useMemo(() => new Map(snapshot.messages.map((m) => [m.id, m])), [snapshot.messages]);
  const scroller = useRef<HTMLDivElement>(null);
  const stick = useRef(true);
  const firstKey = useRef<string | undefined>(undefined);
  const rows = useMemo(
    () => buildChatRows(snapshot.messages, snapshot.tools, snapshot.status === "online" ? snapshot.activity : "idle"),
    [snapshot.messages, snapshot.tools, snapshot.activity, snapshot.status],
  );

  // Lu pendant le rendu, donc AVANT que le DOM change : hauteur et position d'avant la mise à jour,
  // pour garder le même message sous les yeux quand une page plus ancienne s'insère en tête.
  const before = scroller.current ? { height: scroller.current.scrollHeight, top: scroller.current.scrollTop } : null;

  useLayoutEffect(() => {
    const el = scroller.current;
    if (!el) return;
    const first = snapshot.messages[0]?.key;
    const prepended =
      before && firstKey.current && first !== firstKey.current && snapshot.messages.some((m) => m.key === firstKey.current);
    if (prepended) {
      el.scrollTop = before.top + (el.scrollHeight - before.height);
    } else if (stick.current) {
      el.scrollTop = el.scrollHeight;
    }
    firstKey.current = first;
    maybeLoadOlder();
  }, [rows, snapshot.loadingOlder, snapshot.hasMore]);

  // Le champ de saisie grandit, la fenêtre change de taille : on reste collé en bas si on y était.
  useEffect(() => {
    const el = scroller.current;
    if (!el || typeof ResizeObserver === "undefined") return;
    const observer = new ResizeObserver(() => {
      if (stick.current) el.scrollTop = el.scrollHeight;
    });
    observer.observe(el);
    if (el.firstElementChild) observer.observe(el.firstElementChild);
    return () => observer.disconnect();
  }, []);

  // Message envoyé : on redescend, même si l'on lisait plus haut.
  useEffect(() => {
    const last = snapshot.messages[snapshot.messages.length - 1];
    if (last?.role === "user" && last.id == null) {
      stick.current = true;
      const el = scroller.current;
      if (el) el.scrollTop = el.scrollHeight;
    }
  }, [snapshot.messages.at(-1)?.key]);

  function maybeLoadOlder() {
    const el = scroller.current;
    if (el && el.scrollTop < PREFETCH_PX && snapshot.hasMore && !snapshot.loadingOlder) client.loadOlder();
  }

  function onScroll() {
    const el = scroller.current!;
    stick.current = el.scrollHeight - el.scrollTop - el.clientHeight < STICK_PX;
    setAway(el.scrollHeight - el.scrollTop - el.clientHeight > el.clientHeight);
    maybeLoadOlder();
  }

  useLayoutEffect(() => {
    const el = scroller.current;
    if (!target || !el) return;
    setMissing(false);
    const node = Array.from(el.querySelectorAll<HTMLElement>("[data-message-id]"))
      .find((row) => row.dataset.messageId === target);
    if (node) {
      stick.current = false;
      node.scrollIntoView({ block: "center" });
      node.focus({ preventScroll: true });
      el.querySelector(".is-jump")?.classList.remove("is-jump");
      node.classList.add("is-jump");
      clearTarget();
    } else if (snapshot.hasMore && snapshot.status === "online") {
      if (!snapshot.loadingOlder) client.loadOlder();
    } else {
      setMissing(true);
      clearTarget();
    }
  }, [target, rows, snapshot.loadingOlder, snapshot.hasMore, snapshot.status]);

  return (
    <>
    <div class="thread" ref={scroller} onScroll={onScroll}>
      <div class="thread-inner">
        {!snapshot.loaded ? (
          <div class="thread-loading">
            <span class="spinner" />
          </div>
        ) : snapshot.messages.length === 0 ? (
          <div class="thread-empty">
            <ClayDot species={look.species} palette={look.palette} accessory={look.accessory} mood="happy" size={96} shadow />
            <div class="t-title">{t.empty(look.name)}</div>
          </div>
        ) : (
          <>
            <div class="thread-top">
              {snapshot.loadingOlder ? (
                <span class="spinner" aria-label={t.loadingOlder} />
              ) : (
                !snapshot.hasMore && <span class="t-label-sm t-secondary">{t.chatStart}</span>
              )}
            </div>
            {rows.map((row) => {
              switch (row.type) {
                case "day":
                  return (
                    <div key={row.key} class="day-separator t-label-sm">
                      {dayLabel(row.ts)}
                    </div>
                  );
                case "tools":
                  return <ToolTrail key={row.key} calls={row.calls} />;
                case "typing":
                  return <TypingBubble key={row.key} />;
                default:
                  return <ActionRow key={row.key} {...{ row, client, snapshot, actions }}
                    original={row.message.replyTo ? byId.get(row.message.replyTo) : undefined} />;
              }
            })}
          </>
        )}
      </div>
    </div>
    {(target || missing || away) && <div class="thread-navigation">
      {target || missing ? <div role="status">
        {missing ? a.missing : t.loadingOlder}
        <button class="bare" type="button" aria-label={t.close} onClick={() => { setMissing(false); clearTarget(); }}>
          <Icon name="close" />
        </button>
      </div> : <button class="icon-btn" type="button" title={a.newest} aria-label={a.newest}
        onClick={() => { stick.current = true; scroller.current!.scrollTop = scroller.current!.scrollHeight; }}>
        <Icon name="chevron" size={20} />
      </button>}
    </div>}
    </>
  );
}

function Composer({ client, name, reply, clearReply }: {
  client: GatewayClient; name: string; reply?: Reply; clearReply: () => void;
}) {
  // Keep keystrokes local so typing doesn't redraw every loaded message.
  const [fields, setFields] = useState(() => client.getDraft());
  const draft = { ...fields, reply };
  function update(next: Draft) {
    client.setDraft(next);
    setFields(next);
  }
  const fileInput = useRef<HTMLInputElement>(null);
  const field = useRef<HTMLTextAreaElement>(null);
  const [invalid, setInvalid] = useState(false);
  const tooLong = draft.file && !captionFits(draft);
  const ready = !invalid && !tooLong && !!(draft.text.trim() || draft.file);

  useLayoutEffect(() => {
    const el = field.current;
    if (!el) return;
    el.style.height = "auto";
    el.style.height = `${Math.min(el.scrollHeight, 180)}px`;
  }, [draft.text]);

  useEffect(() => {
    if (draft.reply || window.matchMedia("(pointer: fine)").matches) field.current?.focus();
  }, [draft.reply]);

  function attach(file: File) {
    setInvalid(!validFile(file));
    update({ ...draft, file: validFile(file) ? file : undefined });
    field.current?.focus();
  }

  function submit() {
    if (!ready || !client.send(draft)) return;
    setInvalid(false);
    update({ text: "" });
    clearReply();
  }

  return (
    <div class="composer-zone">
      <DraftPreview text={draft.text} />
      {draft.reply && <div class="compose-extra">
        <Icon name="reply" /><span>{draft.reply.quote}</span>
        <button class="bare" type="button" aria-label={a.cancelReply} onClick={clearReply}>
          <Icon name="close" />
        </button>
      </div>}
      {draft.file && <div class="compose-extra">
        <Icon name="read" /><span>{draft.file.name}</span>{formatSize(draft.file.size)}
        <button class="bare" type="button" aria-label={a.removeFile} onClick={() => update({ ...draft, file: undefined })}>
          <Icon name="close" />
        </button>
      </div>}
      {(invalid || tooLong) && <div role="alert" class="compose-extra">
        <span>{invalid ? a.invalidFile : a.longCaption}</span>
        {invalid && <button class="bare" type="button" aria-label={t.close} onClick={() => setInvalid(false)}><Icon name="close" /></button>}
      </div>}
      <form class="composer" onSubmit={(e) => { e.preventDefault(); submit(); }}>
        <input hidden type="file" ref={fileInput} onChange={(e) => {
          const file = e.currentTarget.files?.[0];
          e.currentTarget.value = "";
          if (file) attach(file);
        }} />
        <button type="button" class="composer-plus" title={t.attach} aria-label={t.attach}
          onClick={() => fileInput.current?.click()}>
          <Icon name="plus" size={20} />
        </button>
        <div class="composer-field">
          <textarea
            ref={field}
            rows={1}
            value={draft.text}
            placeholder={t.placeholder(name)}
            aria-label={t.placeholder(name)}
            onInput={(e) => update({ ...draft, text: e.currentTarget.value })}
            onKeyDown={(e) => {
              if (e.key === "Enter" && !e.shiftKey && !e.isComposing) {
                e.preventDefault();
                submit();
              }
            }}
          />
          <button type="submit" class={`composer-send${ready ? " is-ready" : ""}`} disabled={!ready} aria-label={t.send}>
            <Icon name="arrowUp" size={18} />
          </button>
        </div>
      </form>
    </div>
  );
}
