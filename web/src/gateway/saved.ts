import type { WebAgent } from "../types";

export type Mark = "pin" | "star";
export type Marks = Record<Mark, ReadonlySet<string>>;
export const EMPTY_MARKS: Marks = { pin: new Set(), star: new Set() };

// Only remote IDs, scoped to this browser pairing. Never store message bodies, files or drafts.
export class SavedMessages {
  private readonly key: string;
  private chats = new Map<string, Marks>();

  constructor(agent: WebAgent) {
    this.key = "dots.saved.v1:" + agent.session_id;
    try {
      for (const [chat, pins, stars] of JSON.parse(localStorage.getItem(this.key) ?? "[]")) {
        this.chats.set(chat, { pin: new Set(pins), star: new Set(stars) });
      }
    } catch {
      this.chats.clear();
    }
  }

  get(chat: string): Marks {
    return this.chats.get(chat) ?? EMPTY_MARKS;
  }

  toggle(chat: string, mark: Mark, ids: string[]) {
    const current = this.get(chat);
    const set = new Set(current[mark]);
    const remove = ids.every((id) => set.has(id));
    for (const id of ids) remove ? set.delete(id) : set.add(id);
    const updated = { ...current, [mark]: set };
    if (updated.pin.size || updated.star.size) this.chats.set(chat, updated);
    else this.chats.delete(chat);
    this.save();
  }

  drop(chat: string, ids: ReadonlySet<string>) {
    const { pin, star } = this.get(chat);
    if (![...pin, ...star].some((id) => ids.has(id))) return;
    this.chats.set(chat, {
      pin: new Set([...pin].filter((id) => !ids.has(id))),
      star: new Set([...star].filter((id) => !ids.has(id))),
    });
    this.save();
  }

  retain(keep: (chat: string) => boolean) {
    const before = this.chats.size;
    for (const chat of this.chats.keys()) if (!keep(chat)) this.chats.delete(chat);
    if (before !== this.chats.size) this.save();
  }

  clear() {
    this.chats.clear();
    this.save();
  }

  private save() {
    try {
      const rows = [...this.chats].map(([chat, { pin, star }]) => [chat, [...pin], [...star]]);
      if (rows.length) localStorage.setItem(this.key, JSON.stringify(rows));
      else localStorage.removeItem(this.key);
    } catch {
      // Storage disabled. Keep the marks for the lifetime of this client.
    }
  }
}
