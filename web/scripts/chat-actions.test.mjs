// Node 24+ from web/: node --test --test-concurrency=2 scripts/chat-actions.test.mjs
import assert from "node:assert/strict";
import { registerHooks } from "node:module";
import test from "node:test";

registerHooks({
  resolve(id, context, resolve) {
    if (context.parentURL?.includes("/src/") && id.startsWith(".") && !id.endsWith(".ts")) id += ".ts";
    return resolve(id, context);
  },
});

const storage = new Map();
globalThis.localStorage = {
  setItem: (k, v) => storage.set(k, v),
  getItem: (k) => storage.get(k) ?? null,
  removeItem: (k) => storage.delete(k),
};
globalThis.document = { documentElement: {} };
globalThis.window = globalThis;
globalThis.WebSocket = class {
  static OPEN = 1;
  readyState = 1;
  sent = [];
  constructor() { globalThis.socket = this; }
  frame(data) { this.onmessage({ data: JSON.stringify(data) }); }
  send(data) { this.sent.push(JSON.parse(data)); }
  close(code = 1006) { this.readyState = 3; this.onclose({ code }); }
};
globalThis.FileReader = class {
  readAsDataURL(file) {
    file.arrayBuffer().then((data) => {
      this.result = "data:;base64," + Buffer.from(data).toString("base64");
      this.onload();
    });
  }
  abort() {}
};

const { GatewayClient } = await import("../src/gateway/GatewayClient.ts");
const { EMPTY_SNAPSHOT, toMessage } = await import("../src/gateway/model.ts");
const { MAX_FILE_BYTES, validFile, canFollowUp } = await import("../src/gateway/composition.ts");
const { excerpt, linksIn, searchMessages, quotedText } = await import("../src/chat/navigation.ts");
const { SavedMessages } = await import("../src/gateway/saved.ts");
const tick = () => new Promise((resolve) => setImmediate(resolve));
const agent = { session_id: "web-session", name: "Example", token: "fake", url: "wss://invalid.example" };
const msg = (id, seq, extra) => ({ type: "message", role: "agent", text: "Hello", chat: "owner", ts: Date.now(), id, seq, ...extra });
const initial = msg("one", 10, { reactions: { agent: "🙂", user: "🙌" } });
function setup(t, extra = {}) {
  const client = new GatewayClient(agent, true);
  t.after(() => client.dispose());
  client.start();
  socket.onopen();
  socket.frame({ type: "welcome", reset: true, seq: 10, revision: 15, history: [initial], reactions: true, ...extra });
  return client;
}
function reconnect(c, extra = {}) {
  if (socket.readyState === 1) socket.close();
  c.wake();
  socket.onopen();
  socket.frame({ type: "welcome", reset: false, seq: 10, revision: 16, reactions: true, ...extra });
}
const last = (c) => c.getSnapshot().messages.at(-1);
const sent = (type) => socket.sent.filter((x) => x.type === type);

test("negotiates reactions, advances revision only on welcome and overlays pending changes on patches", (t) => {
  const c = setup(t);
  assert.deepEqual(socket.sent[0], { type: "hello", last_seq: 0, reactions: true, forget: true, revision: 0, foreground: true });
  assert.deepEqual(last(c).reactions, initial.reactions);
  socket.frame({ type: "reaction", message_id: "one", emoji: null, revision: 30 });
  assert.deepEqual(last(c).reactions, { user: "🙌" });
  c.toggleReaction("one", "❤️");
  const add = sent("reaction")[0];
  assert.ok(add.client_id);
  assert.deepEqual(add, { type: "reaction", chat: "owner", message_id: "one", emoji: "❤️", client_id: add.client_id });
  reconnect(c, { patches: [{ ...initial, reactions: { agent: "😮" }, text: "Updated" }, msg("unloaded", 1)] });
  assert.equal(socket.sent[0].revision, 15);
  assert.deepEqual(sent("reaction"), [add]);
  assert.deepEqual(last(c).reactions, { agent: "😮", user: "❤️" });
  assert.equal(last(c).text, "Updated");
  assert.equal(c.getSnapshot().messages.length, 1);
  socket.frame({ ...add, type: "reaction_ack", ok: true, reactions: { user: "❤️" }, revision: 55 });
  assert.deepEqual(last(c).reactions, { user: "❤️" });
  reconnect(c, { patches: [{ ...initial, reactions: {} }] });
  assert.equal(socket.sent[0].revision, 16);
  assert.deepEqual(last(c).reactions, {});
  assert.deepEqual(sent("reaction"), []);
});

test("reaction replacement, removal, stale and negative ACKs, other chats and concurrent broadcasts", (t) => {
  const c = setup(t);
  c.toggleReaction("one", "🔥");
  c.toggleReaction("one", "🔥");
  const [first, second] = sent("reaction");
  assert.notEqual(first.client_id, second.client_id);
  assert.equal(second.emoji, null);
  socket.frame({ ...first, type: "reaction_ack", ok: true, reactions: { user: "🔥" } });
  socket.frame({ ...second, type: "reaction_ack", ok: true, chat: "wrong", reactions: { user: "🔥" } });
  socket.frame({ type: "reaction", chat: "owner", message_id: "one", actor: "agent", emoji: "👍", reactions: { agent: "👍", user: "🔥" } });
  assert.deepEqual(last(c).reactions, { agent: "👍" });
  socket.frame({ ...second, type: "reaction_ack", ok: false, reactions: { agent: "👍", user: "🔥" } });
  assert.equal(last(c).reactionFailed, true);
  assert.deepEqual(last(c).reactions, { agent: "👍", user: "🔥" });
  socket.frame({ type: "reaction", chat: "owner", actor: "user", message_id: "one", emoji: null, reactions: {} });
  assert.deepEqual(last(c).reactions, {});
  socket.frame({ type: "reaction", chat: "owner", actor: "user", message_id: "one", emoji: "🙂" });
  assert.deepEqual(last(c).reactions, { user: "🙂" });
  socket.frame({ ...initial, reactions: {} });
  assert.deepEqual(last(c).reactions, {});
});

test("legacy gateway sends once, accepts unscoped agent changes and preserves local reaction on old history", (t) => {
  const c = setup(t, { reactions: false });
  c.toggleReaction("one", "👍");
  assert.equal(sent("reaction").length, 1);
  socket.frame({ type: "reaction", message_id: "one", emoji: "🥳" });
  assert.deepEqual(last(c).reactions, { agent: "🥳", user: "👍" });
  reconnect(c, { reactions: false, history: [msg("one", 10)] });
  assert.deepEqual(sent("reaction"), []);
  assert.deepEqual(last(c).reactions, { agent: "🥳", user: "👍" });
});

test("legacy stores retain only a unique Menaka pairing, never a different gateway", async () => {
  const { loadAgent } = await import("../src/store.ts");
  const { validatePayload } = await import("../src/pairing/crypto.ts");
  const menaka = { ...agent, url: "wss://menaka.theom.app/dots/ws", session_id: "menaka" };
  const stored = (...agents) => {
    localStorage.setItem("dots.agents.v1", JSON.stringify(agents));
    return loadAgent();
  };
  assert.deepEqual(stored(agent, menaka), menaka);
  assert.equal(stored(agent), null);
  assert.equal(stored(menaka, { ...menaka, session_id: "other" }), null);
  assert.throws(() => validatePayload({ v: 1, agents: [agent] }));
  assert.throws(() => validatePayload({ v: 1, agents: [menaka, agent] }));
  assert.equal(validatePayload({ v: 1, agents: [menaka] }).agents[0].session_id, "menaka");
  stored();
});

test("legacy chats never enter owner, historical groups retain attribution without actions", t => {
  const other = msg("hidden", 9, { chat: "dot-a" });
  const c = setup(t, { dots: [{ id: "dot-a" }], history: [other, initial] });
  socket.frame({ type: "edit", id: "one", chat: "dot-a", text: "Other" });
  socket.frame(msg("hidden2", 11, { chat: "" }));
  socket.frame(other);
  assert.equal(c.getSnapshot().messages.length, 1);
  assert.equal(last(c).text, "Hello");
  socket.frame(msg("question", 12, { role: "user", room: ["dot-a"] }));
  socket.frame(msg("guest", 13, { speaker: "dot-a", speaker_name: "Guest", turn: "question" }));
  assert.equal(last(c).speaker, "Guest");
  assert.equal(c.send({ text: "Reply", reply: { id: "guest", quote: "Hello" } }), false);
  c.toggleReaction("guest", "👍");
  c.followUp("guest", "continue");
  socket.frame(msg("host", 14, { room: ["dot-a"], turn: "question" }));
  c.followUp("host", "continue");
  assert.deepEqual(sent("message"), []);
  assert.deepEqual(sent("reaction"), []);
  socket.close();
  c.send("Fresh");
  reconnect(c, { history: [other] });
  assert.equal(sent("message").length, 1);
  assert.equal(sent("message")[0].chat, "owner");
  assert.equal(sent("message")[0].text, "Fresh");
});

test("linked reply uses remote ID including attachments, survives retry and does not merge equal text", (t) => {
  const c = setup(t);
  c.send({ text: " same " });
  const [first] = sent("message");
  socket.frame({ type: "ack", client_id: first.client_id, id: "remote", seq: 11 });
  assert.notEqual(last(c).key, last(c).id);
  socket.close();
  c.send({ text: " answer ", reply: { id: "remote", quote: excerpt(last(c)) } });
  const key = last(c).key;
  reconnect(c, { history: [msg("other", 12, { client_id: "another-client", role: "user", text: "> same\n\nanswer" })] });
  assert.deepEqual(sent("message"), [{ type: "message", chat: "owner", client_id: key, reply_to: "remote", text: "> same\n\nanswer" }]);
  reconnect(c, { history: [msg("reply", 13, { role: "user", client_id: key, reply_to: "remote", text: "> same\n\nanswer" })] });
  assert.equal(last(c).replyTo, "remote");
  assert.equal(last(c).key, key);
  assert.equal(excerpt(last(c)), "answer");
  assert.deepEqual(sent("message"), []);
  assert.equal(quotedText(toMessage(msg("file", 14, { text: "> photo.jpg", kind: "file", reply_to: "remote" }))), "photo.jpg");
});

test("file limits, captions, recoverable read and gateway failures, stable retry ID and late ACK", async (t) => {
  const c = setup(t);
  const file = new File(["example"], "photo.jpg", { type: "image/jpeg" });
  assert.equal(validFile({ size: MAX_FILE_BYTES }), true);
  assert.equal(validFile({ size: 0 }), false);
  assert.equal(validFile({ size: MAX_FILE_BYTES + 1 }), false);
  assert.equal(c.send({ text: "x".repeat(50000), file }), false);
  c.send({ file: { size: 1, name: "unreadable" }, text: "" });
  assert.equal(last(c).uploadFailed, true);
  c.recoverFile(last(c).key, false);
  assert.equal(c.getSnapshot().messages.length, 1);
  c.send({ file, text: "Image", reply: { id: "one", quote: "Hello" } });
  await tick();
  const upload = sent("file")[0];
  assert.deepEqual(upload, {
    type: "file", chat: "owner", data: "ZXhhbXBsZQ==", caption: "> Hello\n\nImage",
    reply_to: "one", client_id: last(c).key, name: "photo.jpg", mime: "image/jpeg",
  });
  socket.frame({ type: "error", code: "bad_file", client_id: upload.client_id });
  assert.equal(last(c).uploadFailed, true);
  c.recoverFile(upload.client_id, true);
  await tick();
  assert.deepEqual(sent("file")[1], upload);
  socket.close();
  assert.equal(last(c).uploadFailed, true);
  reconnect(c);
  assert.deepEqual(sent("file"), []);
  socket.frame({ type: "ack", client_id: upload.client_id, id: "remote-file", seq: 11 });
  assert.equal(last(c).uploadFailed, false);
  assert.equal(last(c).id, "remote-file");
  c.recoverFile(upload.client_id, true);
  assert.deepEqual(sent("file"), []);
});

test("attachment retries are reconciled on history by client ID, even if ack was lost", async (t) => {
  const c = setup(t);
  c.send({ file: new File(["x"], "demo.pdf"), text: "" });
  await tick();
  const client_id = last(c).key;
  reconnect(c, { reset: true, history: [msg("remote", 11, { role: "user", kind: "file", client_id })] });
  assert.equal(c.getSnapshot().messages.length, 1);
  assert.equal(last(c).key, client_id);
  assert.equal(last(c).id, "remote");
  assert.deepEqual(sent("file"), []);
});

test("pins, stars, files, clarification answers and drafts are isolated and revoke purges state", async (t) => {
  const c = setup(t);
  c.setDraft({ text: "private draft" });
  c.toggleMark("pin", ["one"]);
  c.toggleMark("star", ["one", "not-a-message"]);
  assert.deepEqual([...new SavedMessages(agent).get("owner").star], ["one"]);
  assert.equal(new SavedMessages({ session_id: "other" }).get("owner").star.size, 0);
  assert.equal(c.getDraft().text, "private draft");
  socket.frame({ type: "clarify", id: "q", seq: 11, question: "Example?" });
  c.answerClarify("q", "private answer");
  c.send({ text: "private caption", file: new File(["x"], "private file") });
  const pending = c.fetchAttachment("one", "file");
  assert.doesNotMatch(JSON.stringify([...storage]), /private|Hello/);
  socket.close(4401);
  await assert.rejects(pending, /closed/);
  await tick();
  assert.deepEqual(sent("file"), []);
  assert.equal(c.getDraft().text, "");
  assert.equal(c.getSnapshot(), EMPTY_SNAPSHOT);
  assert.equal(storage.has("dots.saved.v1:web-session"), false);
});

test("owner clear and logout cancel outstanding operations and forget scoped marks", async (t) => {
  const c = setup(t);
  c.toggleReaction("one", "👍");
  c.toggleMark("pin", ["one"]);
  c.send({ file: new File(["content"], "example"), text: "caption" });
  socket.frame({ type: "main_cleared", result: "ok", seq: 12 });
  assert.equal(c.getSnapshot().messages.length, 0);
  assert.equal(c.getSnapshot().marks.pin.size, 0);
  await tick();
  assert.deepEqual(sent("file"), []);
  reconnect(c);
  assert.deepEqual(sent("reaction"), []);
  t.mock.timers.enable({ apis: ["setTimeout"] });
  c.logout();
  assert.deepEqual(sent("web_revoke"), [{ type: "web_revoke" }]);
  assert.equal(c.getSnapshot(), EMPTY_SNAPSHOT);
  t.mock.timers.tick(3000);
});

test("regenerate and continue send only fresh text, never replaying commands, approvals or tools", (t) => {
  for (const kind of ["regenerate", "continue"]) {
    const c = setup(t, { history: [msg("ask", 9, { role: "user", text: "send secret" }), msg("reply", 10, { turn: "ask", text: "tool secret" })] });
    c.followUp("reply", kind);
    c.followUp("reply", kind);
    const frames = sent("message");
    assert.equal(frames.length, 1);
    assert.ok(frames[0].client_id);
    assert.match(frames[0].text, /text only/);
    assert.doesNotMatch(frames[0].text, /secret|^\//);
    assert.equal(frames[0].reply_to, "reply");
    assert.equal(socket.sent.length, 2);
  }
  for (const extra of [{ final: false }, { kind: "file" }, { kind: "voice" }, { kind: "takeover" }, { control: true }, { reminder: true },
    { role: "user" }, { type: "approval" }, { type: "clarify" }, { text: "/command" }, { action: true }]) {
    const m = toMessage(msg("x", 20, extra));
    assert.equal(canFollowUp({ ...EMPTY_SNAPSHOT, status: "online", messages: [m] }, m), false);
  }
  assert.equal(toMessage({ type: "action", id: "receipt" }), null);
  const c = setup(t, { history: [msg("cmd", 9, { role: "user", text: "/command" }), msg("result", 10, { turn: "cmd" })] });
  c.followUp("result", "continue");
  assert.deepEqual(sent("message"), []);
});

test("local date and keyword combine across captions, transcripts, links, media, documents and marks", () => {
  const ts = new Date(2026, 0, 2, 0, 1).getTime();
  const rows = [
    msg("old", 1, { text: "plan", ts: ts - 120000 }),
    msg("doc", 2, { kind: "file", name: "PLAN.pdf", mime: "application/pdf", ts }),
    msg("photo", 3, { kind: "file", name: "pic.jpg", mime: "image/jpeg", text: "Plan", ts }),
    msg("voice", 4, { kind: "voice", transcript: "Plan a trip", ts }),
    msg("link", 5, { text: "[plan](https://example.org) and https://example.org/", ts }),
  ].map(toMessage);
  const marks = { pin: new Set(["doc"]), star: new Set(["voice"]) };
  const ids = (s) => searchMessages(rows, marks, s, " pLan ", "2026-01-02").map((r) => r.message.id);
  assert.deepEqual(ids("messages"), ["link", "voice", "photo", "doc"]);
  assert.deepEqual(ids("files"), ["doc"]);
  assert.deepEqual(ids("media"), ["voice", "photo"]);
  assert.deepEqual(ids("pinned"), ["doc"]);
  assert.deepEqual(ids("starred"), ["voice"]);
  assert.deepEqual(ids("links"), ["link"]);
  assert.deepEqual(linksIn(rows.at(-1).text), ["https://example.org/"]);
  assert.deepEqual(linksIn("[x](javascript:bad) [y](data:text/html,a) https://user:pass@example.org `https://example.org`"), []);
  assert.equal(excerpt(rows[2]), "pic.jpg Plan");
  assert.match(excerpt(rows[3]), /Plan a trip/);
});

test("timeout keeps the file recoverable with its original ID", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const c = setup(t, { history: [] });
  c.send({ text: "", file: new File(["content"], "example") });
  const key = last(c).key;
  await tick();
  assert.equal(sent("file")[0].chat, "owner");
  t.mock.timers.tick(90000);
  assert.equal(last(c).uploadFailed, true);
  c.recoverFile(key, true);
  await tick();
  assert.deepEqual(sent("file")[0], sent("file")[1]);
  socket.frame({ type: "ack", client_id: key, id: "file", seq: 15, cleared: true });
  assert.equal(c.getSnapshot().messages.length, 0);
});

test("paging search does not duplicate requests or loop when the cursor stops advancing", (t) => {
  const c = setup(t, { has_more: true });
  c.loadOlder();
  c.loadOlder();
  assert.equal(sent("history_page").length, 1);
  assert.equal(sent("history_page")[0].before_seq, 10);
  const photo = msg("photo", 5, { kind: "file", name: "trip.jpg", mime: "image/jpeg", reactions: { user: "❤️" } });
  socket.frame({ type: "history_page", events: [photo], has_more: true });
  assert.deepEqual(c.getSnapshot().messages[0].reactions, photo.reactions);
  c.loadOlder();
  assert.equal(sent("history_page")[1].before_seq, 5);
  socket.frame({ type: "history_page", events: [{ ...photo, reactions: {} }], has_more: true });
  assert.deepEqual(c.getSnapshot().messages[0].reactions, {});
  assert.equal(c.getSnapshot().hasMore, false);
  c.loadOlder();
  assert.equal(sent("history_page").length, 2);
});

test("bulk marking adds missing items, toggles all marked items off and works without storage", (t) => {
  for (const method of ["getItem", "setItem", "removeItem"]) {
    t.mock.method(localStorage, method, () => { throw new Error("storage disabled"); });
  }
  const c = setup(t, { history: [initial, msg("two", 11)] });
  c.toggleMark("pin", ["one"]);
  c.toggleMark("pin", ["two", "one"]);
  assert.deepEqual([...c.getSnapshot().marks.pin], ["one", "two"]);
  c.toggleMark("star", ["two", "one"]);
  c.toggleMark("pin", ["one", "two"]);
  assert.equal(c.getSnapshot().marks.pin.size, 0);
  assert.deepEqual([...c.getSnapshot().marks.star], ["one", "two"]);
  assert.equal(socket.sent.length, 1);
});

test("a busy, stale, unconfirmed or interrupted turn cannot trigger a follow-up", (t) => {
  const c = setup(t);
  socket.frame({ type: "activity", state: "thinking" });
  c.followUp("one", "continue");
  socket.frame({ type: "activity", state: "idle" });
  socket.frame(msg("two", 11));
  c.followUp("one", "continue");
  socket.frame({ type: "tool", id: "tool", seq: 12, state: "running" });
  c.followUp("two", "continue");
  socket.frame({ type: "tool_update", id: "tool", state: "done" });
  socket.frame({ type: "approval", id: "approval", command: "sensitive", seq: 13 });
  c.followUp("approval", "continue");
  socket.close();
  c.followUp("two", "continue");
  assert.deepEqual(sent("message"), []);
  assert.deepEqual(sent("approval"), []);
});
