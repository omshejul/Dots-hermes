import { lang } from "../i18n";
import type { ChatMessage, GatewaySnapshot } from "./model";

export interface Reply {
  id: string;
  quote: string;
}

export interface Draft {
  text: string;
  reply?: Reply;
  file?: File;
}

export const MAX_FILE_BYTES = 20 * 1024 * 1024;

export function validFile(file: File): boolean {
  return file.size > 0 && file.size <= MAX_FILE_BYTES;
}

export function outgoingText({ text, reply }: Draft): string {
  return (reply ? `> ${reply.quote}\n\n` : "") + text.trim();
}

// Keep even the largest file within the gateway's encoded WebSocket frame limit.
export function captionFits(draft: Draft): boolean {
  return new TextEncoder().encode(JSON.stringify(outgoingText(draft))).length <= 48 * 1024;
}

export function isRegular(m: ChatMessage): m is ChatMessage & { id: string } {
  return !!m.id && m.type === "message" && m.kind !== "takeover" && !m.notice && m.final;
}

export function canFollowUp(snapshot: GatewaySnapshot, m: ChatMessage): boolean {
  if (snapshot.status !== "online" || snapshot.activity !== "idle" || snapshot.messages.at(-1) !== m ||
      !isRegular(m) || m.role !== "agent" || m.kind !== "text" || !m.text.trim() || /^\s*\//.test(m.text)) return false;
  if (snapshot.tools.some((t) => t.state === "running")) return false;
  // Only inspect this turn. Old clarification cards may no longer have a stored answer.
  for (let i = snapshot.messages.length - 2; i >= 0; i--) {
    const item = snapshot.messages[i];
    if (item.role === "user") {
      return (!m.turn || item.id === m.turn) && isRegular(item) && !/^\s*\//.test(item.text);
    }
    if (item.type !== "message" || item.kind === "takeover" || item.notice) return false;
  }
  return !m.turn;
}

// Never interpolate the turn, assistant text, previous request or any tool arguments into this message.
export function followUpText(kind: "regenerate" | "continue"): string {
  if (lang === "fr") return kind === "regenerate"
    ? "Reformule ta dernière réponse en texte uniquement. Ne lance aucun outil, aucune commande ni aucune action."
    : "Poursuis ta dernière réponse en texte uniquement. Ne lance aucun outil, aucune commande ni aucune action.";
  return kind === "regenerate"
    ? "Give me another version of your last answer in text only. Do not use tools, run commands or take any actions."
    : "Continue your last answer in text only. Do not use tools, run commands or take any actions.";
}
