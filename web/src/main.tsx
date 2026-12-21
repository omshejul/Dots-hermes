import { render } from "preact";
import { useLayoutEffect, useState } from "preact/hooks";
import "./styles/theme.css";
import { loadAgents, onAgentsChange } from "./store";
import type { WebAgent } from "./types";
import { PairingScreen } from "./pairing/PairingScreen";
import { syncClients } from "./gateway/registry";
import { ChatApp } from "./chat/ChatApp";

/** Sans agent appairé : l'écran du QR code. Sinon : le chat. */
function App() {
  const [agents, setAgents] = useState<WebAgent[]>(loadAgents);
  useLayoutEffect(() => onAgentsChange((next) => {
    // The final logout unmounts ChatApp, so its render cannot dispose the last socket.
    if (!next.length) syncClients([]);
    setAgents(next);
  }), []);
  return agents.length === 0 ? <PairingScreen /> : <ChatApp agents={agents} />;
}

render(<App />, document.getElementById("app")!);
