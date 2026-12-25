import { render } from "preact";
import { useLayoutEffect, useState } from "preact/hooks";
import "./styles/theme.css";
import { loadAgent, onAgentChange } from "./store";
import { PairingScreen } from "./pairing/PairingScreen";
import { ChatApp } from "./chat/ChatApp";

function App() {
  const [agent, setAgent] = useState(loadAgent);
  useLayoutEffect(() => onAgentChange(setAgent), []);
  return agent ? <ChatApp key={agent.session_id} agent={agent} /> : <PairingScreen />;
}

render(<App />, document.getElementById("app")!);
