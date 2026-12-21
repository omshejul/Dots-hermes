"""Private, serial Sol advisers. Only the central planner or the owner conversation can act."""
import asyncio
from datetime import datetime, timedelta
import hashlib
import json
import logging
import re
from pathlib import Path
import time

from . import heartbeat, reminder_voice
from .delegation import PRIVATE, UsageSkipped
from .reminders import IST

log = logging.getLogger(__name__)
# Minute-of-day opportunities in IST. Changed evidence can bring a review forward.
SLOTS = {
    "care": (480, 1200),
    "auditor": (0, *range(480, 1321, 120)),
    "work": range(540, 1081, 30),
    "personal": (480, 780, 1080, 1260),
    "planning": (420, 1200),
}


def next_slot(role, now):
    local = datetime.fromtimestamp(now, IST)
    day = local.replace(hour=0, minute=0, second=0, microsecond=0)
    for minute in SLOTS[role]:
        at = (day + timedelta(minutes=minute)).timestamp()
        if at > now:
            return int(at)
    return int((day + timedelta(days=1, minutes=SLOTS[role][0])).timestamp())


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


def packets(data, failures):
    """Project existing planner evidence onto the five questions. Never distribute draft bodies."""
    items = {**data["sources"], **data["context_only"]}
    tasks = {k:v for k,v in items.items() if k.startswith("task:")}
    events = {k:v for k,v in items.items() if k.startswith("event:")}
    topics = {"topic:"+str(i):v for i,v in enumerate(data["commitments"][:12])}
    owner = {ref:text for _,ref,text in data["lookback"][-12:] if ref.startswith("chat:")}
    dialogue = {f"turn:{i}":row for i,row in enumerate(data["lookback"][-8:])}
    routine = data.get("routines", {})
    care = {k:routine for k in items if k.startswith(("routine:", "battery:"))}
    if not care and routine:
        care["context:routines"] = routine
    if data["wake_reason"]:
        care["context:unlock"] = data["wake_reason"]
    meetings = {"meeting:"+str(i):[when, title] for i,(when, _, title) in enumerate(data["calendar"][:8])}
    inbox = dict(list(data["inbox"].items())[:20])
    return {
        "personal": {**owner, **topics, **dict(list(tasks.items())[:16]), **inbox},
        "work": {**dict(list(data["work_review_unlisted"].items())[:12]), **meetings, **inbox, **dict(list(tasks.items())[:8])},
        "care": care,
        "auditor": {**failures, **topics, **dialogue, **data["worker_results"]},
        "planning": {**meetings, **dict(list(events.items())[:16]), **dict(list(tasks.items())[:8]), **inbox},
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


class Team:
    def __init__(self, db, changed):
        self.db = db
        self.changed = changed
        self.lock = asyncio.Lock()
        self.epoch = 0
        self.wakes = {}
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

    def due(self, last, now):
        times = [next_slot(role, last or now) for role in SLOTS]
        times.extend(self.wakes.values())
        times.extend(t for t, in self.db.execute("SELECT revisit FROM specialist_sessions WHERE revisit>?", (last,)))
        return min(times)

    def rechecks(self, now):
        """Ask the existing inbox reader to refresh only the opaque references due for review."""
        refs = set()
        for raw, in self.db.execute("SELECT reviews FROM specialist_sessions WHERE revisit BETWEEN 1 AND ?", (now,)):
            refs.update(x["watch"] for x in json.loads(raw) if x.get("watch") and x["at"] > now-86400)
        return refs

    def defer(self, now):
        # Another action took priority. Keep opportunities that did not reach the planner.
        for role, at in self.wakes.items():
            if at <= now:
                self.wakes[role] = now + 180
        for role, in self.db.execute("SELECT role FROM specialist_sessions WHERE revisit BETWEEN 1 AND ?", (now,)):
            self.wakes.setdefault(role, now + 180)

    def session(self, role, now):
        row = self.db.execute("SELECT checked,signature,revisit,reviews FROM specialist_sessions WHERE role=?",
                              (role,)).fetchone()
        if not row:
            return 0, "", 0, []
        return *row[:3], [x for x in json.loads(row[3]) if x["at"] > now-7*86400]

    async def ask(self, r, role, packet, valid):
        if not await asyncio.to_thread(heartbeat.allowed):
            raise UsageSkipped
        if not valid():
            return None
        def read(name):
            return Path(__file__).with_name(name+".md").read_text()
        prompt = read("TEAM") + "\n" + read("WELLBEING" if role == "care" else role.upper())
        effort = "medium" if role in ("auditor", "planning") else "low"
        raw = await asyncio.to_thread(reminder_voice.isolated_reply, prompt,
            json.dumps(packet, ensure_ascii=False, separators=(",", ":")), "gpt-6.2-sol",
            r.home / "codex/auth.json", max_chars=720, timeout=30, tools_off=True,
            strict=True, effort=effort, stage="specialist_"+role)
        if valid():
            return parse(raw, packet["evidence"], role)

    async def review(self, r, data, originals, failures, now, valid, *, trip=None):
        """Stage receipts until Menaka has actually received the findings."""
        findings, receipts = [], []
        local = datetime.fromtimestamp(now, IST)
        for role, evidence in packets(data, failures).items():
            if role == "planning" and trip:
                evidence.update(trip)
            if not evidence or not valid():
                continue
            previous, old, revisit, reviews = self.session(role, now)
            # Turn-local aliases can change on every heartbeat. Compare the underlying references.
            if role == "auditor":
                for k, value in evidence.items():
                    if k.startswith("turn:"):
                        # The chat alias is only valid for this planner call.
                        evidence[k] = [value[0], "owner" if value[1] != "Menaka" else "Menaka", value[2]]
            refs = {k:digest(originals.get(k,k)) for k in evidence}
            for k, value in evidence.items():
                if k.startswith(("meeting:", "topic:", "turn:", "failure:")):
                    refs[k] = digest(value)
            if role == "care":
                # Do not retain device observations or their fingerprints.
                signature = ""
                changed = low(data.get("routines", {}).get("battery_now", {})) or data["wake_reason"]
            else:
                signature = digest({refs[k]:v for k,v in evidence.items()})
                changed = old != signature
            due = 0 < revisit <= now
            slot = previous and next_slot(role, previous) <= now
            event = self.wakes.get(role, now+1) <= now
            if not (event or due or changed or (role == "care" and (slot or not previous)) or
                    (slot and (role == "auditor" or datetime.fromtimestamp(previous, IST).date() != local.date()))):
                continue
            if role == "work" and not (event or due or 9 <= local.hour < 19 or data["inbox"]):
                continue
            if not (event or due or slot) and previous > now-900:
                continue
            packet = dict(now=data["now"], evidence=evidence, busy=data["busy"],
                          previous=[dict(at=datetime.fromtimestamp(x["at"], IST).isoformat(), priority=x["priority"],
                                         source=k) for x in reviews for k,v in refs.items() if v == x["ref"]])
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
            if due:
                revisit = 0
            if result:
                ref = refs[result["source"]]
                review = dict(at=now, ref=ref, priority=result["priority"])
                if "route" in result:
                    if any(x["ref"] == ref and x.get("routed") for x in reviews):
                        result.pop("route")
                    review["routed"] = True
                reviews.append(review)
                if result["revisit_minutes"]:
                    at = now + 60*result["revisit_minutes"]
                    revisit = min(revisit or at, at)
                    original = originals.get(result["source"])
                    if original and re.fullmatch(r"(gmail|whatsapp):[a-f0-9]{64}", original):
                        reviews[-1]["watch"] = original
                if result["priority"] != "note":
                    findings.append(dict(role=role, **result))
            receipts.append((role, now, signature, revisit, json.dumps(reviews[-4:])))
            if result and result["priority"] == "now":
                break
        if findings and findings[-1]["priority"] == "now":
            reviewed = {role for role, *_ in receipts}
            for other, at in self.wakes.items():
                if at <= now and other not in reviewed:
                    self.wakes[other] = now + 180
        return findings, receipts

    def accept(self, receipts):
        self.db.executemany("INSERT OR REPLACE INTO specialist_sessions VALUES (?,?,?,?,?)", receipts)
        for role, checked, *_ in receipts:
            if self.wakes.get(role, checked+1) <= checked:
                self.wakes.pop(role, None)


async def consult(r, role, brief, valid):
    team = r.a.heartbeat_schedule.team
    if role not in SLOTS or not team:
        return None
    packet = dict(now=datetime.now(IST).isoformat(), direct=True, evidence={"brief":brief})
    async with team.lock:
        result = await team.ask(r, role, packet, valid)
    return result["finding"] if result and valid() else None
