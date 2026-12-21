import type { ChatMessage } from "./model";

interface Change {
  type: "reaction";
  chat: string;
  message_id: string;
  emoji: string | null;
  client_id: string;
}

/** Overlay just the latest local intent. Server snapshots can still change underneath it. */
export class PendingReactions {
  private changes = new Map<string, Change>();

  queue(chat: string, id: string, emoji: string | null, clientId: string) {
    const frame: Change = { type: "reaction", chat, message_id: id, emoji, client_id: clientId };
    this.changes.set(JSON.stringify([chat, id]), frame);
    return frame;
  }

  finish(chat: string, id: string, clientId: string) {
    const key = JSON.stringify([chat, id]);
    return this.changes.get(key)?.client_id === clientId && this.changes.delete(key);
  }

  display(chat: string, messages: ChatMessage[]) {
    if (!this.changes.size) return messages;
    return messages.map((m) => {
      const change = this.changes.get(JSON.stringify([chat, m.id]));
      if (!change) return m;
      const reactions = { ...m.reactions };
      if (change.emoji) reactions.user = change.emoji;
      else delete reactions.user;
      return { ...m, reactions, reactionFailed: false };
    });
  }

  pending() {
    return this.changes.values();
  }

  retain(keep: (chat: string) => boolean) {
    for (const [key, frame] of this.changes) if (!keep(frame.chat)) this.changes.delete(key);
  }
}
