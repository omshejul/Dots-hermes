import { useState } from "preact/hooks";
import { canFollowUp, isRegular } from "../gateway/composition";
import type { GatewayClient } from "../gateway/GatewayClient";
import type { ChatMessage, GatewaySnapshot } from "../gateway/model";
import { a } from "./actionStrings";
import { MessageRow } from "./Bubbles";
import { Sheet } from "./ChatBrowser";
import { Icon } from "./icons";
import { excerpt, messageText, quotedText } from "./navigation";
import type { ChatRow } from "./rows";
import { t } from "./strings";

type Bubble = Extract<ChatRow, { type: "bubble" }>;

export interface ChatActions {
  selected: ReadonlySet<string>;
  select: (id: string) => void;
  jump: (id: string) => void;
  reply: (id: string, quote: string) => void;
}

export function ActionRow({ row, client, snapshot, actions, original }: {
  row: Bubble; client: GatewayClient; snapshot: GatewaySnapshot; actions: ChatActions; original?: ChatMessage;
}) {
  const [open, setOpen] = useState(false);
  const m = row.message;
  const regular = isRegular(m);
  const selected = regular && actions.selected.has(m.id);
  const selecting = actions.selected.size > 0;
  const online = snapshot.status === "online";
  const pinned = regular && snapshot.marks.pin.has(m.id);
  const starred = regular && snapshot.marks.star.has(m.id);
  const fromUser = m.role === "user";
  const quote = m.replyTo ? quotedText(m) : undefined;
  // Only hide the compatibility quote when there is an actual reply link.
  const display = quote ? { ...row, message: { ...m, text: m.text.replace(/^> [^\n]+(?:\n\n|$)/, "") } } : row;

  return (
    <div class={`message-line${fromUser ? " from-user" : ""}${selected ? " is-selected" : ""}`}
      data-message-id={m.id} tabIndex={-1}>
      {m.replyTo && (
        <button class="quoted" type="button" title={a.jump} disabled={selecting} onClick={() => actions.jump(m.replyTo!)}>
          <Icon name="reply" /><span>{original ? excerpt(original) : quote || a.original}</span>
        </button>
      )}
      <div class={`message-body${regular ? " with-actions" : ""}`}>
        <div class="message-content" inert={selecting}>
          <MessageRow row={display} client={client} online={online} />
        </div>
        {regular && !selecting && <button type="button" class="bare message-options" aria-label={a.actions}
          aria-haspopup="dialog" aria-expanded={open} onClick={() => setOpen(true)}>
          <Icon name="more" size={18} />
        </button>}
        {selecting && regular && <button type="button" class="select-message" aria-pressed={selected}
          aria-label={`${a.select} · ${excerpt(m)}`} onClick={() => actions.select(m.id)}>
          <span>{selected && <Icon name="check" />}</span>
        </button>}
      </div>
      {(pinned || starred || m.kind !== "text" || m.reactionFailed) &&
        <div class="row-flags">
          {pinned && <span title={a.pinned} aria-label={a.pinned}><Icon name="pin" size={14} /></span>}
          {starred && <span title={a.starred} aria-label={a.starred}><Icon name="star" size={14} /></span>}
          {m.kind !== "text" && [...new Set([m.reactions.agent, m.reactions.user])].filter(Boolean).join(" ")}
          {m.reactionFailed && <span role="status">{a.reactionFailed}</span>}
        </div>}
      {m.uploadFailed && <div class="upload-failure">
        <span role="status">{a.uploadFailed}</span>
        <button class="bare" type="button" disabled={!online} onClick={() => client.recoverFile(m.key, true)}>{a.retry}</button>
        <button class="bare" type="button" aria-label={a.discard} onClick={() => client.recoverFile(m.key, false)}><Icon name="close" /></button>
      </div>}
      {open && regular && <Sheet title={a.actions} close={() => setOpen(false)} small>
        <div class="message-choices" onClick={(e) => {
          if ((e.target as Element).closest("button")) setOpen(false);
        }}>
          <div class="reaction-picker">
            {["👍", "❤️", "😂", "😮", "😢", "🙏"].map((emoji) => (
              <button key={emoji} type="button" aria-pressed={m.reactions.user === emoji} disabled={!online}
                onClick={() => client.toggleReaction(m.key, emoji)}>{emoji}</button>
            ))}
            {m.reactions.user && <button type="button" disabled={!online} aria-label={a.removeReaction}
              onClick={() => client.toggleReaction(m.key, m.reactions.user!)}><Icon name="close" /></button>}
          </div>
          <button type="button" class="menu-item" onClick={() => actions.reply(m.id, excerpt(m))}><Icon name="reply" />{a.reply}</button>
          <button type="button" class="menu-item" onClick={() => client.toggleMark("pin", [m.id])}><Icon name="pin" />{pinned ? a.unpin : a.pin}</button>
          <button type="button" class="menu-item" onClick={() => client.toggleMark("star", [m.id])}><Icon name="star" />{starred ? a.unstar : a.star}</button>
          <button type="button" class="menu-item" onClick={() => actions.select(m.id)}><Icon name="checkCircle" />{a.select}</button>
          {canFollowUp(snapshot, m) && <>
            <button type="button" class="menu-item" onClick={() => client.followUp(m.key, "regenerate")}><Icon name="refresh" />{a.regenerate}</button>
            <button type="button" class="menu-item" onClick={() => client.followUp(m.key, "continue")}><Icon name="forward" />{a.continue}</button>
          </>}
        </div>
      </Sheet>}
    </div>
  );
}

export function SelectionBar({ selected, client, snapshot, close }: {
  selected: ReadonlySet<string>; client: GatewayClient; snapshot: GatewaySnapshot; close: () => void;
}) {
  const [error, setError] = useState(false);
  const messages = snapshot.messages.filter((m) => m.id && selected.has(m.id));
  const ids = messages.map((m) => m.id!);
  const pinned = ids.every((id) => snapshot.marks.pin.has(id));
  const starred = ids.every((id) => snapshot.marks.star.has(id));

  async function copy() {
    try {
      await navigator.clipboard.writeText(messages.map(messageText).join("\n\n"));
      close();
    } catch {
      setError(true);
    }
  }

  return (
    <div class="composer-zone">
      <div class="selection-bar">
        <button class="bare" type="button" onClick={close} aria-label={t.close}><Icon name="close" /></button>
        <strong role="status">{a.selected(ids.length)}</strong>
        <button class="bare" type="button" onClick={copy}>{t.copy}</button>
        <button class="bare" type="button" title={pinned ? a.unpin : a.pin} aria-label={pinned ? a.unpin : a.pin}
          onClick={() => { client.toggleMark("pin", ids); close(); }}><Icon name="pin" size={19} /></button>
        <button class="bare" type="button" title={starred ? a.unstar : a.star} aria-label={starred ? a.unstar : a.star}
          onClick={() => { client.toggleMark("star", ids); close(); }}><Icon name="star" size={19} /></button>
      </div>
      {error && <div role="alert">{a.copyFailed}</div>}
    </div>
  );
}
