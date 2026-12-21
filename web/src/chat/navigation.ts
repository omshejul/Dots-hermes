import { marked } from "marked";
import type { ChatMessage } from "../gateway/model";
import type { Marks } from "../gateway/saved";
import { dayKey, formatClock } from "./format";
import { t } from "./strings";

export type Section = "messages" | "media" | "links" | "files" | "pinned" | "starred";

export function quotedText(m: ChatMessage) {
  return m.text.match(/^> ([^\n]+)(?:\n\n|$)/)?.[1];
}

export function messageText(m: ChatMessage): string {
  if (m.approval) return [m.approval.title, m.approval.description, m.approval.command].filter(Boolean).join("\n");
  if (m.clarify) return m.clarify.question;
  if (m.kind === "voice") return [t.voice, formatClock(m.durationMs ?? 0), m.transcript].filter(Boolean).join(" · ");
  if (m.kind === "file") return [m.name || t.file, m.text].filter(Boolean).join("\n");
  return m.text;
}

export function excerpt(m: ChatMessage): string {
  const body = m.replyTo && quotedText(m) ? m.text.replace(/^> [^\n]+(?:\n\n|$)/, "") : m.text;
  const text = messageText({ ...m, text: body }).replace(/\s+/g, " ").trim();
  return text.length > 140 ? text.slice(0, 139).replace(/[\uD800-\uDBFF]$/, "") + "…" : text;
}

export function mediaType(m: ChatMessage) {
  if (m.kind === "voice") return "audio";
  if (m.kind !== "file") return;
  if (m.mime?.startsWith("image/")) return "image";
  if (m.mime?.startsWith("video/")) return "video";
  if (m.mime?.startsWith("audio/")) return "audio";
}

// Reuse the Markdown lexer. No HTML injection, remote metadata requests or code block URLs.
export function linksIn(text: string): string[] {
  const links = new Set<string>();
  marked.walkTokens(marked.lexer(text), (token) => {
    if (token.type !== "link" || !/^https?:\/\//i.test(token.href)) return;
    try {
      const url = new URL(token.href);
      if (!url.username && !url.password) links.add(url.href);
    } catch {
      // Invalid destination.
    }
  });
  return [...links];
}

export function searchMessages(messages: ChatMessage[], marks: Marks, section: Section, keyword: string, date: string) {
  const query = keyword.trim().toLocaleLowerCase();
  const day = date && date.replace(/-0/g, "-");
  const results: { message: ChatMessage; text: string; links: string[] }[] = [];
  for (let i = messages.length - 1; i >= 0; i--) {
    const message = messages[i];
    if (!message.id || (day && dayKey(message.ts) !== day)) continue;
    if (section === "pinned" && !marks.pin.has(message.id)) continue;
    if (section === "starred" && !marks.star.has(message.id)) continue;
    if (section === "media" && !mediaType(message)) continue;
    if (section === "files" && (message.kind !== "file" || mediaType(message))) continue;
    const text = messageText(message);
    const at = text.toLocaleLowerCase().indexOf(query);
    if (at < 0) continue;
    const links = section === "links" ? linksIn(message.text) : [];
    if (section === "links" && !links.length) continue;
    const start = Math.max(0, at - 45);
    results.push({ message, text: (start ? "…" : "") + text.slice(start, start + 180), links });
  }
  return results;
}
