"""Relay Menaka tool calls to one paired Android client. Never persist locations."""
import asyncio
from contextlib import contextmanager
import hashlib
import json
import os
import re
from pathlib import Path
import uuid
import time


_instagram_turns = {}


@contextmanager
def instagram_turn(role, callback):
    """Bind tools to one verified Instagram conversation until this turn ends."""
    token = "ig-" + uuid.uuid4().hex
    _instagram_turns[token] = (role, callback)
    try:
        yield token
    finally:
        del _instagram_turns[token]


MAX_SEND_BYTES = 20 * 1024 * 1024
# The phone or server stopped before anything left. Every other outcome may have been delivered.
UNSENT = {"failed", "rejected", "expired", "busy", "invalid", "invalid_draft", "invalid_turn", "no_current_request",
          "check_sms_access_and_default_sim", "composer_unavailable"}
NOT_SENT = ("Nothing was sent. Tell her briefly. You may offer to try again or another way, such as email. "
            "Wait for her yes.")
UNCERTAIN = ("This may have been sent. Never send it again by any route. You may read the destination chat, sent mail "
             "or Drive permissions to check. Tell her what you found.")
CLOCK_UNKNOWN = {"status": "unconfirmed", "instruction": "Check Clock. Do not repeat or add a reminder."}
GUIDANCE = {
    "missing_place": "Offer to save the named place in Menaka before trying a new request.",
    "location_permission": "Ask her to allow precise location all the time for Menaka.",
    "location_disabled": "Ask her to turn on phone location.",
    "check_sms_access_and_default_sim": "Ask her to allow SMS access and choose a default texting SIM.",
    "contact_unavailable": "Ask for a single phone number or email address.",
    "location_not_saved": "Ask her to check phone location access and Google Play services. Nothing scheduled.",
    "ambiguous": "Ask which pending message she means. Nothing changed.",
    "closed": "No matching pending send remains. Do not recreate it. Ask for a fresh request only if needed.",
    "changed": "The pending message changed. Nothing replaced. A fresh request is needed.",
    "expired": "The question expired. No new approval. Never repeat it automatically.",
    "cancelled": "Respect the decline. No change. Do not repeat the question.",
    "superseded": "A new message superseded the question. No change.",
    "stale": "This request is no longer current. Nothing changed.",
    "already": "The same message is already scheduled. Do not make a duplicate.",
    "unavailable": "No change. The phone could not verify the pending message. Do not try another route.",
}
ANSWERS = {"yes": True, "yes!": True, "yes.": True, "yes please": True, "no": False, "no.": False, "cancel": False}
SWITCH = re.compile(r"(?:(?:can|could|would) you )?(?:please )?(?:use |send (?:on |via )?)?"
                    r"(whatsapp|sms)(?: (?:him|her|it))? instead(?: please)?[?!.]?", re.I)


def report_fault(code):
    try:
        if __package__:
            from .messaging_diagnostics import report
        else:
            from messaging_diagnostics import report
        report(code)
    except Exception:
        pass  # Diagnostics must never change a message decision.


def safe_update(text: str) -> bool:
    """One readable line for the private chat, never a control marker such as [WORKING]."""
    return (isinstance(text, str) and 0 < len(text) <= 180 and text == text.strip() and text.isprintable()
            and any(c.isalpha() for c in text) and not re.fullmatch(r"\[.*\]", text))


BROWSERS = ("browser", "work_browser")
SPECIALISTS = ("personal", "work", "care", "auditor", "planning")


def work_request(args):
    """Drop an unsuitable optional note so the adapter can use its localized update."""
    if args.keys() - {"tool", "owner_turn", "kind", "brief", "job", "update", "browser_action"}:
        return None
    turn, kind = args.get("owner_turn"), args.get("kind")
    brief, job = args.get("brief", ""), args.get("job", "")
    update = args.get("update", "")
    if not all(isinstance(value, str) for value in (turn, kind, brief, job, update)) or not turn.strip():
        return None
    if "browser_action" in args and (kind not in BROWSERS or type(args["browser_action"]) is not bool):
        return None
    if kind == "update":
        return args if safe_update(update) and not (brief or job) else None
    if kind == "drafts":
        return args if not (brief or job or update) else None
    if kind == "status":
        return args if not (brief or update) and (not job or re.fullmatch(r"[0-9a-f]{32}", job)) else None
    if kind not in ("inbox", "research", *BROWSERS, "review", *SPECIALISTS) or job or len(brief) > 700 or not brief.strip():
        return None
    return dict(args, update="") if update and not safe_update(update) else args


def work_unconfirmed():
    return {"status": "unconfirmed", "instruction": "Do not retry automatically."}


def valid_call_number(number):
    return isinstance(number, str) and re.fullmatch(r"\+[1-9][0-9]{6,14}", number) is not None


def call_request(number, since_ms):
    now = int(time.time()*1000)
    if valid_call_number(number) and type(since_ms) is int and now-86_400_000 <= since_ms <= now:
        return dict(tool="get_device_info", sections=["calls"], call_number=number, call_since_ms=since_ms)


def call_status(result):
    calls = result.get("calls")
    if isinstance(calls, dict) and "error" not in result and "error" not in calls:
        if calls.get("status") in ("attempted", "positive_duration", "no_match"):
            return calls["status"]
    return "unknown"


ROUTINE_GROUPS = {
    "phone": ("first_use", "last_use", "use_minutes"),
    "battery": ("low_battery", "charging_start", "charging_end"),
    "places": ("arrive_home", "leave_home", "arrive_work", "leave_work"),
    "reminders": ("reminder_done", "reminder_later", "reminder_snoozed", "reminder_closed", "commitment_done"),
    "responses": ("suggestion_replied", "suggestion_dismissed", "suggestion_unanswered", "suggestion_appreciated"),
}


def routine_summary(result, focus):
    """Only fixed categories, counts and local clock times may reach the planner."""
    data = result.get("routines")
    if ("error" in result or not isinstance(data, dict) or "error" in data or data.get("window_days") != 30):
        return {}
    summary = {}
    for period in ("weekday", "weekend", "exceptional", "today"):
        bucket = data.get(period)
        if not isinstance(bucket, dict):
            continue
        for group, names in ROUTINE_GROUPS.items():
            rows = bucket.get(group)
            if focus not in ("all", group) or not isinstance(rows, dict):
                continue
            for name in names:
                row = rows.get(name)
                if not isinstance(row, dict):
                    continue
                today = period == "today"
                limits = {"events": 10000, "minutes": 1440} if today else {"events": 10000, "days": 30, "median_minutes": 1440}
                fields = {k: row[k] for k, limit in limits.items() if type(row.get(k)) is int and 0 <= row[k] <= limit}
                clock = "time" if today else "typical_time"
                if isinstance(row.get(clock), str) and re.fullmatch(r"(?:[01][0-9]|2[0-3]):[0-5][0-9]", row[clock]):
                    fields[clock] = row[clock]
                if fields:
                    summary.setdefault(period, {}).setdefault(group, {})[name] = fields
    if "today" in summary and type(data.get("today_exceptional")) is bool:
        summary["today_exceptional"] = data["today_exceptional"]
    battery = data.get("battery_now")
    if (focus in ("all", "battery") and isinstance(battery, dict) and type(battery.get("percent")) is int
            and 0 <= battery["percent"] <= 100 and type(battery.get("charging")) is bool):
        summary["battery_now"] = dict(percent=battery["percent"], charging=battery["charging"])
        if type(battery.get("unplugged")) is bool:
            summary["battery_now"]["unplugged"] = battery["unplugged"]
    return dict(summary, window_days=30) if summary else {}


TIMING = {"call_state": ("busy", "idle"), "sleep": ("asleep", "awake"),
          "activity": ("walking", "running", "cycling", "in_vehicle", "still")}
EXTRA = set(TIMING) | {"bluetooth", "notifications"}


def phone_hint(key, data):
    """Project only known, bounded values into a private tool reply."""
    unknown = {"state": "unknown"}
    if not isinstance(data, dict):
        return unknown
    if "error" in data:
        error = data["error"]
        return {"error": error if error in ("sharing_off", "open_menaka", "android_permission_required",
                "android_notification_access_required", "notification_listener_unavailable",
                "bluetooth_unavailable", "bluetooth_changed") else "unavailable"}
    if key in TIMING:
        state = data.get("state")
        out = {"state": state} if state in TIMING[key] else unknown
        for field in ("observed_at", "last_sleep_start", "last_sleep_end"):
            if (field == "observed_at" or key == "sleep") and isinstance(value := data.get(field), str) and re.fullmatch(
                    r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z", value):
                out[field] = value
        return out
    if key == "bluetooth" and isinstance(data.get("connected_kinds"), list) and type(data.get("enabled")) is bool:
        return dict(enabled=data["enabled"], partial=data.get("partial") is not False, connected_kinds=[
            x for x in ("car_audio", "headphones", "watch", "other") if x in data["connected_kinds"]])
    if key == "notifications" and isinstance(data.get("active"), list):
        return {"active": [{k: item[k] for k in ("kind", "package", "age_minutes")} for item in data["active"][:8]
                if isinstance(item, dict) and item.get("kind") in ("cab_arrival","delivery","missed_call","payment","important")
                and isinstance(item.get("package"), str) and re.fullmatch(r"[A-Za-z0-9_.]{1,120}", item["package"])
                and type(item.get("age_minutes")) is int and 0 <= item["age_minutes"] <= 120]}
    return unknown


class AgentRelay:
    """Private operator socket. No chat contents or credentials go back to the caller."""
    TARGETS = {"app": None, "instagram-om": "friend", "instagram-shruti": "owner"}

    def __init__(self, adapter):
        self.adapter = adapter
        self.db = adapter.reminders.db
        self.workers = {}
        self.closed = False

    async def start(self, home):
        self.db.execute("""CREATE TABLE IF NOT EXISTS agent_relays(
            target TEXT, id TEXT, digest TEXT, instruction TEXT, state TEXT, PRIMARY KEY(target,id))""")
        # A process may have stopped between a chat write and recording its receipt.
        self.db.execute("UPDATE agent_relays SET state='unconfirmed',instruction=NULL WHERE state='running'")
        path = home / "menaka-agents.sock"
        path.unlink(missing_ok=True)
        self.server = await asyncio.start_unix_server(self.handle, path=str(path), limit=128*1024,
                                                       start_serving=False)
        os.chmod(path, 0o600)
        await self.server.start_serving()
        for target, in self.db.execute("SELECT DISTINCT target FROM agent_relays WHERE state='queued'"):
            self.wake(target)

    def close(self):
        self.closed = True
        if hasattr(self, "server"):
            self.server.close()
        for worker in self.workers.values():
            worker.cancel()

    async def handle(self, reader, writer):
        try:
            try:
                line = await asyncio.wait_for(reader.readline(), 3)
                status = self.request(json.loads(line)) if line.endswith(b"\n") else "invalid"
            except (ValueError, RecursionError, TimeoutError):
                status = "invalid"
            except Exception:
                status = "unconfirmed"
            writer.write(json.dumps({"status": status}).encode() + b"\n")
            await writer.drain()
        except OSError:
            pass
        finally:
            writer.close()

    def request(self, body):
        if self.closed:
            return "unavailable"
        if not isinstance(body, dict) or body.keys() - {"id", "target", "text"}:
            return "invalid"
        target, rid = body.get("target"), body.get("id")
        if (not isinstance(target, str) or target not in self.TARGETS or
                not isinstance(rid, str) or not re.fullmatch("[0-9a-f]{32}", rid)):
            return "invalid"
        row = self.db.execute("SELECT state,digest FROM agent_relays WHERE target=? AND id=?", (target, rid)).fetchone()
        if "text" not in body:
            if row and row[0] == "delegated" and self.TARGETS[target]:
                from .instagram_bridge import live_channel
                if live_channel and (result := live_channel.relay_result(self.TARGETS[target], rid)):
                    self.db.execute("UPDATE agent_relays SET state=? WHERE target=? AND id=?", (result, target, rid))
                    return result
            return row[0] if row else "unknown"
        text = body["text"]
        if not isinstance(text, str) or not text.strip() or len(text) > 16000:
            return "invalid"
        digest = hashlib.sha256(text.encode()).hexdigest()
        if row:
            return row[0] if row[1] == digest else "conflict"
        self.db.execute("INSERT INTO agent_relays VALUES(?,?,?,?,'queued')", (target, rid, digest, text))
        self.wake(target)
        return "queued"

    def wake(self, target):
        if target not in self.workers or self.workers[target].done():
            self.workers[target] = asyncio.create_task(self.run(target))

    async def run(self, target):
        # One FIFO per destination. A busy app never holds up either Instagram session.
        role = self.TARGETS[target]
        while not self.closed:
            row = self.db.execute("""SELECT id,instruction FROM agent_relays
                WHERE target=? AND state='queued' ORDER BY rowid LIMIT 1""", (target,)).fetchone()
            if not row:
                return
            rid, text = row
            if role:
                from . import instagram_bridge
                channel = instagram_bridge.live_channel
                if channel is None:
                    await asyncio.sleep(3)
                    continue
            self.db.execute("UPDATE agent_relays SET state='running' WHERE target=? AND id=?", (target, rid))
            try:
                if role:
                    outcome = await channel.relay_from_t3(role, rid, text)
                else:
                    outcome = await self.adapter.relay_from_t3(rid, text)
            except Exception:
                outcome = "unconfirmed"
            if outcome == "busy":  # Explicit refusal before admission is the only safe retry.
                self.db.execute("UPDATE agent_relays SET state='queued' WHERE target=? AND id=?", (target, rid))
                await asyncio.sleep(3)
            else:
                self.db.execute("UPDATE agent_relays SET state=?,instruction=NULL WHERE target=? AND id=?",
                                (outcome, target, rid))


class PlaceBridge:
    def __init__(self, adapter):
        self.adapter = adapter
        self.pending = {}
        self.secret_pending = None
        self.review = None
        self.draft_turn = None
        self.clock_writes = set()

    def routine_consent(self):
        return self.phone_consent("routines")

    def phone_consent(self, key):
        if "owner" in getattr(self.adapter, "_rooms", {}):
            return None
        phones = [c for ws, c in self.adapter._clients.items()
                  if c.get("web") is None and c.get("device_info") and not ws.closed]
        if len(phones) == 1 and phones[0].get("native"):
            return phones[0].get(key)

    def owner_turn(self, ws, event_id):
        client = self.adapter._clients.get(ws, {})
        self.draft_turn = None
        self.clock_writes.clear()
        if self.secret_pending:
            self.secret_cancel(self.secret_pending[0])
        if self.review and not self.review.get("answered") and not self.review["future"].done():
            self.review["future"].set_result({"error": "superseded"})
        if event_id and client.get("web") is None and client.get("drafts") and client.get("foreground"):
            self.draft_turn = (ws, event_id, time.monotonic() + 180)

    async def start(self, home):
        path = home / "menaka-places.sock"
        path.unlink(missing_ok=True)
        self.server = await asyncio.start_unix_server(self.handle, path=str(path))
        os.chmod(path, 0o600)
        if getattr(self.adapter, "_agent_name", "") == "Menaka":
            self.agents = AgentRelay(self.adapter)
            await self.agents.start(home)

    def close(self):
        if hasattr(self, "agents"):
            self.agents.close()
        if self.secret_pending:
            self.secret_cancel(self.secret_pending[0])
        if hasattr(self, "server"):
            self.server.close()
        for _, future, _ in self.pending.values():
            if not future.done():
                future.set_result({"error": "Phone disconnected."})

    def disconnected(self, ws):
        self.secret_cancel(ws)
        if self.draft_turn and self.draft_turn[0] is ws:
            self.draft_turn = None
        for owner, future, _ in self.pending.values():
            if owner is ws and not future.done():
                future.set_result({"error": "Phone disconnected."})

    def receive(self, ws, frame):
        ref = frame.get("ref")
        pair = self.pending.get(ref) if isinstance(ref, str) else None
        if (pair and pair[0] is ws and not pair[1].done() and isinstance(frame.get("result"), dict)
                and frame.get("type", "place_result") == pair[2]):
            pair[1].set_result(frame["result"])

    def _latest(self, question, before_review=False):
        # Ignore tool progress, but never answer across an intervening conversation.
        history = self.adapter._history
        event = history.get(question)
        if not event or event["seq"] <= history.reset_seq:
            return False
        after = history.after("owner", event["seq"], 64)
        if len(after) == 64:
            return False
        for row in after:
            if (before_review and row.get("role") == "agent" and row.get("turn") == question
                    and row["type"] == "message" and (not row.get("reminder") or row.get("work_update"))):
                continue  # Same-turn preamble, before the actual confirmation.
            if row["type"] in ("message", "approval", "clarify"):
                return False
        return True

    def private_turn(self, turn):
        a = self.adapter
        if (not isinstance(turn, str) or not turn or a._turns.get("owner") != turn or "owner" in a._rooms
                or not self._latest(turn, before_review=True)):
            return False
        msg = a._history.get(turn)
        return (msg.get("type") == "message" and msg.get("role") == "user" and msg.get("chat") == "owner"
                and not any(msg.get(k) for k in ("room", "speaker", "control"))
                and not (msg.get("text") or "").lstrip().startswith("/"))

    async def question(self, ws, frame):
        review = self.review
        if (not review or ws is not review["ws"] or frame.get("ref") != review["ref"]
                or review.get("question") or review["future"].done()):
            return
        text = frame.get("text")
        if (not isinstance(text, str) or not 1 <= len(text) <= 9000 or
                self.adapter._turns.get("owner") != review["turn"] or not self._latest(review["turn"], before_review=True)):
            review["future"].set_result({"error": "stale"})
            return
        question = "review-" + review["ref"]
        review.update(question=question, text=text, until=time.monotonic() + 70)
        event = self.adapter._history.add(dict(type="message", role="agent", id=question,
            chat="owner", final=True, control=True, reminder=True, exchange=review["turn"], text=text, ts=int(time.time()*1000)))
        await self.adapter._push(event)

    def take_answer(self, ws, frame):
        review = self.review
        if not review or not review.get("question") or review["future"].done() or review.get("answered"):
            return None
        if (ws is not review["ws"] or frame.get("chat") != "owner" or frame.get("room") or "reply_to" in frame
                or not frame.get("client_id") or frame.get("review_id") != review["question"]):
            return None
        client = self.adapter._clients.get(ws, {})
        text = frame.get("text")
        if (client.get("web") is not None or not client.get("foreground") or not client.get("chat_consent")
                or self.adapter._turns.get("owner") != review["turn"] or time.monotonic() >= review["until"]
                or not self._latest(review["question"])
                or self.adapter._history.get(review["question"])["text"] != review["text"]
                or not isinstance(text, str) or text.strip().lower() not in ANSWERS):
            return None
        review["answered"] = True
        review["accepted"] = ANSWERS[text.strip().lower()]
        return dict(type="draft_decision", ref=review["ref"], client_id=frame["client_id"],
                    yes=ANSWERS[text.strip().lower()])

    def _recover_switch(self, args, turn):
        # A short channel correction may arrive as a fresh send with a missing monitor ID.
        # Only classify the actual current owner text. Never infer consent from it.
        history = getattr(self.adapter, "_history", None)
        event = history.get(turn) if history else None
        if not event or event.get("role") != "user" or event.get("chat") != "owner":
            return args
        match = SWITCH.fullmatch(event.get("text", "").strip())
        if match:
            channel = match.group(1).lower()
            return dict(args, delivery="switch", channel=channel, place="", recipient="", subject="", body="")
        return args

    def private_notes(self, owner_turn, action, path="", query="", lines=None, revision="", offset=0):
        """Lock each sender's notes independently. Only the owner shares the morning review store."""
        from . import morning, topic_memory
        friend = False
        if isinstance(owner_turn, str) and owner_turn in _instagram_turns:
            if _instagram_turns[owner_turn][0] == "relay":
                return {"status": "owner_required"}
            friend = _instagram_turns[owner_turn][0] == "friend"
            if not friend and action == "forget":  # Excluding old app reviews requires an app history sequence.
                return {"status": "need_app"}
        elif not self.private_turn(owner_turn):
            return {"status": "stale"}
        if not all(isinstance(x, str) for x in (action, path, query, revision)):
            return {"status": "invalid"}
        r = self.adapter.reminders
        home = r.home / "instagram-friend-notes" if friend else r.home
        if friend:
            home.mkdir(mode=0o700, exist_ok=True)
        with topic_memory.locked(home):
            core = {} if friend else morning.notes(home)
            notes = {**core, **topic_memory.snapshot(home)}
            if action == "find":
                if type(offset) is not int or offset < 0 or len(query) > 240:
                    return {"status": "invalid"}
                term = query.casefold().strip()
                paths = [p for p, body in notes.items()
                         if term in p.casefold() or any(term in s.casefold() for s in body)]
                return {"status": "ok", "paths": paths[offset:offset+30],
                        "next_offset": offset+30 if len(paths) > offset+30 else None}
            current = notes.get(path)
            version = (hashlib.sha256(json.dumps([path, current]).encode()).hexdigest()[:16]
                       if current is not None else "")
            if action == "read":
                if current is None:
                    return {"status": "missing"}
                return {"status": "ok", "lines": current, "revision": version}
            if action not in ("save", "forget") or not isinstance(lines, list):
                return {"status": "invalid"}
            if revision != version:
                return {"status": "conflict"}
            if action == "forget":
                # Even if nothing was filed yet, exclude the conversation through this request.
                if path and (not current or len(lines) >= len(current) or any(s not in current for s in lines)):
                    return {"status": "invalid"}
                if not path and lines:
                    return {"status": "invalid"}
                topic_memory.rotate_epoch(home)
                if not friend:
                    morning.forget_through(r.db, self.adapter._history.get(owner_turn)["seq"])
                if not path:
                    return {"status": "excluded"}
            elif not lines:
                return {"status": "invalid"}
            if path in core:
                core[path] = lines
                morning.save(r.home, core)
                if morning.notes(r.home)[path] != [s.strip() for s in lines]:
                    return {"status": "unconfirmed"}
            else:
                topic_memory.apply(home, {path: lines})
            return {"status": "forgotten" if action == "forget" else "saved"}

    async def request_secret(self, args):
        # Only a fresh, initiating foreground chat can open a prompt. No value,
        # free-form prompt, command, destination or URL is accepted from the model.
        turn, name = args.get("owner_turn"), args.get("name")
        if (set(args) != {"tool", "owner_turn", "name"} or not isinstance(name, str) or
                not re.fullmatch(r"[A-Z][A-Z0-9_]{0,46}_(?:KEY|TOKEN|PASSWORD|SECRET)", name)):
            return {"status": "invalid"}
        if not self.draft_turn or self.secret_pending or self.review:
            return {"status": "unavailable"}
        ws, owner, until = self.draft_turn
        if owner != turn or time.monotonic() >= until or not self.secret_current(ws, turn):
            return {"status": "unavailable"}
        self.draft_turn = None
        ref, future = uuid.uuid4().hex, asyncio.get_running_loop().create_future()
        self.secret_pending = (ws, turn, name, ref, future)
        try:
            await self.adapter._push(dict(type="secret_request", ref=ref, turn=turn, name=name), ws)
            return {"status": await asyncio.wait_for(future, 91)}
        except Exception:
            return {"status": "unconfirmed"}
        finally:
            self.secret_pending = None

    def secret_current(self, ws, turn):
        client = self.adapter._clients.get(ws, {})
        return (client.get("native") and client.get("secret_input") and client.get("foreground")
                and client.get("web") is None and not ws.closed and self.private_turn(turn))

    def secret_cancel(self, ws, ref=None):
        pair = self.secret_pending
        if pair and ws is pair[0] and (ref is None or pair[3] == ref) and not pair[4].done():
            pair[4].set_result("cancelled" if ref else "unconfirmed")

    async def secret_frame(self, frame, ws):
        client = self.adapter._clients.get(ws, {})
        ref = frame.get("ref")
        if (not client.get("native") or client.get("web") is not None or
                not isinstance(ref, str) or not re.fullmatch("[a-f0-9-]{36}", ref)):
            return
        client["foreground"] = False
        result, future = {}, None
        try:
            if (self.adapter._agent_name != "Menaka" or "owner" in self.adapter._rooms
                    or set(frame) != {"type", "ref", "payload", "proof"} or len(frame["payload"]) > 12000):
                raise ValueError
            data = json.loads(frame["payload"])
            if data["request"]:
                pair = self.secret_pending
                if (not pair or pair[4].done() or pair[3] != data["request"] or pair[2] != data["name"]
                        or not self.secret_current(pair[0], pair[1])):
                    raise ValueError
                if data["action"] != "inspect":
                    future = pair[4]
            result = await self._phone_result(dict(action="secret", payload=frame["payload"], proof=frame["proof"]))
            status = result.get("status")
            if (future and not future.done() and result.get("proof") and
                    status in ("saved", "replaced", "used", "verified", "denied", "unconfirmed", "changed", "full")):
                future.set_result(status)
        except Exception:
            pass  # No frame contents, exceptions or traces in diagnostics.
        await self.adapter._push(dict(type="mobile_result", ref=ref, **result), ws)

    async def edit_my_message(self, args):
        from .conversation_search import _room_turns
        a = self.adapter
        hist = a._history
        turn, mid = args.get("owner_turn"), args.get("message_id")
        if not self.private_turn(turn) or not isinstance(mid, str):
            return {"status": "stale"}
        event = hist.get(mid)
        if (not event or event.get("chat") != "owner" or event.get("role") != "agent"
                or event.get("type") != "message" or event.get("kind") not in (None, "text")
                or not event.get("final") or event["seq"] >= hist.get(turn)["seq"]
                or any(event.get(k) for k in ("room", "speaker", "control", "hidden", "deleted", "reminder", "audio_call"))
                or event.get("turn") in _room_turns(hist._db) or not event.get("text")):
            return {"status": "unavailable"}
        text = event["text"]
        old, new = args.get("original", ""), args.get("replacement", "")
        if not old and not new:
            return {"status": "ok", "text": text, "edited": bool(event.get("edited"))}
        if not isinstance(old, str) or not isinstance(new, str) or not old or text.count(old) != 1:
            return {"status": "conflict"}
        updated = text.replace(old, new)
        if not updated.strip() or len(updated) > a.MAX_MESSAGE_LENGTH or updated == text:
            return {"status": "invalid"}
        fields = dict(text=updated, final=True, edited=True)
        hist.correct(event, fields, a.reminders.home)
        await a._push(dict(type="edit", id=mid, **fields))
        return {"status": "edited", "message_id": mid}

    async def phone_clock(self, args):
        turn = args.get("owner_turn")
        if not self.draft_turn or not self.private_turn(turn):
            return {"error": "Ask from the current private Android chat."}
        ws, source, until = self.draft_turn
        client = self.adapter._clients.get(ws, {})
        if (source != turn or time.monotonic() >= until or ws.closed or not client.get("native")
                or not client.get("foreground") or client.get("web") is not None):
            return {"error": "Keep the private Android chat open and ask again."}
        if not client.get("phone_clock"):
            return {"error": "Update Menaka on the phone for Clock access."}

        action = args.get("action")
        fields = {k: v for k, v in args.items() if k not in ("tool", "owner_turn", "action", "label")}
        label = args.get("label", "")
        valid = (action == "status" and not fields and not label or
                 action == "set_alarm" and fields.keys() == {"hour", "minute"} and
                 type(fields["hour"]) is int and 0 <= fields["hour"] <= 23 and
                 type(fields["minute"]) is int and 0 <= fields["minute"] <= 59 or
                 action == "set_timer" and fields.keys() == {"seconds"} and
                 type(fields["seconds"]) is int and 1 <= fields["seconds"] <= 86400)
        if not valid or not isinstance(label, str) or len(label) > 100:
            return {"error": "Invalid Clock parameters."}
        if action != "status":
            # Reserve before dispatch. A lost response must not start a second timer.
            key = (action, *sorted(fields.items()))
            if key in self.clock_writes:
                return CLOCK_UNKNOWN
            self.clock_writes.add(key)
        ref = uuid.uuid4().hex
        future = asyncio.get_running_loop().create_future()
        self.pending[ref] = ws, future, "clock_result"
        try:
            payload = {k: v for k, v in args.items() if k != "owner_turn"}
            await self.adapter._push(dict(type="clock_request", ref=ref, turn=turn, args=payload), ws)
            result = await asyncio.wait_for(future, 10)
            if result.get("error") not in ("Phone disconnected.", "dispatch_unknown") and self.private_turn(turn):
                return result
        except (asyncio.TimeoutError, OSError):
            pass
        finally:
            self.pending.pop(ref, None)
        return CLOCK_UNKNOWN if action != "status" else {"error": "Clock unavailable."}

    async def call(self, args):
        if args.get("tool") == "phone_clock":
            return await self.phone_clock(args)
        if args.get("tool") == "search_conversations":
            from .conversation_search import search
            token = args.get("owner_turn")
            turn = _instagram_turns.get(token) if isinstance(token, str) else None
            if turn is None and not self.private_turn(token):
                return {"status": "stale"}
            if turn and turn[0] == "relay":
                if args.get("channel") == "app":
                    return {"status": "owner_required"}
                return await asyncio.to_thread(search, self.adapter.reminders.home, args.get("query", ""),
                                               "instagram", args.get("limit", 8), role="owner")
            return await asyncio.to_thread(search, self.adapter.reminders.home, args.get("query", ""),
                                           args.get("channel", "both"), args.get("limit", 8),
                                           role=turn[0] if turn else "owner")
        if args.get("tool") == "edit_my_message":
            try:
                return await self.edit_my_message(args)
            except Exception:
                return {"status": "unconfirmed"}
        if args.get("tool") in ("instagram_reply", "instagram_react", "instagram_get_media", "instagram_continue_in_app"):
            token = args.get("owner_turn")
            turn = _instagram_turns.get(token) if isinstance(token, str) else None
            if not turn:
                return {"status": "stale"}
            try:
                return await turn[1](args)
            except Exception:
                return {"status": "unconfirmed"}
        if args.get("tool") == "private_notes":
            try:
                return self.private_notes(**{k: v for k, v in args.items() if k != "tool"})
            except BlockingIOError:
                return {"status": "busy"}
            except (TypeError, ValueError):
                return {"status": "invalid"}
            except Exception:
                return {"status": "unconfirmed"}  # Never expose filenames, note contents or traces.
        if args.get("tool") == "request_secret":
            return await self.request_secret(args)
        if args.get("tool") == "delegate_work":
            try:
                args = work_request(args)
                if not args:
                    return {"status": "invalid"}
                turn = args["owner_turn"]
                if not self.private_turn(turn):
                    return {"status": "stale"}
                if args["kind"] == "update":
                    sent = await self.adapter._working(turn, "", args["update"])
                    if not sent or not self.private_turn(turn):
                        return {"status": "stale"}
                    return {"status": "acknowledged", "instruction": "Continue working here. Do not repeat the update."}
                from .delegation import work
                result = await work(self.adapter.reminders, args)
                if self.private_turn(turn) and isinstance(result, dict):
                    return result
            except Exception:
                pass  # A worker may have started. Never expose diagnostics or repeat a dispatch.
            return work_unconfirmed()
        if args.get("tool") == "alarm_notice":
            # Only the owner's private Unix socket can request a verified update.
            from .reminders import IST, datetime
            from gateway.platforms.event import MessageEvent, MessageType
            a = self.adapter
            ids = args.get("ids")
            if not isinstance(ids,list) or not 1 <= len(ids) <= 8 or not all(isinstance(i,str) for i in ids):
                return {"status":"invalid"}
            if a.reminders.busy() or not a.morning.idle.is_set():
                return {"status":"busy"}
            items = [i for i in a.reminders.profile()["items"] if i["id"] in ids and i.get("period")]
            if len(items) != len(ids):
                return {"status":"unverified"}
            times = [dict(time=datetime.fromtimestamp(i["next_ms"]/1000, IST).strftime(
                          "%H:%M" if i["period"] == 1 else "%A %H:%M"),
                          repeat="daily" if i["period"] == 1 else "weekly") for i in items]
            text = ("System update from Menaka: phone_reminder supports recurring alarms. "
                    "Confirm these verified alarm times and repeats to Shruti in one short sentence in IST. "
                    "Do not claim anything changed. No tools, writes or external sends. "
                    + json.dumps(times))
            await a.handle_message(MessageEvent(text=text, message_type=MessageType.TEXT,
                source=a._source("owner"), user_name="System", internal=True, allow_gateway_control=False,
                channel_prompt=a._channel_prompt("owner")))
            return {"status":"submitted"}
        if args.get("tool") == "heartbeat":
            return self.adapter.heartbeat_schedule.context(args["situation"])
        if args.get("tool") == "remind_now":
            return await self.adapter.reminders.immediate(args)
        device = args.get("tool") == "get_device_info"
        extra = EXTRA.intersection(args.get("sections", [])) if device else set()
        if extra and "owner" in getattr(self.adapter, "_rooms", {}):
            return {"error": "Open Menaka's private chat."}
        routines = device and "routines" in args.get("sections", [])
        if routines:
            consent = self.routine_consent()
            focus = args.get("focus", "all")
            if (not consent or args["sections"] != ["routines"] or focus not in ("all", *ROUTINE_GROUPS)
                    or args.keys() - {"tool", "sections", "focus"}):
                return {"error": "Routine summary unavailable."}
        checking_call = device and "calls" in args.get("sections", [])
        if checking_call and ("owner" in getattr(self.adapter, "_rooms", {}) or
                              args != call_request(args.get("call_number"), args.get("call_since_ms"))):
            return {"calls": {"status": "unknown"}}
        draft = args.get("tool") == "prepare_message"
        if draft:
            # Only the phone that initiated this private turn can see a draft.
            # Consume before awaiting I/O. No replay on timeout, decline, or reconnect.
            if not self.draft_turn:
                return {"error": "A fresh request in the updated Android chat is required. Do not retry."}
            ws, turn, until = self.draft_turn
            client = self.adapter._clients.get(ws, {})
            if (self.adapter._turns.get("owner") != turn or time.monotonic() >= until or ws.closed
                    or client.get("web") is not None or not client.get("drafts") or not client.get("foreground")):
                return {"error": "No active private phone request. Do not retry."}
            if (args.get("file") or args.get("channel") == "drive") and not client.get("draft_files"):
                return {"error": "Nothing sent. Shruti needs the latest Menaka app to send files. Ask her to update it."}
            self.draft_turn = None
            file = args.get("file")
            if file and args.get("channel") != "drive":
                file = await self.attach(file)
                if self.adapter._turns.get("owner") != turn:
                    return {"error": "Nothing sent. She sent a newer message. Read it first."}
                if "error" in file:
                    self.draft_turn = ws, turn, until  # The phone was never asked, so a corrected path may try again.
                    return file
            if not file:
                args = self._recover_switch(args, turn)
            delivery = args.get("delivery", "draft")
            scheduled = delivery in ("arrive", "leave", "switch")
            if scheduled and not client.get("chat_consent"):
                return {"error": "Update Menaka for chat approval. No change made. Do not substitute a reminder."}
            if delivery != "draft" and not client.get("one_time"):
                return {"error": "Update Menaka to approve a one-time send. Nothing scheduled. Do not substitute a reminder."}
            args = {k: args.get(k, "") for k in ("channel", "recipient", "subject", "body", "place", "replace_id")}
            args["delivery"] = delivery
            args["turn"] = turn
            if file:
                args["file"] = file
        else:
            # Allow brief reconnects only before dispatch. Never replay a phone request.
            turn = getattr(self.adapter, "_turns", {}).get("owner")
            for attempt in range(9):
                clients = [(ws, c) for ws, c in self.adapter._clients.items()
                           if c.get("web") is None and not ws.closed]
                phones = [ws for ws, c in clients if
                          (c.get("device_info") if device else c.get("places") and c.get("foreground"))]
                if phones or device or not turn or attempt == 8:
                    break
                await asyncio.sleep(0.25)
                if (getattr(self.adapter, "_turns", {}).get("owner") != turn
                        or "owner" in getattr(self.adapter, "_rooms", {})):
                    return {"error": "Chat turn changed. No request sent."}
            if len(phones) > 1:
                return {"error": "Multiple eligible phone sessions. Keep just one open and retry."}
            if not phones:
                if device or not clients:
                    return {"error": "No eligible phone connected. Reconnect Menaka and retry."}
                if not any(c.get("places") for _, c in clients):
                    return {"error": "No connected phone reported location reminder support."}
                return {"error": "Keep the private Menaka chat visible on your phone and retry."}
            ws = phones[0]
            if extra and not self.adapter._clients[ws].get("native"):
                return {"error": "Paired Android phone required."}
        ref = uuid.uuid4().hex
        future = asyncio.get_running_loop().create_future()
        kind = "draft" if draft else "device" if device else "place"
        self.pending[ref] = ws, future, kind + "_result"
        if draft and scheduled:
            review = self.review = dict(ws=ws, turn=turn, ref=ref, future=future)
        try:
            await self.adapter._push({"type": kind + "_request", "ref": ref, "args": args}, ws)
            if draft:
                result = await asyncio.wait_for(future, 216 if file else 93)
                if scheduled:
                    if result.get("error") == "switch_protocol_mismatch":
                        report_fault("switch_protocol_mismatch")
                    if result.get("status") == "scheduled" and review.get("accepted"):
                        if hasattr(self.adapter, "reminders"):
                            channel = {"sms":"SMS", "whatsapp":"WhatsApp", "email":"Email"}.get(args["channel"], "Message")
                            action = "switched to " + channel if delivery == "switch" else "scheduled"
                            trigger = {"arrive":"On arrival", "leave":"On departure"}.get(delivery, "Original trigger and expiry kept")
                            await self.adapter.reminders.confirmed("Message " + action,
                                f"{channel} · {trigger} {args['place']}\nApproved once. Still pending at this point.")
                        return {"status": "scheduled", "instruction": "Confirmed once by the user in chat. Scheduled, not sent. A switch keeps the original expiry. Acknowledge briefly."}
                    if result.get("status") in ("opened", "submitted", "scheduled"):
                        report_fault("review_protocol_mismatch")
                    if review.get("accepted") and hasattr(self.adapter, "reminders"):
                        await self.adapter.reminders.confirmed("Schedule unconfirmed",
                            "Check Reminders before trying again. The change could not be confirmed.")
                    reason = result.get("error", "unconfirmed")
                    return {"status": "not_confirmed", "reason": reason, "instruction": GUIDANCE.get(reason,
                            "Could not confirm the schedule. Stop. Do not retry, send or substitute a reminder.")}
                if delivery == "now" and result.get("status") == "submitted":
                    # Each approved send may be followed by another, such as the same file to a second person.
                    if self.adapter._turns.get("owner") == turn and self.draft_turn is None and not ws.closed:
                        self.draft_turn = (ws, turn, time.monotonic() + 180)
                    drive = args["channel"] == "drive"
                    if hasattr(self.adapter, "reminders"):
                        channel = {"sms":"SMS", "whatsapp":"WhatsApp", "email":"Email"}.get(args["channel"], "Message")
                        await self.adapter.reminders.confirmed(*(("Drive file shared", file["name"]) if drive else
                            (channel + " submitted", "You approved this message once. Recipient delivery is unconfirmed.")))
                    return {"status": "submitted", "instruction":
                            "Shared once. Give her the link if she needs it." if drive else
                            "Submitted once. Recipient delivery unknown. Never send the same thing again."}
                if delivery == "draft" and result.get("status") == "opened":
                    return {"status": "opened", "instruction": "Draft opened. Only Shruti can send it in the app. Delivery unknown."}
                reason = result.get("error", result.get("status", "unknown"))
                if delivery == "now" and reason in ("unknown", "unconfirmed") and hasattr(self.adapter, "reminders"):
                    await self.adapter.reminders.confirmed("Send unconfirmed",
                        "Check the conversation before trying again. Delivery could not be confirmed.")
                return {"status": "not_confirmed", "reason": reason, "instruction":
                        "She closed it without approving. Nothing was sent. Stop and respect that." if reason == "cancelled" else
                        NOT_SENT if reason in UNSENT else UNCERTAIN}
            if device:
                result = await asyncio.wait_for(future, 80 if "screen" in args["sections"] else 22)
                if routines:
                    if self.routine_consent() is not consent:
                        return {"error": "Routine sharing changed."}
                    return {"routines": routine_summary(result, focus)}
                result.pop("routines", None)
                if extra and "owner" in getattr(self.adapter, "_rooms", {}):
                    return {"error": "Phone session changed."}
                for key in EXTRA:
                    raw = result.pop(key, None)
                    if key in extra and raw is not None:
                        result[key] = phone_hint(key, raw)
                if extra:
                    allowed = set(args["sections"]) | {"checked_at", "error", "settings"}
                    if "screen" in allowed:
                        allowed.add("screenshot_jpeg")
                    result = {key: value for key, value in result.items() if key in allowed}
                if checking_call:
                    status = "unknown" if "owner" in getattr(self.adapter, "_rooms", {}) else call_status(result)
                    return {"calls": {"status": status}}
                if "screen" in args["sections"] and result.get("screenshot_jpeg") and hasattr(self.adapter, "reminders"):
                    await self.adapter.reminders.confirmed("Screenshot shared", "You shared one image with Menaka.")
                return result
            result = await asyncio.wait_for(future, 6 if args["action"] == "list" else 45)
            if args["action"] != "list" and result.get("error") == "Phone disconnected.":
                return {"status": "unconfirmed", "instruction": "Phone disconnected. Check Places. Do not repeat the change."}
            return result
        except asyncio.TimeoutError:
            if draft:
                return {"status": "not_confirmed", "reason": "timeout", "instruction": UNCERTAIN}
            if device:
                return {"error": "Phone request expired. No current device data."}
            return {"status": "unconfirmed", "instruction": "Check Places on the phone. Do not claim success or repeat."}
        finally:
            self.pending.pop(ref, None)
            if self.review and self.review["ref"] == ref:
                self.review = None

    async def attach(self, path):
        """Show the file in chat, so the approval opens and sends that same stored copy."""
        path = Path(path)
        try:
            if not path.is_absolute() or not path.is_file() or not (size := path.stat().st_size):
                return {"error": "Nothing sent. Pass the full path of an existing, nonempty file."}
            if size > MAX_SEND_BYTES:
                return {"error": "Nothing sent. Files go up to 20 MB. Offer to share a larger one from Google Drive."}
            sent = await self.adapter._send_file(str(path), "")
            event = self.adapter._history.get(sent.message_id) if sent.success else None
            stored = event and self.adapter._stored_path(event)
            if stored:
                digest = hashlib.sha256(await asyncio.to_thread(stored.read_bytes)).hexdigest()
                return dict(id=event["id"], name=event["name"], mime=event["mime"], size=event["size"], sha256=digest)
        except OSError:
            pass
        return {"error": "Nothing sent. The file could not be read or attached."}

    async def phone_proof(self, frame, ws):
        # Only relay authenticated phone requests and their bound server responses.
        args = {k: frame[k] for k in ("action", "digest", "payload", "proof") if k in frame}
        result = {"status": "unknown"} if args.get("action") == "secret" else await self._phone_result(args)
        await self.adapter._push(dict(type="mobile_result", ref=frame.get("ref"), **result), ws)

    async def _phone_result(self, args):
        result = {"status": "unknown"}
        try:
            data = json.dumps(["phone_proof", args]).encode()
            if len(data) > 60000:
                raise ValueError
            reader, writer = await asyncio.open_unix_connection(str(Path.home() / ".hermes/menaka-reader.sock"))
            try:
                writer.write(data + b"\n")
                await writer.drain()
                code, size = json.loads(await asyncio.wait_for(reader.readline(), 51))
                if code == 0 and 0 < size <= 32768:
                    value = (await asyncio.wait_for(reader.readexactly(size), 2)).decode()
                    answer = json.loads(value)
                    result = {key: answer[key] for key in ("status", "answer", "proof") if key in answer}
            finally:
                writer.close()
        except (OSError, ValueError, TypeError, asyncio.IncompleteReadError):
            pass
        return result

    async def message(self, frame, ws):
        event_id = "place-" + uuid.UUID(frame["id"]).hex
        text = str(frame.get("text") or "").strip()
        if not 0 < len(text) <= 500:
            return
        history = self.adapter._history
        if not history.get(event_id):
            now = int(time.time() * 1000)
            sent = min(int(frame.get("ts") or now), now)
            extra = {}
            if frame.get("reminder") is True and frame.get("urgent") is True:
                extra = dict(reminder=True, urgent=True)
            elif frame.get("reminder") is True:
                if __package__:
                    from .reminders import checkin, reminder_text
                else:
                    from reminders import checkin, reminder_text
                try:
                    data = json.loads(frame.get("checkin", ""))
                    prompt = checkin(data.get("question"), data.get("options"))
                except (TypeError, ValueError, AttributeError, RecursionError):
                    prompt = ""
                extra = dict(reminder=True, title=text, checkin=prompt)
                text = reminder_text(text, "", prompt)
            event = dict(type="message", id=event_id, role="agent", chat="owner",
                         text=text, ts=sent, final=True, **extra)
            if extra:
                # Only an actual reminder crossing, not a status receipt or location update.
                if __package__:
                    from .reminders import arm_occurrence
                else:
                    from reminders import arm_occurrence
                reminders = self.adapter.reminders
                with reminders._transaction():
                    event = history.add(event)
                    arm_occurrence(reminders.db, event_id, extra.get("title", text), now // 1000,
                                   checkin=frame.get("checkin"))
            else:
                event = history.add(event)
            await self.adapter._push(event)
        await self.adapter._push(dict(type="mobile_result", ref=frame.get("ref"), ok=True), ws)

    async def present_ticket(self, args, reader):
        """Only the live private turn may deliver one pair. Never accept paths or markup."""
        from .initiative import ticket_card, valid_ticket
        a = self.adapter
        hist = a._history
        turn = args.get("owner_turn")

        work = getattr(a, "_work_return", None)

        def authorized():
            if not work:
                return self.private_turn(turn)
            # Only this return may use its original reference. A new message during
            # verification invalidates the card, even if the worker finished earlier.
            following = hist.after("owner", work.seq, 64)
            return (work.turn == turn and work.current(a.reminders) and not self.review
                    and not any(e["type"] in ("message", "approval", "clarify") for e in following))

        if not authorized():
            raise ValueError
        card, until = ticket_card(args, time.time())
        limit = 8 * 1024 * 1024
        source = args.get("chat_file")
        if source:
            msg = hist.get(source)
            if (not msg or msg.get("chat") != "owner" or msg.get("role") != "user"
                    or msg.get("kind") != "file" or msg.get("room") or msg.get("speaker")
                    or msg.get("control") or args["size"] != 0 or msg["seq"] <= hist.reset_seq):
                raise ValueError
            path = a._stored_path(msg)
            if not path or path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= limit:
                raise ValueError
            data, mime = await asyncio.to_thread(path.read_bytes), msg["mime"]
        else:
            size, mime = args["size"], args["mime"]
            if type(size) is not int or not 0 < size <= limit:
                raise ValueError
            data = await asyncio.wait_for(reader.readexactly(size), 15)
        if len(data) > limit or not valid_ticket(data, mime):
            raise ValueError
        extension = {"application/pdf": "pdf", "image/jpeg": "jpg", "image/png": "png"}[mime]
        ident = uuid.uuid4().hex
        stored = a._files_dir / f"{ident}.{extension}"

        def write():
            with os.fdopen(os.open(stored, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as out:
                out.write(data)

        try:
            await asyncio.to_thread(write)
            if not authorized():
                raise ValueError
            previous = hist.seq
            hist._db.execute("BEGIN IMMEDIATE")
            try:
                if work and not work.finish(a.reminders):
                    raise ValueError
                common = dict(type="message", role="agent", chat="owner", ts=int(time.time()*1000),
                              reminder=True, final=True, ticket=True, ticket_until=until, exchange=turn)
                summary = hist.add(dict(common, id=uuid.uuid4().hex, text=card))
                file = hist.add(dict(common, id=ident, kind="file", text="", file=stored.name,
                                     name="Ticket."+extension, mime=mime, media=mime.split("/")[0], size=len(data)))
                hist._db.execute("COMMIT")
            except BaseException:
                hist._db.execute("ROLLBACK")
                hist.seq = previous
                raise
        except BaseException:
            stored.unlink(missing_ok=True)
            raise
        await a._push(summary)
        await a._push(file)
        a._notify("message", ident, "Your ticket is ready")
        return {"status":"presented"}

    async def handle(self, reader, writer):
        try:
            args = json.loads(await asyncio.wait_for(reader.readline(), 3))
            if args.get("tool") == "present_ticket":
                try:
                    result = await self.present_ticket(args, reader)
                except Exception:
                    result = {"error":"Ticket not confirmed. Do not retry."}
            else:
                result = await self.call(args)
            writer.write(json.dumps(result).encode() + b"\n")
            await writer.drain()
        finally:
            writer.close()
