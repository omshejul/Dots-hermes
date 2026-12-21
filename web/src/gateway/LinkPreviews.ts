export interface LinkPreview {
  title: string;
  description: string;
  image: string;
}

type Request = { type: "link_preview"; url: string; ref: string };
interface Pending {
  url: string;
  result: Promise<LinkPreview | null>;
  finish: (data: LinkPreview | null, cache?: boolean) => void;
}

const SETTING = "dots.linkPreviews.v1";
export function previewsEnabled(): boolean {
  try {
    return localStorage.getItem(SETTING) !== "off";
  } catch {
    return false;
  }
}

export function savePreference(enabled: boolean) {
  try {
    localStorage.setItem(SETTING, enabled ? "on" : "off");
  } catch {
    // The toggle still works for this view when storage is disabled.
  }
}

export function webUrl(raw: string): string | null {
  if (raw.length > 4096 || !/^https?:\/\/[^/?#@]+(?=[/?#]|$)/i.test(raw) || /[\s\\<>"\p{Cc}\p{Cf}]/u.test(raw)) return null;
  try {
    const url = new URL(raw);
    return url.username || url.password ? null : url.href;
  } catch {
    return null;
  }
}

// The gateway also validates addresses and redirects. Skip local names, IPs and
// fragments here, before disclosing any URL to the preview service.
export function previewUrl(raw: string): string | null {
  const href = webUrl(raw);
  if (!href || href.length > 2048) return null;
  const url = new URL(href);
  if (url.port || !/\.[a-z][a-z0-9-]+$/i.test(url.hostname) || /\.(local|localhost|internal|lan|home)$/i.test(url.hostname)) return null;
  url.hash = "";
  return url.href;
}

function metadata(frame: Record<string, unknown>): LinkPreview | null {
  if (frame.error || typeof frame.title !== "string" || typeof frame.description !== "string") return null;
  const title = frame.title.trim().slice(0, 200);
  const description = frame.description.trim().slice(0, 400);
  const image = typeof frame.image === "string" && frame.image.length <= 384 * 1024 &&
    /^data:image\/(?:jpeg|png|webp);base64,[a-z0-9+/]+={0,2}$/i.test(frame.image) ? frame.image : "";
  return title || description || image ? { title, description, image } : null;
}

/** One small memory cache per paired gateway. No URLs or images in browser storage. */
export class LinkPreviews {
  private readonly pending = new Map<string, Pending>();
  private readonly cache = new Map<string, { data: LinkPreview | null; expires: number }>();
  private readonly hidden = new Map<string, Set<string>>();
  private nextRef = 0;

  private readonly send: (request: Request) => boolean;

  constructor(send: (request: Request) => boolean) {
    this.send = send;
  }

  dismiss(key: string, url: string) {
    const urls = this.hidden.get(key) ?? new Set<string>();
    if (urls.size < 32) urls.add(url);
    this.hidden.set(key, urls);
    if (this.hidden.size > 500) this.hidden.delete(this.hidden.keys().next().value!);
  }

  dismissed(key: string, url: string) {
    return this.hidden.get(key)?.has(url) ?? false;
  }

  sent(draftKey: string, messageKey?: string) {
    const urls = this.hidden.get(draftKey);
    if (urls && messageKey) this.hidden.set(messageKey, urls);
    this.hidden.delete(draftKey);
  }

  lookup(url: string) {
    const hit = this.cache.get(url);
    if (hit && hit.expires > Date.now()) return hit.data;
    this.cache.delete(url);
    return undefined;
  }

  async load(url: string): Promise<LinkPreview | null> {
    if (previewUrl(url) !== url) return null;
    const cached = this.lookup(url);
    if (cached !== undefined) return cached;
    for (const request of this.pending.values()) if (request.url === url) return request.result;
    if (this.pending.size >= 8 || navigator.onLine === false) return null;
    const ref = "web-" + ++this.nextRef;
    let resolve!: (value: LinkPreview | null) => void;
    const result = new Promise<LinkPreview | null>((done) => { resolve = done; });
    const finish = (data: LinkPreview | null, cache = true) => {
      window.clearTimeout(timer);
      this.pending.delete(ref);
      if (cache) {
        this.cache.set(url, { data, expires: Date.now() + (data ? 30 * 60_000 : 60_000) });
        if (this.cache.size > 40) this.cache.delete(this.cache.keys().next().value!);
      }
      resolve(data);
    };
    const timer = window.setTimeout(() => finish(null), 15_000);
    this.pending.set(ref, { url, result, finish });
    if (!this.send({ type: "link_preview", ref, url })) finish(null, false);
    return result;
  }

  receive(frame: Record<string, unknown>) {
    const request = typeof frame.ref === "string" && this.pending.get(frame.ref);
    if (request && frame.url === request.url) request.finish(metadata(frame));
  }

  cancel() {
    this.pending.forEach((request) => request.finish(null, false));
  }
}
