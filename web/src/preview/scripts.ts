import variant from "@jitl/quickjs-asmjs-mjs-release-sync";
import { newQuickJSWASMModuleFromVariant } from "quickjs-emscripten-core";
import api from "./dom.guest";

const readable = new Set(["textContent", "innerText", "value", "checked", "disabled", "hidden", "className", "id", "width", "height", "clientWidth", "clientHeight"]);
const paint = new Set(["fillStyle", "strokeStyle", "lineWidth", "font", "textAlign", "textBaseline", "globalAlpha", "lineCap", "lineJoin"]);
const draw = new Set(["clearRect", "fillRect", "strokeRect", "beginPath", "closePath", "moveTo", "lineTo", "arc", "rect", "ellipse",
  "bezierCurveTo", "quadraticCurveTo", "stroke", "fill", "fillText", "strokeText", "translate", "scale", "rotate", "save", "restore"]);

// The guest has its own JS heap, no window bindings, no fetch, location, storage
// or native events. The only bridge is a closed set of primitive operations.
export async function runScripts(scripts: string[], handlers: [Element, string, string][], warn: () => void) {
  const QuickJS = await newQuickJSWASMModuleFromVariant(variant);
  const vm = QuickJS.newContext();
  vm.runtime.setMemoryLimit(8 * 1024 * 1024);
  vm.runtime.setMaxStackSize(256 * 1024);
  let deadline = 0;
  vm.runtime.setInterruptHandler(() => performance.now() > deadline);
  const nodes: Element[] = [document.body, document.body];
  function index(node: Element | null) {
    if (!node) return null;
    if (node === document.body) return 1;
    const id = nodes.indexOf(node);
    if (id >= 0) return id;
    if (nodes.length >= 4096) return null;
    return nodes.push(node) - 1;
  }

  function command(input: string) {
    if (input.length > 32_768 || performance.now() > deadline) return;
    const args = JSON.parse(input);
    if (!Array.isArray(args) || !args.every((v) => ["number", "string", "boolean"].includes(typeof v))) return;
    const [id, op, name, value] = args;
    const node = nodes[id];
    if (!Number.isInteger(id) || !node) return;
    switch (op) {
      case "first": return index(node.querySelector(name));
      case "all": return Array.from(node.querySelectorAll(name), index);
      case "id": return index(document.body.querySelector("#" + CSS.escape(name)));
      case "create":
        if (/^(div|span|p|li|ul|button|strong|em|small|output)$/i.test(name)) return index(document.createElement(name));
        break;
      case "append": if (Number.isInteger(name) && name > 1) node.appendChild(nodes[name]); break;
      case "remove": if (id > 1) node.remove(); break;
      case "attribute":
        if (value === undefined) return node.getAttribute(name);
        if (/^(?:aria-[\w-]+|data-[\w-]+|title|class|id|fill|stroke|opacity|d|transform|x|y|cx|cy|r)$/i.test(name)) node.setAttribute(name, value);
        break;
      case "class":
        if (["add", "remove", "toggle", "contains"].includes(name)) return Reflect.apply(Reflect.get(node.classList, name), node.classList, args.slice(3));
        break;
      case "style": {
        if (!(node instanceof HTMLElement || node instanceof SVGElement) || typeof name !== "string") break;
        const key = name.replace(/[A-Z]/g, (c: string) => "-" + c.toLowerCase());
        if (value === undefined) return node.style.getPropertyValue(key);
        node.style.setProperty(key, value);
        break;
      }
      case "prop":
        if (!readable.has(name)) break;
        if (value === undefined) {
          const result = Reflect.get(node, name);
          return typeof result === "object" ? null : result;
        }
        if (name === "width" || name === "height") {
          if (node instanceof HTMLCanvasElement) Reflect.set(node, name, Math.max(1, Math.min(2048, Number(value))));
        } else if (!name.startsWith("client")) Reflect.set(node, name, value);
        break;
      case "paint":
      case "draw": {
        if (!(node instanceof HTMLCanvasElement) || node.width > 2048 || node.height > 2048) break;
        const context = node.getContext("2d");
        if (context && op === "paint" && paint.has(name)) Reflect.set(context, name, value);
        if (context && op === "draw" && draw.has(name)) Reflect.apply(Reflect.get(context, name), context, args.slice(3));
        break;
      }
    }
  }

  const bridge = vm.newFunction("__dom", (input) => {
    try {
      if (input && vm.typeof(input) === "string") return vm.newString(JSON.stringify(command(vm.getString(input)) ?? null));
    } catch {
      // An invalid selector or unsupported operation cannot escape into the host.
    }
    return vm.newString("null");
  });
  vm.setProp(vm.global, "__dom", bridge);
  bridge.dispose();
  function execute(code: string) {
    const result = vm.evalCode(code, "preview.js", { type: "global" });
    if (result.error) {
      result.error.dispose();
      warn();
    } else result.value.dispose();
  }

  deadline = performance.now() + 500;
  execute(api);
  for (const element of document.body.querySelectorAll("[id]")) {
    if (performance.now() > deadline) return warn();
    const name = JSON.stringify(element.id);
    execute(`if (!(${name} in globalThis)) globalThis[${name}] = __element(${index(element)});`);
  }
  for (const [element, event, body] of handlers) {
    if (performance.now() > deadline) return warn();
    if (element.isConnected) execute(`__element(${index(element)}).${event} = function(event){\n${body}\n};`);
  }
  for (const code of scripts) {
    if (performance.now() > deadline) return warn();
    execute(code);
  }
  for (const event of ["click", "input", "change"]) {
    document.body.addEventListener(event, (e) => {
      const path = e.composedPath().filter((item): item is Element => item instanceof Element && item !== document.documentElement);
      deadline = performance.now() + 100;
      execute(`__dispatch("${event}", ${JSON.stringify([...path.map(index), 0])})`);
    });
  }
  window.addEventListener("pagehide", () => vm.dispose(), { once: true });
}
