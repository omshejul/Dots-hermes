"""Private, serial Sol advisers. Only the central planner or the owner conversation can act."""
import asyncio
from datetime import datetime
import hashlib
from itertools import islice
import json
import logging
import re
from pathlib import Path
import time

from . import commitments, heartbeat, reminder_voice
from .delegation import PRIVATE, UsageSkipped
from .place_bridge import SPECIALISTS
from .reminders import IST

log = logging.getLogger(__name__)


def low(battery):
    return (type(battery.get("percent")) is int and 0 <= battery["percent"] < 15
            and battery.get("charging") is False and battery.get("unplugged") is True)


def digest(data):
    return hashlib.sha256(json.dumps(data, sort_keys=True).encode()).hexdigest()


# Only pass Planning a complete travel message. A newer reply, including a
# correction that isn't eligible for background work, supersedes the old one.
LANDMARK = re.compile(r"\b(?:airport|station|junction|terminal|stadium|museum|mall|university|"
                      r"college|market|theatre|temple|palace|fort|gate|zoo|park|auditorium)\b", re.I)
MODES = {"DRIVE": re.compile(r"\b(?:drive|driving|car|taxi|cab)\b", re.I),
         "WALK": re.compile(r"\b(?:walk|walking|on foot)\b", re.I)}


def trip_evidence(recent, eligible, originals):
    owner = next((m for m in reversed(recent) if m.get("role") == "user" and
                  m.get("type") == "message" and m.get("chat") == "owner"), None)
    if not owner or not owner.get("id") or owner.get("reply_to") or owner.get("kind") in ("file", "voice"):
        return {}
    ref = "chat:" + heartbeat.key(owner["id"])
    source = next((s for s in eligible if originals.get(s) == ref), None)
    text = owner.get("text") or ""
    if (not source or len(text) >= 500 or not text.isprintable() or PRIVATE.search(text)
            or re.search(r'[>"“”]|://|\b(?:forwarded|cancel(?:led|ed)?|home|ghar|house|flat|'
                         r'apartment|address|society|residency|building)\b', text, re.I)
            or len(LANDMARK.findall(text)) < 2 or sum(bool(p.search(text)) for p in MODES.values()) != 1):
        return {}
    if any(m.get("type") == "tool" and m.get("turn") == owner["id"] and m.get("state") == "done"
           and m.get("name") in ("compute_routes", "mcp__google_maps__compute_routes") for m in recent):
        return {}
    return {source: text}


def public_route(route, text):
    """Rebuild only literal public venue names and the stated mode. No free-form query."""
    if not isinstance(route, dict) or not isinstance(text, str):
        return None
    mode = route.get("mode")
    if not isinstance(mode, str) or mode not in MODES or not MODES[mode].search(text):
        return None
    origin, destination = route.get("origin"), route.get("destination")
    for name in (origin, destination):
        if (not isinstance(name, str) or len(name) > 70
                or not re.fullmatch(r"[^\W\d_]+(?:[ '-][^\W\d_]+){1,5}(?:, [^\W\d_]+(?: [^\W\d_]+)?)?", name)
                or not LANDMARK.fullmatch(name.partition(",")[0].split()[-1])
                or not re.search(r"\b"+re.escape(name)+r"\b", text)):
            return None
    if origin.partition(",")[0].casefold() != destination.partition(",")[0].casefold():
        return dict(origin=origin, destination=destination, mode=mode)


def reference(source, value):
    """Match evidence across changes to aliases, display order and readiness flags."""
    if source.startswith("topic:"):
        return digest(["topic", value.get("id"), value.get("state"), value.get("title"), value.get("note")])
    if source.startswith(("meeting:", "turn:", "failure:")):
        return digest(value)
    if source.startswith(("review:", "context:")):
        return digest([source, value])
    return digest(source)


def live_sources(results, tasks, topics):
    """Only complete reads can retire durable reviews. Never infer closure from a prompt slice."""
    open_topics = {digest(commitments.public(row)): reference("topic:", row) for row in topics.values()
                   if row["state"] not in commitments.CLOSED}
    live = {"topic": set(open_topics.values()), "legacy_topics": open_topics}
    if "tasks" in results:
        live["task"] = {digest(k) for k in tasks}
    if "unlisted" in results:
        live["review"] = {reference(k, v) for k, v in results["unlisted"].items()}
    if "outlook" in results:
        live["event"] = {digest("event:"+ident) for _, _, ident in results["outlook"]}
    if "calendar" in results:
        live["meeting"] = {digest([when, title]) for when, _, title in results["calendar"]}
    return live


def select(rows, limit, due, originals=None):
    """Give due sources first choice of existing prompt space, preserving order otherwise."""
    if due:
        originals = originals or {}
        rows = sorted(rows, key=lambda row: reference(originals.get(row[0], row[0]), row[1]) not in due)
    return dict(islice(rows, limit))


def packets(data, failures, *, battery=True, originals=None, due=()):
    """Project existing planner evidence onto the five questions. Never distribute draft bodies."""
    def pick(rows, limit):
        return select(rows, limit, due, originals)

    items = {**data["sources"], **data["context_only"]}
    tasks = {k:v for k,v in items.items() if k.startswith("task:")}
    events = {k:v for k,v in items.items() if k.startswith("event:")}
    open_topics = (("topic:"+str(i), v) for i,v in enumerate(data["commitments"])
                   if v.get("state") not in commitments.CLOSED)
    topics = pick(sorted(open_topics, key=lambda row: not row[1].get("ready")), 12)
    owner = {ref:text for _,ref,text in data["lookback"][-12:] if ref.startswith("chat:")}
    dialogue = {f"turn:{i}":row for i,row in enumerate(data["lookback"][-8:])}
    routine = data.get("routines", {})
    if not battery:
        routine = {k:v for k,v in routine.items() if k != "battery_now"}
    care = {k:routine for k in items if k.startswith("routine:") or (battery and k.startswith("battery:"))}
    if not care and routine:
        care["context:routines"] = routine
    if data["wake_reason"]:
        care["context:unlock"] = data["wake_reason"]
    meetings = pick((("meeting:"+str(i), [when, title]) for i,(when, _, title) in enumerate(data["calendar"])), 8)
    inbox = pick(data["inbox"].items(), 20)
    selected = pick(tasks.items(), 16)
    short = dict(islice(selected.items(), 8))
    return {
        "personal": {**owner, **topics, **selected, **inbox},
        "work": {**pick(data["work_review_unlisted"].items(), 12), **meetings, **inbox, **short},
        "care": care,
        "auditor": {**failures, **topics, **dialogue, **data["worker_results"]},
        "planning": {**meetings, **pick(events.items(), 16), **short, **inbox},
    }


def parse(raw, evidence, role=None):
    if raw.strip() == "SKIP":
        return None
    row = json.loads(raw)
    if not isinstance(row, dict):
        raise ValueError("Expected advice")
    source, finding, priority = (row.get(k) for k in ("source", "finding", "priority"))
    if (not isinstance(source, str) or source not in evidence or priority not in ("note", "next", "now")
            or not isinstance(finding, str) or not 0 < len(finding.strip()) <= 360
            or not finding.isprintable() or "://" in finding):
        raise ValueError("Unusable finding")
    revisit = row.get("revisit_minutes")
    result = dict(source=source, finding=finding.strip(), priority=priority,
                  revisit_minutes=revisit if type(revisit) is int and 10 <= revisit <= 1440 else None)
    if role == "planning" and priority != "note" and source.startswith("chat:"):
        if route := public_route(row.get("route"), evidence[source]):
            result["route"] = route
    return result


def _reviews(raw, revisit, now, live=None):
    """One opaque receipt per source. Transient evidence matches the one-day inbox/chat window."""
    latest = {}
    rows = json.loads(raw)
    # Older versions tracked just one role deadline. Preserve watched references or,
    # without a watch, the last review. Bind once before converting to per-source state.
    if revisit and rows and all("kind" not in x for x in rows):
        for x in [x for x in rows if x.get("watch")] or rows[-1:]:
            x["due"] = revisit
    for row in rows:
        ref = row["ref"]
        kind = row.get("kind")
        if not kind and live:
            # Old reviews lacked a kind. Only carry a durable match if its reference is exact.
            ref = row["ref"] = live["legacy_topics"].get(ref, ref)
            kind = next((k for k, refs in live.items() if ref in refs), None)
            if kind:
                row["kind"] = kind
        if kind in (None, "recent") and row["at"] <= now - 86400:
            # An outage on the first upgraded check can hide an old task or event.
            # Allow only those unclassified legacy hashes their original grace period.
            incomplete = live is not None and not {"task", "event", "meeting"} <= live.keys()
            if kind or row.get("watch") or not incomplete or row["at"] <= now - 7*86400:
                continue
        if live and kind in live and ref not in live[kind]:
            continue
        latest.setdefault(ref, {}).update(row)
    return latest


def _receipt(role, checked, signature, reviews):
    revisit = min((x["due"] for x in reviews.values() if x.get("due")), default=0)
    return role, checked, signature, revisit, json.dumps(list(reviews.values()))


class Team:
    def __init__(self, db, changed):
        self.db = db
        self.changed = changed
        self.lock = asyncio.Lock()
        self.epoch = 0
        self.wakes = {}
        self.retry_at = 0
        self.after = {}
        self.last_route = None
        db.execute("""CREATE TABLE IF NOT EXISTS specialist_sessions(
            role TEXT PRIMARY KEY, checked INTEGER, signature TEXT, revisit INTEGER, reviews TEXT)""")

    def wake(self, role, delay=0):
        now = int(time.time())
        if role not in self.wakes and now >= self.after.get(role, 0):
            self.wakes[role] = now + delay
            self.after[role] = now + (1800 if role == "care" else 300)
            self.changed.set()

    def due(self, last):
        times = list(self.wakes.values())
        for revisit, raw in self.db.execute("SELECT revisit,reviews FROM specialist_sessions WHERE revisit>0"):
            if revisit > last:
                times.append(revisit)
            else:
                # An overdue source can be unavailable. Wait for an ordinary check, without
                # hiding a later deadline for another source or spinning on the missing one.
                if self.retry_at > last:
                    times.append(self.retry_at)
                times.extend(x["due"] for x in json.loads(raw) if x.get("due", 0) > last)
        return min(times, default=float("inf"))

    def pending(self, now, live=None):
        for revisit, raw in self.db.execute("SELECT revisit,reviews FROM specialist_sessions WHERE revisit BETWEEN 1 AND ?", (now,)):
            for x in _reviews(raw, revisit, now, live).values():
                if 0 < x.get("due", 0) <= now:
                    yield x

    def rechecks(self, now):
        """Ask the existing inbox reader to refresh only the opaque references due for review."""
        return {x["watch"] for x in self.pending(now) if x.get("watch") and x["at"] > now-86400}

    def defer(self, now):
        # Another action took priority. Keep opportunities that did not reach the planner.
        for role, at in self.wakes.items():
            if at <= now:
                self.wakes[role] = now + 180
        # Retry the pending checks themselves, never turn them into unrelated role wakes.
        self.retry_at = now + 180

    def session(self, role, now, live=None):
        row = self.db.execute("SELECT checked,signature,revisit,reviews FROM specialist_sessions WHERE role=?",
                              (role,)).fetchone()
        if not row:
            return 0, "", 0, {}
        return *row[:3], _reviews(row[3], row[2], now, live)

    async def ask(self, r, role, packet, valid):
        if not await asyncio.to_thread(heartbeat.allowed):
            raise UsageSkipped
        if not valid():
            return None
        def read(name):
            return Path(__file__).with_name(name+".md").read_text()
        prompt = read("TEAM") + "\n" + read("WELLBEING" if role == "care" else role.upper())
        model = reminder_voice.ASTRA if role in ("auditor", "planning") else reminder_voice.SOL
        raw = await asyncio.to_thread(reminder_voice.isolated_reply, prompt,
            json.dumps(packet, ensure_ascii=False, separators=(",", ":")), model,
            r.home / "codex/auth.json", max_chars=720, timeout=30, tools_off=True,
            strict=True, effort="low", stage="specialist_"+role)
        if valid():
            return parse(raw, packet["evidence"], role)

    async def review(self, r, data, originals, failures, now, valid, *, trip=None, requested=None, live=None):
        """Stage receipts until Menaka has actually received the findings."""
        findings, receipts = [], []
        due_refs = {x["ref"] for x in self.pending(now, live)}
        evidence_by_role = packets(data, failures, battery=requested != "care", originals=originals, due=due_refs)
        for role, evidence in evidence_by_role.items():
            if (requested and role != requested) or not valid():
                continue
            _, signature, revisit, reviews = self.session(role, now, live)
            due = 0 < revisit <= now
            event = self.wakes.get(role, now+1) <= now
            if role == "planning" and trip:
                evidence.update(trip)
                trip_id = digest(originals[next(iter(trip))])
                event |= signature != trip_id
                signature = trip_id
            if not evidence or not (requested or due or event):
                continue
            # Turn-local aliases can change on every heartbeat. Compare the underlying references.
            if role == "auditor":
                for k, value in evidence.items():
                    if k.startswith("turn:"):
                        # The chat alias is only valid for this planner call.
                        evidence[k] = [value[0], "owner" if value[1] != "Menaka" else "Menaka", value[2]]
            refs = {k:reference(originals.get(k,k), v) for k,v in evidence.items()}
            matched = {ref: reviews[ref] for ref in refs.values() if ref in reviews}
            due_now = {ref for ref, x in matched.items() if 0 < x.get("due", 0) <= now and not (
                x.get("watch", "").startswith("whatsapp:") and data["coverage"].get("inbox_stale"))}
            if not (requested or event or due_now):
                continue
            if role == "care" and event and not due_now and not low(data.get("routines", {}).get("battery_now", {})):
                self.wakes.pop(role, None)
                continue
            previous = []
            for source, ref in refs.items():
                if ref in matched:
                    row = matched[ref]
                    previous.append(dict(at=datetime.fromtimestamp(row["at"], IST).isoformat(),
                                         priority=row["priority"], source=source, review_due=ref in due_now))
            packet = dict(now=data["now"], evidence=evidence, busy=data["busy"], previous=previous)
            if role != "care":
                packet.update(covered=data["existing"][:16], ready=list(data["ready"]), coverage=data["coverage"])
            else:
                packet.update(can_nudge=data["can_nudge"])
            try:
                async with self.lock:
                    result = await self.ask(r, role, packet, valid)
            except UsageSkipped:
                raise
            except Exception as exc:
                log.warning("Private %s review unavailable (%s)", role, type(exc).__name__)
                continue
            if not valid():
                break
            for ref in due_now:
                # A finding addresses one source. SKIP covers all the supplied checks.
                if result and ref != refs[result["source"]]:
                    continue
                reviews[ref].pop("due")
                reviews[ref].pop("watch", None)
            if result:
                ref = refs[result["source"]]
                original = originals.get(result["source"], result["source"])
                kind = original.partition(":")[0]
                if kind not in ("topic", "task", "review", "event", "meeting"):
                    kind = "recent"
                review = reviews.setdefault(ref, {})
                review.update(at=now, ref=ref, priority=result["priority"], kind=kind)
                if "route" in result:
                    if review.get("routed"):
                        result.pop("route")
                    review["routed"] = True
                minutes = result["revisit_minutes"]
                if minutes and (kind != "recent" or minutes < 1440):
                    at = now + 60*minutes
                    review["due"] = min(review.get("due", at), at)
                    if heartbeat.INBOX_REF.fullmatch(original):
                        review["watch"] = original
                if result["priority"] != "note":
                    findings.append(dict(role=role, **result))
            receipts.append(_receipt(role, now, signature, reviews))
            if result and result["priority"] == "now":
                break
        return findings, receipts

    def accept(self, receipts, *, live=None, now=None):
        if live is not None:
            # Reconcile even a silent heartbeat, but only after the planner accepts the turn.
            saved = {row[0]: tuple(row) for row in self.db.execute(
                "SELECT role,checked,signature,revisit,reviews FROM specialist_sessions")}
            current = {**saved, **{row[0]: row for row in receipts}}
            rows = []
            for role, checked, signature, revisit, raw in current.values():
                row = _receipt(role, checked, signature, _reviews(raw, revisit, now, live))
                if saved.get(role) != row:
                    rows.append(row)
        else:
            rows = receipts
        self.db.executemany("INSERT OR REPLACE INTO specialist_sessions VALUES (?,?,?,?,?)", rows)
        for role, checked, *_ in receipts:
            if self.wakes.get(role, checked+1) <= checked:
                self.wakes.pop(role, None)


async def consult(r, role, brief, valid):
    team = r.a.heartbeat_schedule.team
    if role not in SPECIALISTS or not team:
        return None
    packet = dict(now=datetime.now(IST).isoformat(), direct=True, evidence={"brief":brief})
    async with team.lock:
        result = await team.ask(r, role, packet, valid)
    return result["finding"] if result and valid() else None
