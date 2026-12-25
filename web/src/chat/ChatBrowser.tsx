import type { ComponentChildren } from "preact";
import { useLayoutEffect, useMemo, useRef, useState } from "preact/hooks";
import type { GatewayClient } from "../gateway/GatewayClient";
import type { ChatMessage, GatewaySnapshot } from "../gateway/model";
import { a } from "./actionStrings";
import { useAttachment } from "./Bubbles";
import { dayLabel, formatSize } from "./format";
import { Icon } from "./icons";
import { mediaType, searchMessages, type Section } from "./navigation";
import { t } from "./strings";

export function Sheet({ title, children, close, small }: {
  title: string; children: ComponentChildren; close: () => void; small?: boolean;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  useLayoutEffect(() => {
    const dialog = ref.current!;
    dialog.showModal();
    return () => dialog.close();
  }, []);

  return (
    <dialog class={`chat-sheet${small ? " is-small" : ""}`} ref={ref} aria-label={title}
      onCancel={(e) => { e.preventDefault(); close(); }}
      onClick={(e) => { if (e.target === e.currentTarget) close(); }}>
      <div class="sheet-inner">
        <div class="sheet-top">
          <strong class="t-title">{title}</strong>
          <button type="button" class="icon-btn" aria-label={t.close} onClick={close}><Icon name="close" /></button>
        </div>
        {children}
      </div>
    </dialog>
  );
}

const sections: Section[] = ["messages", "media", "links", "files", "pinned", "starred"];

export function ChatBrowser({ snapshot, client, initial, jump, close, name }: {
  snapshot: GatewaySnapshot; client: GatewayClient; initial: Section; jump: (id: string) => void; close: () => void; name: string;
}) {
  const [section, setSection] = useState(initial);
  const [keyword, setKeyword] = useState("");
  const [date, setDate] = useState("");
  const list = useRef<HTMLDivElement>(null);
  const results = useMemo(() => searchMessages(snapshot.messages, snapshot.marks, section, keyword, date),
    [snapshot.messages, snapshot.marks, section, keyword, date]);
  const [scanning, setScanning] = useState<number | null>(null);
  const online = snapshot.status === "online";

  useLayoutEffect(() => {
    setScanning(null);
    if (list.current) list.current.scrollTop = 0;
  }, [section, keyword, date]);

  // An explicit search continues until the next matching page. It can be cancelled at any time.
  useLayoutEffect(() => {
    if (scanning == null) return;
    if (results.length > scanning) {
      list.current?.querySelectorAll<HTMLButtonElement>(".browse-jump")[scanning]?.focus();
      setScanning(null);
    } else if (!snapshot.hasMore || !online) setScanning(null);
    else if (!snapshot.loadingOlder) client.loadOlder();
  }, [scanning, results, snapshot.hasMore, snapshot.loadingOlder, online]);

  return (
    <Sheet title={a.browse} close={close}>
      <div class="browse-controls">
        <input autoFocus type="search" autoComplete="off" placeholder={a.keyword} aria-label={a.browse} value={keyword}
          onInput={(e) => setKeyword(e.currentTarget.value)} />
        <input type="date" aria-label={a.date} title={a.date} value={date} onInput={(e) => setDate(e.currentTarget.value)} />
        {(date || keyword) && <button type="button" class="bare" aria-label={a.reset} title={a.reset}
          onClick={() => { setDate(""); setKeyword(""); }}><Icon name="xCircle" /></button>}
      </div>
      <div class="browse-tabs">
        {sections.map((s) => <button key={s} type="button" aria-pressed={s === section} onClick={() => setSection(s)}>{a[s]}</button>)}
      </div>
      <div class={`browse-results${section === "media" ? " media-grid" : ""}`} ref={list}>
        {results.length === 0 && <p class="browse-empty" role="status">{snapshot.loadingOlder ? t.loadingOlder : a.noResults}</p>}
        {results.map(({ message, text, links }) => (
          <div class="browse-item" key={message.key}>
            <button type="button" class="browse-jump" onClick={() => jump(message.id!)} title={a.jump}>
              <span class="t-body-sm">
                {message.group && `${t.group} · `}{message.role === "user" ? a.you : message.speaker || name} · {dayLabel(message.ts)}
                {message.size ? ` · ${formatSize(message.size)}` : ""}
              </span>
              <span class="browse-summary">{text}</span>
            </button>
            {links.map((url) => <a key={url} href={url} target="_blank" rel="noopener noreferrer" dir="ltr">{url}</a>)}
            {(section === "media" || section === "files") && <SharedItem client={client} message={message} />}
          </div>
        ))}
      </div>
      {snapshot.hasMore && <button type="button" class="btn btn-secondary browse-older" disabled={!online}
        onClick={() => setScanning(scanning == null ? results.length : null)}>
        {!online ? t.offline : scanning == null ? a.earlier : t.stop}
      </button>}
    </Sheet>
  );
}

function SharedItem({ client, message }: { client: GatewayClient; message: ChatMessage }) {
  const { state, load } = useAttachment(client, message, message.kind === "voice" ? "audio" : "file");
  const [src, setSrc] = useState("");
  const [failed, setFailed] = useState(false);
  const media = mediaType(message);
  const name = message.name || (message.kind === "voice" ? t.voice : t.file);

  async function open(download: boolean) {
    const href = await load();
    if (!href) return;
    if (!download) return setSrc(href);
    const link = document.createElement("a");
    link.href = href;
    link.download = name;
    link.rel = "noopener";
    link.click();
  }

  return (
    <div class="shared-item">
      {media && !src && <button type="button" class="bare" disabled={state === "loading"} onClick={() => open(false)}>
        <Icon name={media === "image" ? "image" : "play"} />{a.preview}
      </button>}
      <button type="button" class="bare" disabled={state === "loading"} onClick={() => open(true)}>
        <Icon name="download" />{t.download}
      </button>
      {state === "loading" && <span class="spinner" />}
      {(state === "error" || failed) && <span role="status">{t.unavailable}</span>}
      {src && !failed && (media === "image" ? <img src={src} alt={name} onError={() => setFailed(true)} />
        : media === "audio" ? <audio controls src={src} onError={() => setFailed(true)} />
          : <video controls playsInline src={src} onError={() => setFailed(true)} />)}
    </div>
  );
}
