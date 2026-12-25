import { MENAKA_URL, type WebAgent } from "./types";

// Keep the existing pairing format so a unique Menaka session survives an upgrade.
const KEY = "dots.agents.v1";
try { localStorage.removeItem("dots.clarify.v1"); } catch { /* storage disabled */ }

let memory: WebAgent | null = null;
const listeners = new Set<(agent: WebAgent | null) => void>();

export function loadAgent(): WebAgent | null {
  try {
    const stored = JSON.parse(localStorage.getItem(KEY) ?? "[]");
    const matching = Array.isArray(stored) ? stored.filter(a => a?.url === MENAKA_URL) : [];
    memory = matching.length === 1 ? matching[0] : null;
  } catch {
    // Storage disabled. Keep the current pairing for the life of this tab.
  }
  return memory;
}

export function saveAgent(agent: WebAgent | null) {
  memory = agent;
  try {
    localStorage.setItem(KEY, JSON.stringify(agent ? [agent] : []));
  } catch { /* storage disabled */ }
  listeners.forEach(listener => listener(agent));
}

export function removeAgent(agent: WebAgent) {
  if (loadAgent()?.session_id === agent.session_id) saveAgent(null);
}

export function onAgentChange(listener: (agent: WebAgent | null) => void) {
  listeners.add(listener);
  const changed = (event: StorageEvent) => {
    if (event.key !== KEY && event.key !== null) return;
    memory = null;
    listener(loadAgent());
  };
  window.addEventListener("storage", changed);
  return () => {
    window.removeEventListener("storage", changed);
    listeners.delete(listener);
  };
}
