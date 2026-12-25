// Run npm run build first. Chromium is intercepted locally, with the production
// headers, fake pairing and a synthetic gateway. No live services or dev server.
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { after, before, test } from "node:test";
import { chromium } from "playwright";

const config = JSON.parse(await readFile(new URL("../vercel.json", import.meta.url)));
const headers = Object.fromEntries(config.headers[0].headers.map(({ key, value }) => [key, value]));
let browser;
before(async () => {
  browser = await chromium.launch({ executablePath: process.env.CHROMIUM_PATH });
});
after(async () => browser?.close());

function message(id, text, extra = {}) {
  return { type: "message", id: String(id), role: "agent", text, seq: id, ts: Date.now(), ...extra };
}
function fence(html, language = "html-preview") {
  return "```" + language + "\n" + html + "\n```";
}

async function openChat(t, history = []) {
  const page = await browser.newPage({ viewport: { width: 1120, height: 840 }, locale: "en-US" });
  page.setDefaultTimeout(5000);
  const errors = [];
  const outside = [];
  page.on("pageerror", (error) => errors.push(error.message));
  page.on("console", (msg) => { if (msg.type() === "error") errors.push(msg.text().slice(0, 280)); });
  t.after(async () => {
    if (!t.passed) {
      for (const frame of page.frames()) {
        const body = await frame.locator("body").innerText({ timeout: 500 }).catch(() => "");
        t.diagnostic(frame.url() + " " + body.slice(0, 450));
      }
    }
    await page.close();
    assert.deepEqual(errors, []);
    assert.deepEqual(outside, []);
  });
  await page.context().route("**/*", async (route) => {
    const url = new URL(route.request().url());
    if (url.origin !== "https://menaka.test") {
      outside.push(url.origin);
      return route.abort();
    }
    const path = url.pathname === "/" ? "index.html" : url.pathname.slice(1);
    await route.fulfill({ path: "dist/" + path, headers });
  });
  await page.addInitScript(({ history }) => {
    if (window !== top) return;
    localStorage.setItem("dots.agents.v1", JSON.stringify([{
      session_id: "here", url: "wss://menaka.theom.app/dots/ws", token: "synthetic", agent_id: "a",
      name: "Menaka", species: "galet", palette: "sky", accessory: "none",
    }]));
    Object.defineProperty(navigator, "clipboard", { value: { writeText: async text => { window.copied = text; } } });
    window.requests = [];
    window.WebSocket = class FakeSocket {
      static OPEN = 1;
      readyState = 1;
      constructor() {
        window.frame = (frame) => this.onmessage({ data: JSON.stringify(frame) });
        window.disconnect = () => {
          this.readyState = 3;
          this.onclose({ code: 1006 });
        };
        queueMicrotask(() => this.onopen());
      }
      send(data) {
        const request = JSON.parse(data);
        if (request.type === "hello") window.frame({ type: "welcome", reset: true, history });
        else window.requests.push(request);
      }
    };
  }, { history });
  await page.goto("https://menaka.test/");
  await page.locator(".composer-field textarea").waitFor();
  const emit = frame => page.evaluate((f) => window.frame(f), frame);
  const previews = () => page.evaluate(() => window.requests.filter((f) => f.type === "link_preview"));
  return { page, emit, previews };
}

test("Edited appears only on finalized agent edits, including reconnect patches", async t => {
  const { page, emit } = await openChat(t, [
    message(1, "Earlier", { edited: true }), message(2, "Question", { role: "user", edited: true }),
    message(3, "Writing", { final: false, edited: true }), message(4, "Other"),
  ]);
  const labels = page.getByText("Edited", { exact: true });
  await labels.first().waitFor();
  assert.equal(await labels.count(), 1);
  await emit({ type: "edit", id: "3", text: "Finished", final: true });
  await page.getByText("Finished", { exact: true }).waitFor();
  assert.equal(await labels.count(), 1);
  await emit({ type: "edit", id: "3", text: "Corrected", final: true, edited: true });
  await labels.nth(1).waitFor();
  await emit({ type: "welcome", reset: false, patches: [message(4, "Changed", { edited: true })] });
  await labels.nth(2).waitFor();
  assert.equal(await page.locator(".bubble-agent").count(), 3);
});

test("forgotten messages leave an open browser live and after a reconnect", async t => {
  const { page, emit } = await openChat(t, [
    message(1, "Plum question", { role: "user" }), message(2, "Plum answer"), message(3, "Pear"), message(4, "Fig"),
    message(5, "> Plum answer\n\nThanks", { role: "user", reply_to: "2" }),
  ]);
  await page.getByText("Pear", { exact: true }).waitFor();
  await emit({ type: "forgotten", seqs: [1, 2], ids: ["1", "2"], seq: 6 });
  await emit(message(5, "Thanks", { role: "user" }));
  await page.getByText("Plum answer").first().waitFor({ state: "detached" });
  await page.getByText("Thanks", { exact: true }).waitFor();
  assert.equal(await page.getByText("Plum question", { exact: true }).count(), 0);
  await emit({ type: "welcome", reset: false, history: [], forgotten: [1, 2, 3, 6], forgotten_ids: ["1", "2", "3"] });
  await page.getByText("Pear", { exact: true }).waitFor({ state: "detached" });
  assert.equal(await page.getByText("Fig", { exact: true }).count(), 1);
});

test("a reply being written loses its quote when that message is forgotten", async t => {
  const { page, emit } = await openChat(t, [message(1, "Plum answer"), message(2, "Pear")]);
  await page.locator(".message-options").first().click({ force: true });
  await page.locator(".menu-item").first().click();
  await page.locator(".compose-extra").getByText("Plum answer").waitFor();
  await page.locator("textarea").fill("Thanks");
  await emit({ type: "forgotten", seqs: [1], ids: ["1"], seq: 3 });
  await page.locator(".compose-extra").waitFor({ state: "detached" });
  await page.locator("textarea").press("Enter");
  const sent = await page.waitForFunction(() => window.requests.find(f => f.type === "message"));
  const frame = await sent.jsonValue();
  assert.equal(frame.text, "Thanks");
  assert.equal(frame.reply_to, undefined);
});

test("GFM on both sides and captions, safe links, original copy, local tasks, linked image", async t => {
  const source = [
    "# Review", "", "~~draft~~ **Hello** &amp; $a^2+b^2$", "", "- [x] Read", "- [ ] Reply", "",
    "| Name | Count |", "| --- | ---: |", "| Menaka | 42 |", "",
    fence("const n = 42;", "js"), "", "<details><summary>Steps</summary>\n\n**Done**\n\n</details>", "",
    "[link](https://example.com/a?x=1&amp;y=2) [bad](javascript:alert(1))", "",
    "![sample](https://images.example.com/p.png)", "", '<img src="https://outside.test/leak" onerror="alert(9)">',
  ].join("\n");
  const { page, previews } = await openChat(t, [
    message(1, source, { role: "user" }),
    message(2, "[caption](https://example.org/page)", { kind: "file", name: "x.pdf", mime: "application/pdf" }),
    message(3, "Read https://example.com/ok. [secret](https://user:pass@bad.com/)"),
  ]);
  const user = page.locator(".bubble-user");
  await user.locator(".katex").first().waitFor();
  await user.locator(".hljs-keyword").waitFor();
  assert.equal(await user.locator("del").textContent(), "draft");
  assert.equal(await user.locator(".md-code code").textContent(), "const n = 42;");
  assert.equal(await user.locator("td").last().textContent(), "42");
  assert.equal(await user.locator(".md a").first().getAttribute("href"), "https://example.com/a?x=1&y=2");
  assert.equal(await page.locator(".attachment-caption .md a").getAttribute("rel"), "noopener noreferrer");
  assert.deepEqual(await page.locator(".md a").evaluateAll(nodes => nodes.map(a => a.href)),
    ["https://example.com/a?x=1&y=2", "https://images.example.com/p.png", "https://example.org/page", "https://example.com/ok"]);
  assert.equal(await user.locator("img").count(), 0);
  await user.getByRole("button", { name: "Steps" }).click();
  await user.getByText("Done", { exact: true }).waitFor();
  await user.getByRole("checkbox").last().check();
  if (process.env.RICH_TEST_ARTIFACTS) await page.screenshot({ path: process.env.RICH_TEST_ARTIFACTS + "/markdown.png" });
  await user.locator(".md-original").press("Enter");
  assert.equal(await page.evaluate(() => window.copied), source);
  assert.deepEqual(await previews(), []);
  assert.equal(await page.evaluate(() => window.requests.some(f => ["edit", "message"].includes(f.type))), false);
});

test("completed agent preview, scripts, autosizing, theme, zoom, mobile cap, source toggle", async t => {
  const html = `<!doctype html><style>button{color: var(--accent)}</style>
    <button id="test">More</button><output id="result">0</output><div id="box"></div>
    <input id="price" type="range" value="3" oninput="result.textContent = this.value * 2">
    <canvas id="plot" width="8" height="8"></canvas>
    <script>
      document.getElementById("test").addEventListener("click", () => {
        document.querySelector("#result").textContent = "1";
        document.querySelector("#box").style.height = "650px";
      });
      const ctx = plot.getContext("2d");
      ctx.fillStyle = "red";
      ctx.fillRect(0,0,8,8);
      result.textContent = "ready";
    </script>`;
  const text = fence(html, "html-preview height=240") + "\n\nRead https://example.org/full";
  const { page, emit, previews } = await openChat(t, [message(1, text.slice(0, -2), { final: false })]);
  assert.equal(await page.locator(".md a, iframe").count(), 0);
  assert.deepEqual(await previews(), []);
  await emit({ type: "edit", id: "1", final: true, text });
  const frame = page.locator("iframe");
  await frame.waitFor();
  assert.equal(await frame.getAttribute("sandbox"), "allow-scripts");
  assert.equal((await frame.getAttribute("srcdoc")).includes("result.textContent"), false);
  const inside = page.frameLocator("iframe");
  await inside.getByText("ready").waitFor();
  assert.equal(await inside.locator("button").evaluate(el => getComputedStyle(el).color), "rgb(23, 100, 214)");
  assert.equal(await inside.locator("#plot").evaluate(el => el.getContext("2d").getImageData(0, 0, 1, 1).data[0]), 255);
  await inside.locator("#price").press("ArrowRight");
  assert.equal(await inside.locator("#result").textContent(), "8");
  await inside.locator("#test").click();
  assert.equal(await inside.locator("#result").textContent(), "1");
  await page.waitForFunction(() => document.querySelector("iframe").offsetHeight >= 650);
  await page.evaluate(() => window.postMessage({ type: "menaka:height", height: 9999 }, "*"));
  await page.getByRole("button", { name: "Full screen" }).click();
  await page.getByRole("button", { name: "Zoom in" }).click();
  assert.equal(await frame.evaluate(el => el.style.zoom), "1.25");
  await page.getByRole("button", { name: "Exit full screen" }).click();
  assert.ok(await frame.evaluate(el => el.offsetHeight < 800));
  await page.setViewportSize({ width: 360, height: 700 });
  await page.evaluate(() => document.querySelector(".chat").style.setProperty("--dot-deep", "#123456"));
  await page.frames()[1].waitForFunction(() => getComputedStyle(document.querySelector("button")).color === "rgb(18, 52, 86)");
  assert.equal(await frame.evaluate(el => el.offsetHeight), 240);
  assert.equal(await page.locator(".thread").evaluate(el => el.scrollWidth <= el.clientWidth), true);
  if (process.env.RICH_TEST_ARTIFACTS) await page.screenshot({ path: process.env.RICH_TEST_ARTIFACTS + "/mobile.png" });
  await page.getByRole("button", { name: "Source" }).click();
  assert.equal(await page.locator("iframe").count(), 0);
  await page.locator(".md-code .md-copy").last().click();
  assert.equal(await page.evaluate(() => window.copied), html);
  await page.getByRole("button", { name: "Render", exact: true }).click();
  await inside.getByText("ready").waitFor();
});

test("HTML is inert by default except completed agent html-preview, no native navigation or parent bindings", async t => {
  const unsafe = `<meta http-equiv="refresh" content="0;url=https://outside.test/nav">
    <link rel="preload" href="https://outside.test/secret"><iframe src="https://outside.test/"></iframe>
    <form action="https://outside.test/"><input type="file"></form><a href="https://outside.test/">link</a>
    <img src="https://outside.test/image"><script src="https://outside.test/script"></script>
    <button onclick="this.textContent='clicked'">Click</button><output id="statusText"></output>
    <script>statusText.textContent = [typeof parent, typeof location, typeof fetch, typeof WebSocket, typeof localStorage, typeof open].join(" ");</script>`;
  const { page } = await openChat(t, [
    message(1, fence(unsafe, "html")), message(2, fence("<div>User</div>"), { role: "user" }),
  ]);
  assert.equal(await page.locator("iframe").count(), 0);
  assert.equal(await page.getByRole("button", { name: "Render" }).count(), 2);
  await page.getByRole("button", { name: "Render" }).first().click();
  const frame = page.frameLocator("iframe");
  await frame.getByText(Array(6).fill("undefined").join(" ")).waitFor();
  assert.equal(await frame.locator("body").locator("a[href], img[src], iframe, form, script, [onclick], [type=file], link, meta").count(), 0);
  await frame.getByText("Click", { exact: true }).click();
  await frame.getByText("clicked", { exact: true }).waitFor();
  assert.equal(page.url(), "https://menaka.test/");
});

test("HTML attachment uses the paired file socket once and previews only on click", async t => {
  const { page, emit } = await openChat(t, [message(1, "", { kind: "file", name: "demo.html", size: 100, mime: "text/html" })]);
  assert.equal(await page.locator("iframe").count(), 0);
  await page.getByRole("button", { name: "HTML preview" }).click();
  assert.equal(await page.evaluate(() => window.requests.filter(f => f.type === "file_get").length), 1);
  await emit({ type: "file_data", id: "1", mime: "text/html", data: Buffer.from("<h1>From attachment</h1>").toString("base64") });
  await page.frameLocator("iframe").getByText("From attachment").waitFor();
});

test("draft links stay local through debounce and deletion, sent links remain clickable", async t => {
  const { page } = await openChat(t, [message(1, "https://history.example.org/read")]);
  const composer = page.locator(".composer-field textarea");
  const draft = "https://example.org/unsent?private=1";
  await composer.fill(draft);
  // Advance past the former draft preview debounce before erasing the URL.
  await page.waitForTimeout(800);
  await composer.fill("");
  assert.equal(await page.evaluate(() => JSON.stringify(window.requests).includes("example.org")), false);
  const sent = "https://example.org/published#part";
  await composer.fill(sent);
  await composer.press("Enter");
  await page.locator(".bubble-user a").waitFor();
  assert.equal(await page.locator(".bubble-user a").getAttribute("href"), sent);
  const requests = await page.evaluate(() => window.requests.filter(f => f.type !== "presence"));
  assert.deepEqual(requests.map(f => [f.type, f.chat, f.text]), [["message", "owner", sent]]);
});

test("group history keeps its speaker and has no path to reply or react", async t => {
  const { page, emit } = await openChat(t, [
    message(1, "Old request", { role: "user", room: ["dot-a"] }),
    message(2, "Archived message from our earlier group discussion", { speaker: "dot-a", speaker_name: "Guest" }),
    message(3, "Hidden", { chat: "dot-a" }),
  ]);
  await emit({ type: "dots", dots: [{ id: "dot-a", name: "Other" }] });
  await page.getByText("Group history · Guest").waitFor();
  assert.equal(await page.getByText("Hidden").count(), 0);
  assert.equal(await page.locator(".message-options, .dot-switcher, .agent-item").count(), 0);
  await page.getByText("Archived message from our earlier group discussion").dblclick({ position: { x: 8, y: 8 } });
  assert.equal(await page.evaluate(() => window.requests.some(f => f.type === "reaction")), false);
});

test("unfinished, quoted and decorated fences remain source, only one preview starts automatically", async t => {
  const demo = fence("<strong>Sample</strong>");
  const { page, emit } = await openChat(t, [
    message(1, demo.split("\n").map(line => "> " + line).join("\n")),
    message(2, fence("<b>Example</b>", "html-preview title")),
    message(3, demo.replace(/\n```$/, "\n``")),
    message(4, "<details open>\n\n" + demo + "\n\n</details>"),
  ]);
  assert.equal(await page.locator("iframe").count(), 0);
  assert.equal(await page.getByRole("button", { name: "Render" }).count(), 0);
  await emit(message(5, demo + "\n\n" + demo));
  await page.frameLocator("iframe").getByText("Sample", { exact: true }).waitFor();
  assert.equal(await page.locator("iframe").count(), 1);
  assert.equal(await page.getByRole("button", { name: "Render" }).count(), 1);
});

test("script execution budget interrupts unbounded work and keeps the chat usable", async t => {
  const { page } = await openChat(t, [message(1, fence("<h2>Chart</h2><script>while(true){}</script>"))]);
  await page.locator(".md-limited").waitFor();
  await page.getByRole("button", { name: "Source" }).click();
  await page.locator("textarea").fill("Still responsive");
  assert.equal(await page.locator("textarea").inputValue(), "Still responsive");
});
