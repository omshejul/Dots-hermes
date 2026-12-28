import { render } from "preact";
import "../src/styles/theme.css";
import "../src/chat/chat.css";
import "../src/chat/actions.css";
import "./viewer.css";
import { AppChat } from "./AppChat";
import { Instagram } from "./Instagram";

const instagram = location.pathname === "/instagram";
document.title = instagram ? "Instagram · Menaka" : "Menaka";
render(instagram ? <Instagram /> : <AppChat />, document.getElementById("app")!);
