import { removeAgent } from "../store";
import type { WebAgent } from "../types";
import {
  EMPTY_CHAT,
  EMPTY_SNAPSHOT,
  MAIN_CHAT,
  isOwner,
  reactionsOf,
  toMessage,
  toTool,
  type Activity,
  type ChatMessage,
  type ChatState,
  type Delivery,
  type GatewaySnapshot,
  type ToolCall,
} from "./model";
import { canFollowUp, captionFits, followUpText, outgoingText, validFile, type Draft, type Reply } from "./composition";
import { PendingReactions } from "./reactions";
import { SavedMessages, type Mark } from "./saved";
import { Uploads } from "./uploads";

/**
 * Connexion d'un navigateur à UN gateway (un agent Hermes), voir docs/appairage-web.md §5 et
 * docs/protocole-gateway.md.
 *
 * Le gateway est la source de vérité : à chaque (re)connexion, `hello` rejoue ce qui a été manqué
 * depuis `lastSeq`, puis les messages tapés hors ligne repartent (le plugin déduplique par
 * `client_id`). Rien n'est gardé entre deux chargements de la page : on repart de la page récente.
 *
 * L'état exposé est un instantané immuable ([GatewaySnapshot]), reconstruit à chaque changement :
 * `subscribe` + `getSnapshot`, lus par ChatApp.
 */

/** Backoff de reconnexion, comme l'app Android (GatewayChatRepository.ReconnectBackoffMs). */
const BACKOFF_MS = [1_000, 2_000, 5_000, 10_000, 30_000];
/** Une socket qui ne s'ouvre pas (ou sans `welcome`) au bout de ce délai est abandonnée. */
const CONNECT_TIMEOUT_MS = 15_000;
/** Code de fermeture du gateway : jeton web inconnu ou révoqué. */
const CLOSE_UNAUTHORIZED = 4401;
const PAGE_SIZE = 80;
const MAX_PAGE = 200;
const FETCH_TIMEOUT_MS = 60_000;

type Json = Record<string, any>;
type PageMode = "older" | "refresh";

interface PendingFetch {
  resolve: (blob: Blob) => void;
  reject: (error: Error) => void;
  timer: number;
}

/** État interne d'une conversation : l'état affiché plus le plus ancien `seq` chargé. */
interface Chat extends ChatState {
  oldestSeq: number;
}

const DELIVERY_RANK: Record<Delivery, number> = { sending: 0, sent: 1, read: 2 };

export class GatewayClient {
  private readonly agent: WebAgent;
  private snapshot: GatewaySnapshot = EMPTY_SNAPSHOT;
  private readonly listeners = new Set<() => void>();

  private chat: Chat = { ...EMPTY_CHAT, oldestSeq: 0 };
  private status: GatewaySnapshot["status"] = "connecting";

  private ws: WebSocket | null = null;
  /** `welcome` reçu sur la socket courante : on peut envoyer. */
  private ready = false;
  private lastSeq = 0;
  private cleared = 0;
  private revision = 0;
  private supportsReactions = false;
  private reactions = new PendingReactions();
  private saved: SavedMessages;
  private draft: Draft = { text: "" };
  private forgotten = new Set<string>();
  private answers = new Map<string, string>();
  private uploads = new Uploads((key) => this.updateMessages(
    (m) => m.key === key && !m.id,
    (m) => ({ ...m, uploadFailed: true }),
  ));
  private attempt = 0;
  private retryTimer: number | null = null;
  private connectTimer: number | null = null;
  private disposed = false;
  private readonly pages: PageMode[] = [];
  private readonly fetches = new Map<string, PendingFetch>();

  private foreground: boolean;

  constructor(agent: WebAgent, foreground: boolean) {
    this.agent = agent;
    this.saved = new SavedMessages(agent);
    this.foreground = foreground;
  }

  /* -- Observable --------------------------------------------------------------------------- */

  subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  };

  getSnapshot = (): GatewaySnapshot => this.snapshot;

  private publish(): void {
    if (this.disposed) return;
    this.snapshot = {
      ...this.chat,
      messages: this.reactions.display(MAIN_CHAT, this.chat.messages),
      marks: this.saved.get(MAIN_CHAT),
      cleared: this.cleared,
      status: this.status,
    };
    this.listeners.forEach((l) => l());
  }

  private patchChat(patch: Partial<Chat>): void {
    this.chat = { ...this.chat, ...patch };
  }

  /* -- Cycle de vie ---------------------------------------------------------------------------- */

  start(): void {
    if (this.disposed || this.ws) return;
    this.open();
  }

  dispose(): void {
    this.disposed = true;
    this.ready = false;
    this.clearTimers();
    this.cancelFetches();
    this.uploads.retain(() => false);
    this.reactions.retain(() => false);
    this.draft = { text: "" };
    this.answers.clear();
    this.saved.clear();
    this.chat = { ...EMPTY_CHAT, oldestSeq: 0 };
    this.snapshot = EMPTY_SNAPSHOT;
    const ws = this.ws;
    this.ws = null;
    if (ws && ws.readyState <= WebSocket.OPEN) ws.close(1000);
    this.listeners.clear();
  }

  private cancelFetches() {
    this.fetches.forEach((f) => {
      clearTimeout(f.timer);
      f.reject(new Error("closed"));
    });
    this.fetches.clear();
  }

  /** Réseau revenu, onglet de nouveau visible : on n'attend pas la fin du backoff. */
  wake(): void {
    if (this.disposed || this.ws) return;
    this.attempt = 0;
    this.open();
  }

  setForeground(foreground: boolean): void {
    if (this.foreground === foreground) return;
    this.foreground = foreground;
    if (this.ready) this.sendFrame({ type: "presence", foreground });
    if (foreground && this.chat.unread) {
      this.patchChat({ unread: 0 });
      this.publish();
    }
  }

  /* -- Transport ------------------------------------------------------------------------------- */

  private open(): void {
    this.clearTimers();
    let ws: WebSocket;
    try {
      ws = new WebSocket(this.agent.url, ["dots.v1", "dots.token." + this.agent.token]);
    } catch {
      // URL invalide : rien à espérer d'une reconnexion rapide, mais on retente quand même au rythme lent.
      this.status = "offline";
      this.publish();
      this.scheduleRetry();
      return;
    }
    this.ws = ws;
    this.ready = false;
    this.pages.length = 0;
    this.status = "connecting";
    this.publish();
    this.connectTimer = window.setTimeout(() => {
      if (this.ws === ws && !this.ready) ws.close();
    }, CONNECT_TIMEOUT_MS);

    ws.onopen = () => {
      if (this.ws !== ws) return;
      // Pas de `lang` : le gateway la garde pour tous ses textes (push, libellés), c'est celle du téléphone.
      ws.send(JSON.stringify({ type: "hello", last_seq: this.lastSeq, reactions: true, forget: true, revision: this.revision, foreground: this.foreground }));
    };
    ws.onmessage = (e) => {
      if (this.ws !== ws || typeof e.data !== "string") return;
      let frame: Json;
      try {
        frame = JSON.parse(e.data);
      } catch {
        return;
      }
      this.onFrame(frame);
    };
    ws.onclose = (e) => {
      if (this.ws !== ws) return;
      this.onDropped(e.code);
    };
  }

  private onDropped(code: number): void {
    this.ws = null;
    this.ready = false;
    this.pages.length = 0;
    if (this.connectTimer != null) clearTimeout(this.connectTimer);
    if (this.disposed) return;
    if (code === CLOSE_UNAUTHORIZED) {
      // Jeton révoqué depuis le téléphone (ou déconnexion depuis ce navigateur) : on oublie cet agent.
      this.dispose();
      removeAgent(this.agent);
      return;
    }
    this.status = "offline";
    this.cancelFetches();
    this.uploads.disconnect();
    this.patchChat({ activity: "idle", loadingOlder: false });
    this.publish();
    this.scheduleRetry();
  }

  private scheduleRetry(): void {
    const wait = BACKOFF_MS[Math.min(this.attempt, BACKOFF_MS.length - 1)];
    this.attempt++;
    this.retryTimer = window.setTimeout(() => {
      this.retryTimer = null;
      if (!this.disposed && !this.ws) this.open();
    }, wait);
  }

  private clearTimers(): void {
    if (this.retryTimer != null) clearTimeout(this.retryTimer);
    if (this.connectTimer != null) clearTimeout(this.connectTimer);
    this.retryTimer = this.connectTimer = null;
  }

  private sendFrame(frame: Json): boolean {
    const ws = this.ws;
    if (!ws || ws.readyState !== WebSocket.OPEN) return false;
    try {
      ws.send(JSON.stringify(frame));
      return true;
    } catch {
      ws.close();
      return false;
    }
  }

  /* -- Trames reçues --------------------------------------------------------------------------- */

  private bumpSeq(frame: Json): void {
    if (typeof frame.seq === "number" && frame.seq > this.lastSeq) this.lastSeq = frame.seq;
  }

  private onFrame(frame: Json): void {
    if (!isOwner(frame)) return;
    switch (frame.type) {
      case "welcome":
        return this.onWelcome(frame);
      case "history_page":
        return this.onHistoryPage(frame);
      case "ack": {
        if (!frame.id || !frame.client_id) return;
        this.bumpSeq(frame);
        this.uploads.forget(frame.client_id);
        const c = this.chat;
        const pending = c.messages.find((m) => m.key === frame.client_id && !m.id);
        if (!pending) return;
        const messages = c.messages.filter((m) => m !== pending);
        if (!frame.cleared && !messages.some((m) => m.id === frame.id)) {
          messages.push({
            ...pending, id: String(frame.id), seq: Number(frame.seq) || 0,
            ts: Number(frame.ts) || pending.ts, uploadFailed: false, delivery: "sent",
          });
        }
        this.patchChat({ messages: sortMessages(messages) });
        this.publish();
        return;
      }
      case "main_cleared":
        if (frame.result === "ok") {
          this.bumpSeq(frame);
          this.forgetChat();
          this.patchChat({ loaded: true });
          this.publish();
        }
        return;
      case "forgotten":
        this.bumpSeq(frame);
        this.forgetMessages(frame.seqs, frame.ids);
        return this.publish();
      case "read":
        return this.updateMessages(
          (m) => m.id === frame.id,
          (m) => ({ ...m, delivery: "read" }),
        );
      case "activity": {
        this.patchChat({ activity: toActivity(frame.state) });
        return this.publish();
      }
      case "message":
      case "approval":
      case "clarify":
      case "tool":
        this.bumpSeq(frame);
        return this.merge([frame], true);
      case "edit":
        // Pas de `chat` sur `edit` : l'id suffit, il n'existe que dans une conversation.
        return this.updateMessages(
          (m) => m.id === frame.id,
          (m) => ({ ...m, text: String(frame.text ?? ""), final: frame.final !== false, edited: frame.edited === true }),
        );
      case "tool_update":
        return this.updateTools(frame.id, (t) => ({
          ...t,
          state: frame.state === "error" ? "error" : "done",
          durationMs: typeof frame.duration_ms === "number" ? frame.duration_ms : t.durationMs,
        }));
      case "reaction_ack":
        if (!this.reactions.finish(MAIN_CHAT, frame.message_id, frame.client_id)) return;
        return this.onReaction(frame);
      case "reaction":
        return this.onReaction(frame);
      case "approval_resolved":
        return this.updateMessages(
          (m) => m.id === frame.approval_id && !!m.approval,
          (m) => ({ ...m, approval: { ...m.approval!, resolved: String(frame.choice || "deny") } }),
        );
      case "transcript":
        return this.updateMessages(
          (m) => m.id === frame.id,
          (m) => ({ ...m, transcript: String(frame.text ?? "") }),
        );
      case "takeover_done":
        return this.updateMessages(
          (m) => m.id === frame.id && m.kind === "takeover",
          (m) => ({ ...m, status: frame.expired ? "expired" : "done" }),
        );
      case "audio":
      case "file_data":
        return this.onFileData(frame);
      case "error":
        if (frame.client_id) this.uploads.fail(frame.client_id);
        console.warn(`[dots] ${this.agent.name}: gateway error`, frame.code);
        return;
      default:
      // Écran, vue Activité… : hors du périmètre de cette version.
    }
  }

  private onReaction(frame: Json) {
    if (!frame.message_id) return;
    const messages = this.chat.messages.map((m) => {
      if (m.id !== frame.message_id) return m;
      const reactions = frame.reactions ? reactionsOf(frame.reactions) : { ...m.reactions };
      if (!frame.reactions && frame.type === "reaction") {
        const actor = frame.actor === "user" ? "user" : "agent";
        if (typeof frame.emoji === "string" && frame.emoji) reactions[actor] = frame.emoji;
        else delete reactions[actor];
      }
      return { ...m, reactions, reactionFailed: frame.ok === false };
    });
    this.patchChat({ messages });
    this.publish();
  }

  private forgetChat() {
    this.cleared++;
    this.pages.length = 0;
    this.answers.clear();
    this.draft = { text: "" };
    this.chat = { ...EMPTY_CHAT, oldestSeq: 0 };
    this.uploads.retain(() => false);
    this.reactions.retain(() => false);
    this.saved.retain((id) => id !== MAIN_CHAT);
  }

  /** Messages she asked Menaka to forget, live or while this browser was offline. */
  private forgetMessages(seqs: unknown, names: unknown): void {
    if (!Array.isArray(seqs) || !Array.isArray(names) || !seqs.length) return;
    const gone = new Set(seqs);
    const ids = new Set<string>(names);
    for (const id of ids) {
      this.answers.delete(id);
      this.forgotten.add(id);
    }
    this.saved.drop(MAIN_CHAT, ids);
    const c = this.chat;
    this.patchChat({
      messages: c.messages.filter((m) => !m.id || !ids.has(m.id)).map((m) =>
        // Something still waiting to be sent mustn't bring the quote back.
        !m.id && m.replyTo && ids.has(m.replyTo) ? { ...m, replyTo: undefined, text: m.text.replace(/^> [^\n]+(?:\n\n|$)/, "") } : m),
      tools: c.tools.filter((tool) => !gone.has(tool.seq)),
    });
  }

  private onWelcome(frame: Json): void {
    if (this.connectTimer != null) clearTimeout(this.connectTimer);
    this.ready = true;
    this.supportsReactions = frame.reactions === true;
    this.revision = Number.isSafeInteger(frame.revision) && frame.revision >= 0 ? frame.revision : 0;
    if (this.lastSeq && frame.reset_seq > this.lastSeq) this.forgetChat();
    this.attempt = 0;
    const history: Json[] = Array.isArray(frame.history) ? frame.history : [];
    const activities: Json = frame.activities && typeof frame.activities === "object" ? frame.activities : {};

    if (frame.reset) {
      // Keep only locally queued messages. A reconnect never copies another chat into this one.
      const messages = this.chat.messages.filter((m) => m.role === "user" && m.id == null);
      const main = history.filter(isOwner);
      const oldestSeq = minSeq(main);
      this.chat = { ...EMPTY_CHAT, messages, unread: this.chat.unread, oldestSeq, loaded: true,
        hasMore: !!frame.has_more && oldestSeq > 1 };
      this.merge(main, false);
    } else {
      this.patchChat({ loaded: true });
      this.merge(history, true);
      // Une réponse en streaming, un outil ou une carte peut avoir changé pendant la coupure : ces
      // mises à jour modifient l'événement sans nouveau `seq`, donc `hello` ne les rejoue pas.
      if (Array.isArray(frame.patches)) {
        this.merge(frame.patches.filter((p: Json) => {
          // A patch outside our loaded window must not create a gap in paginated history.
          return isOwner(p) && (p.type === "tool" ? this.chat.tools : this.chat.messages).some((item) => item.id === p.id);
        }), false);
      } else if (hasStaleEvents(this.chat)) {
        this.requestPage(this.lastSeq + 1, MAX_PAGE, "refresh");
      }
    }
    this.forgetMessages(frame.forgotten, frame.forgotten_ids);
    this.patchChat({ activity: toActivity(activities[MAIN_CHAT] ?? frame.activity) });
    if (typeof frame.seq === "number") this.lastSeq = Math.max(this.lastSeq, frame.seq);
    this.status = "online";
    this.publish();
    this.flushUnsent();
    for (const change of this.reactions.pending()) this.sendReaction(change);
  }

  private onHistoryPage(frame: Json): void {
    const mode = this.pages.shift();
    if (!mode) return;
    const events: Json[] = Array.isArray(frame.events) ? frame.events.filter(isOwner) : [];
    if (mode !== "refresh") {
      const c = this.chat;
      const oldest = minSeq(events);
      this.patchChat({
        oldestSeq: oldest > 0 ? (c.oldestSeq === 0 ? oldest : Math.min(c.oldestSeq, oldest)) : c.oldestSeq,
        hasMore: !!frame.has_more && oldest > 1 && oldest < c.oldestSeq,
        loadingOlder: false,
        loaded: true,
      });
    }
    this.merge(events, false);
    this.publish();
  }

  private onFileData(frame: Json): void {
    const pending = this.fetches.get(String(frame.id));
    if (!pending) return;
    this.fetches.delete(String(frame.id));
    clearTimeout(pending.timer);
    if (frame.error || typeof frame.data !== "string") {
      pending.reject(new Error(String(frame.error || "not_found")));
      return;
    }
    const mime = String(frame.mime || "application/octet-stream");
    // Décodage base64 par le navigateur (data: URL), sans boucle JS sur des Mo de texte.
    fetch(`data:${mime};base64,${frame.data}`)
      .then((r) => r.blob())
      .then(pending.resolve, pending.reject);
  }

  /* -- Fusion des événements ------------------------------------------------------------------- */

  private merge(events: Json[], live: boolean): void {
    if (events.length === 0) return;
    let changed = false;
    for (const event of events) {
      if (!isOwner(event)) continue;
      const c = this.chat;
      if (event.type === "tool") {
        const tool = toTool(event);
        if (!tool) continue;
        const index = c.tools.findIndex((t) => t.id === tool.id);
        const tools = index < 0 ? [...c.tools, tool] : c.tools.map((t, i) => (i === index ? { ...tool, seq: tool.seq || t.seq } : t));
        this.patchChat({ tools });
        changed = true;
        continue;
      }
      const incoming = toMessage(event);
      if (!incoming) continue;
      let messages = c.messages;
      let unread = c.unread;
      let index = messages.findIndex((m) => m.id === incoming.id);
      if (index < 0 && incoming.role === "user" && event.client_id) {
        index = messages.findIndex((m) => !m.id && m.key === event.client_id);
        if (index >= 0) this.uploads.forget(event.client_id);
      }
      if (index < 0) {
        const answer = incoming.clarify ? this.answers.get(incoming.id!) : undefined;
        messages = [...messages, answer ? { ...incoming, clarify: { ...incoming.clarify!, answer } } : incoming];
        if (live && incoming.role === "agent" && !this.foreground) unread++;
      } else {
        const existing = messages[index];
        const merged: ChatMessage = {
          ...incoming,
          key: existing.key,
          reactions: event.reactions != null ? incoming.reactions : existing.reactions,
          replyTo: incoming.replyTo ?? existing.replyTo,
          delivery: incoming.role === "user" ? maxDelivery(existing.delivery, incoming.delivery) : incoming.delivery,
          transcript: incoming.transcript ?? existing.transcript,
          clarify: incoming.clarify ? { ...incoming.clarify, answer: existing.clarify?.answer ?? null } : undefined,
          approval:
            incoming.approval && existing.approval
              ? { ...incoming.approval, resolved: incoming.approval.resolved ?? existing.approval.resolved }
              : incoming.approval,
        };
        messages = messages.map((m, i) => (i === index ? merged : m));
      }
      this.patchChat({ messages: sortMessages(messages), unread });
      changed = true;
    }
    if (changed) this.publish();
  }

  private updateMessages(match: (m: ChatMessage) => boolean, transform: (m: ChatMessage) => ChatMessage): void {
    if (!this.chat.messages.some(match)) return;
    this.patchChat({ messages: this.chat.messages.map((m) => match(m) ? transform(m) : m) });
    this.publish();
  }

  private updateTools(toolId: unknown, transform: (t: ToolCall) => ToolCall): void {
    if (!this.chat.tools.some((t) => t.id === toolId)) return;
    this.patchChat({ tools: this.chat.tools.map((t) => t.id === toolId ? transform(t) : t) });
    this.publish();
  }

  private requestPage(before_seq: number, limit: number, mode: PageMode): boolean {
    if (!this.ready || !this.sendFrame({ type: "history_page", chat: MAIN_CHAT, limit, before_seq })) return false;
    this.pages.push(mode);
    return true;
  }

  /** Renvoie ce qui a été tapé pendant la coupure ; le plugin déduplique par client_id. */
  private flushUnsent(): void {
    for (const m of this.chat.messages) {
      if (m.role === "user" && m.id == null && m.kind === "text") {
        this.sendFrame({ type: "message", client_id: m.key, text: m.text, chat: MAIN_CHAT, reply_to: m.replyTo });
      }
    }
  }

  /* -- Actions de l'interface ------------------------------------------------------------------ */

  getDraft(): Draft {
    return this.draft;
  }

  setDraft(draft: Draft) {
    if (!this.disposed) this.draft = draft;
  }

  /** A reply being written loses its quote once Menaka has forgotten that message. */
  current(reply?: Reply): Reply | undefined {
    return reply && !this.forgotten.has(reply.id) ? reply : undefined;
  }

  toggleMark(mark: Mark, ids: string[]) {
    const targets = new Set(ids);
    const valid = this.snapshot.messages.flatMap((m) => m.id && targets.has(m.id) ? [m.id] : []);
    if (!valid.length) return;
    this.saved.toggle(MAIN_CHAT, mark, valid);
    this.publish();
  }

  send(input: string | Draft): boolean {
    if (typeof input !== "string" && input.reply && this.chat.messages.some(m => m.id === input.reply?.id && m.group)) return false;
    const draft: Draft = typeof input === "string" ? { text: input } : { ...input, reply: this.current(input.reply) };
    if (this.disposed || (!draft.file && !draft.text.trim())) return false;
    if (draft.file && (!validFile(draft.file) || !captionFits(draft))) return false;
    return this.enqueue(outgoingText(draft), draft.reply?.id, draft.file);
  }

  followUp(key: string, kind: "regenerate" | "continue") {
    const target = this.snapshot.messages.at(-1);
    if (!target || target.key !== key || !canFollowUp(this.snapshot, target)) return;
    this.enqueue(followUpText(kind), target.id!);
  }

  private enqueue(text: string, replyTo?: string, file?: File): boolean {
    const message: ChatMessage = {
      key: newClientId(), id: null, type: "message", role: "user", kind: file ? "file" : "text",
      text, replyTo, ts: Date.now(), seq: 0, turn: null, final: true, delivery: "sending", reactions: {},
      ...(file && { name: file.name.slice(0, 120), mime: file.type || "application/octet-stream", size: file.size }),
    };
    this.patchChat({ messages: [...this.chat.messages, message] });
    this.publish();
    if (file) {
      this.uploads.add(message.key, MAIN_CHAT, file);
      this.sendUpload(message);
    } else if (this.ready) {
      this.sendFrame({ type: "message", client_id: message.key, text, chat: MAIN_CHAT, reply_to: replyTo });
    }
    return true;
  }

  private sendUpload(message: ChatMessage) {
    if (!this.ready) return this.uploads.fail(message.key);
    this.uploads.send(message, (frame) => this.ready && this.sendFrame(frame));
  }

  recoverFile(key: string, retry: boolean) {
    const { messages } = this.chat;
    const pending = messages.find((m) => m.key === key && !m.id && m.uploadFailed);
    if (!pending) return;
    if (retry) {
      this.patchChat({ messages: messages.map((m) => m === pending ? { ...m, uploadFailed: false } : m) });
      this.sendUpload(pending);
    } else {
      this.uploads.forget(key);
      this.patchChat({ messages: messages.filter((m) => m !== pending) });
    }
    this.publish();
  }

  toggleReaction(key: string, emoji: string): void {
    const target = this.snapshot.messages.find((m) => m.key === key);
    if (!target?.id || target.group || this.disposed || (!this.ready && !this.supportsReactions)) return;
    const next = target.reactions.user === emoji ? null : emoji;
    const change = this.reactions.queue(MAIN_CHAT, target.id, next, newClientId());
    this.publish();
    if (this.ready) this.sendReaction(change);
  }

  private sendReaction(change: ReturnType<PendingReactions["queue"]>) {
    if (!this.sendFrame(change) || this.supportsReactions) return;
    // Legacy gateways never ACK. Commit locally once and do not replay the hook on reconnect.
    this.reactions.finish(change.chat, change.message_id, change.client_id);
    this.onReaction({ ...change, actor: "user" });
  }

  /** Approuver = `once`, Refuser = `deny`, comme l'app. */
  answerApproval(key: string, approve: boolean): void {
    const target = this.chat.messages.find(m => m.key === key);
    if (!target?.approval || target.group || target.approval.resolved || !target.id) return;
    const choice = approve ? "once" : "deny";
    if (!this.sendFrame({ type: "approval", approval_id: target.id, choice })) return;
    this.updateMessages(
      (m) => m.key === key,
      (m) => ({ ...m, approval: { ...m.approval!, resolved: choice } }),
    );
  }

  answerClarify(key: string, response: string): void {
    const target = this.chat.messages.find(m => m.key === key);
    if (!target?.clarify || target.group || target.clarify.answer != null || !target.id || !response.trim()) return;
    if (!this.sendFrame({ type: "clarify", clarify_id: target.id, response })) return;
    this.answers.set(target.id, response);
    this.updateMessages(
      (m) => m.key === key,
      (m) => ({ ...m, clarify: { ...m.clarify!, answer: response } }),
    );
  }

  /** Interrompt le tour en cours de la conversation ouverte (`/stop`, non écrit dans la conversation). */
  stop(): void {
    this.sendFrame({ type: "stop", chat: MAIN_CHAT });
  }

  /** Page plus ancienne de la conversation ouverte, quand le haut du fil apparaît. */
  loadOlder(): void {
    const c = this.chat;
    if (!c.loaded || !c.hasMore || c.loadingOlder || c.oldestSeq <= 1) return;
    if (this.requestPage(c.oldestSeq, PAGE_SIZE, "older")) {
      this.patchChat({ loadingOlder: true });
      this.publish();
    }
  }

  /** Contenu d'une pièce jointe (`file_get`) ou d'un vocal (`audio_get`) de l'historique. */
  fetchAttachment(id: string, kind: "file" | "audio"): Promise<Blob> {
    return new Promise((resolve, reject) => {
      if (this.fetches.has(id)) {
        reject(new Error("busy"));
        return;
      }
      if (!this.ready || !this.sendFrame({ type: kind === "audio" ? "audio_get" : "file_get", id })) {
        reject(new Error("offline"));
        return;
      }
      const timer = window.setTimeout(() => {
        this.fetches.delete(id);
        reject(new Error("timeout"));
      }, FETCH_TIMEOUT_MS);
      this.fetches.set(id, { resolve, reject, timer });
    });
  }

  /**
   * « Déconnecter ce navigateur » : révoque la session web côté gateway (`web_revoke` sans id, la
   * seule forme permise à un navigateur), puis oublie l'agent. Hors ligne, le jeton reste valable
   * sur le gateway jusqu'à révocation depuis le téléphone ; on l'oublie quand même ici.
   */
  logout(): void {
    const ws = this.ws;
    const sent = this.sendFrame({ type: "web_revoke" });
    this.ws = null;
    this.dispose();
    removeAgent(this.agent);
    // Laisse au gateway le temps de lire la trame : il ferme lui-même la socket (4401).
    if (ws) window.setTimeout(() => ws.readyState <= WebSocket.OPEN && ws.close(1000), sent ? 3_000 : 0);
  }
}

/* -- Utilitaires ------------------------------------------------------------------------------- */

function toActivity(state: unknown): Activity {
  return state === "thinking" || state === "typing" ? state : "idle";
}

function maxDelivery(a: Delivery, b: Delivery): Delivery {
  return DELIVERY_RANK[a] >= DELIVERY_RANK[b] ? a : b;
}

function minSeq(events: Json[]): number {
  let min = 0;
  for (const e of events) if (typeof e.seq === "number" && e.seq > 0 && (min === 0 || e.seq < min)) min = e.seq;
  return min;
}

/** Quelque chose a pu changer sans nouveau `seq` (streaming, outil, carte encore ouverte). */
function hasStaleEvents(c: ChatState): boolean {
  return (
    c.messages.some(
      (m) =>
        m.id != null &&
        ((m.role === "agent" && !m.final) || (m.approval && !m.approval.resolved) || (m.kind === "takeover" && m.status === "pending")),
    ) || c.tools.some((t) => t.state === "running")
  );
}

/** Ordre du fil : par `seq` (ordre du serveur), les messages pas encore enregistrés à la fin. */
function sortMessages(messages: ChatMessage[]): ChatMessage[] {
  return [...messages].sort((a, b) => {
    if (a.seq && b.seq) return a.seq - b.seq;
    if (a.seq) return -1;
    if (b.seq) return 1;
    return a.ts - b.ts;
  });
}

function newClientId(): string {
  try {
    return crypto.randomUUID();
  } catch {
    // Contexte non sécurisé (http hors localhost) : randomUUID n'existe pas.
    return Date.now().toString(36) + Math.random().toString(36).slice(2, 12);
  }
}
