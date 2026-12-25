import { useLayoutEffect, useState } from "preact/hooks";
import { GatewayClient } from "../gateway/GatewayClient";
import type { WebAgent } from "../types";
import { ChatView } from "./ChatView";
import "./chat.css";

function foreground() {
  return document.visibilityState === "visible" && document.hasFocus();
}

export function ChatApp({ agent }: { agent: WebAgent }) {
  const [client] = useState(() => new GatewayClient(agent, foreground()));
  const [snapshot, setSnapshot] = useState(client.getSnapshot);
  useLayoutEffect(() => {
    const update = () => {
      const next = client.getSnapshot();
      document.title = next.unread ? `(${next.unread}) Menaka` : "Menaka";
      setSnapshot(next);
    };
    const presence = () => {
      client.setForeground(foreground());
      if (document.visibilityState === "visible") client.wake();
    };
    const wake = () => client.wake();
    const unsubscribe = client.subscribe(update);
    document.addEventListener("visibilitychange", presence);
    window.addEventListener("focus", presence);
    window.addEventListener("blur", presence);
    window.addEventListener("online", wake);
    client.start();
    return () => {
      document.removeEventListener("visibilitychange", presence);
      window.removeEventListener("focus", presence);
      window.removeEventListener("blur", presence);
      window.removeEventListener("online", wake);
      unsubscribe();
      client.dispose();
      document.title = "Menaka";
    };
  }, [client]);

  return (
    <main class="chat-main">
      <ChatView key={snapshot.cleared} look={agent} {...{ client, snapshot }} />
    </main>
  );
}
