"""Occasional phone-initiated check-ins. No raw unlock history or queued sends."""
import asyncio
import json
import time
import uuid
from datetime import datetime
from pathlib import Path

from . import initiative
from .heartbeat import allowed, google, label
from .morning import notes
from .reminders import IST
from .reminder_voice import isolated_reply


def calendar_context(home, local):
    from datetime import timedelta
    rows = google(home, "calendar", "events", "primary", "--from="+(local-timedelta(hours=8)).isoformat(),
                  "--to="+(local+timedelta(minutes=15)).isoformat(), "--all-pages")["events"]
    finished = []
    for e in rows or []:
        if (e.get("status") != "confirmed" or e.get("transparency") == "transparent"
                or not e.get("start", {}).get("dateTime")
                or any(a.get("self") and a.get("responseStatus") == "declined" for a in e.get("attendees", []))):
            continue
        end = datetime.fromisoformat(e["end"]["dateTime"]).astimezone(IST)
        if end > local:
            return None
        title = label(e.get("summary") or "")
        if title and e.get("visibility") != "private" and local-end >= timedelta(minutes=20):
            finished.append([end.isoformat(), title])
    return sorted(finished)[-5:]


def parse(raw, payload):
    if raw.strip().upper() == "SKIP":
        return None
    try:
        item = json.loads(raw)
    except ValueError:
        return None
    if not isinstance(item, dict):
        return None
    kind, text = item.get("kind"), item.get("text")
    if (kind not in payload["choices"] or not isinstance(text, str) or not text.strip()
            or not text.isprintable() or len(text) > 150 or "://" in text or text.strip().upper() == "SKIP"):
        return None
    if kind == "pattern":
        days, end = item.get("days"), item.get("end")
        if (not isinstance(days, list) or not all(isinstance(d, str) for d in days)
                or len(set(days)) < 3 or not set(days).issubset(payload["samples"])
                or not isinstance(end, str)):
            return None
        try:
            window = datetime.strptime(end, "%H:%M").time()
        except ValueError:
            return None
        if datetime.fromisoformat(payload["now"]).time() <= window:
            return None
    return kind, text.strip()


def available(r, now, night, recent):
    hour = datetime.fromtimestamp(now, IST).hour
    if not (hour < 4 if night else 9 <= hour < 21) or r.busy():
        return False
    if any(m.get("ts", 0) > (now-1800)*1000 for m in recent):
        return False
    if r.db.execute("SELECT 1 FROM tasks WHERE next BETWEEN ? AND ? OR due BETWEEN ? AND ?",
                    (now-900, now+1800, now-900, now+1800)).fetchone():
        return False
    last, late, any_nudge, count = r.db.execute(
        """SELECT max(CASE WHEN id LIKE 'care:%' THEN sent END),
                  max(CASE WHEN id LIKE 'care:night:%' THEN sent END), max(sent), sum(sent>=?)
           FROM nudges WHERE casual=1""", (now-86400,)).fetchone()
    if (count or 0) >= 3 or (any_nudge and now-any_nudge < 7200) or (night and late and now-late < 72*3600):
        return False
    return not last or (now-last >= 86400 and any(
        m.get("role") == "user" and not m.get("room") and m.get("ts", 0) > last*1000 for m in recent))


async def prepare(r, night):
    import yaml
    now = int(time.time())
    recent = r.hist.page("owner", None, 30)[0]
    if now < getattr(r, "care_after", 0) or not available(r, now, night, recent):
        return ""
    local = datetime.fromtimestamp(now, IST)
    windows = initiative.response_windows(r.hist.page("owner", None, 400)[0], now)
    attempts, resumed = windows.get(local.hour // 4 * 4, (0, 0))
    if attempts >= 2 and not resumed:
        return ""
    r.care_after = now + 4*3600
    seq = r.hist.seq
    if not await asyncio.to_thread(allowed):
        return ""
    finished = await asyncio.to_thread(calendar_context, r.home, local)
    if finished is None or seq != r.hist.seq or r.busy():
        return ""
    messages = [[m.get("ts"), m["role"], (m.get("text") or m.get("transcript"))[:300]] for m in recent
                if m.get("role") in ("agent","user") and (m.get("text") or m.get("transcript"))
                and not m.get("room") and not m.get("speaker") and not m.get("control")]
    memory = notes(r.home)
    work = initiative.drafts(r.db, now)
    samples = {} if night else initiative.habit_samples(r.db, now)
    choices = ["night"] if night else ["outcome", "feeling", "waiting", "routine", "prep"]
    if not night:
        if samples:
            choices.append("pattern")
        if work:
            choices.append("draft")
        if not r.db.execute("SELECT 1 FROM nudges WHERE id LIKE 'care:day:interest:%' AND sent>?",
                            (now-7*86400,)).fetchone():
            choices.append("interest")
    payload = dict(now=local.isoformat(), night=night, messages=messages, choices=choices,
                   samples=samples, finished=[] if night else finished, response_windows=windows,
                   drafts=[] if night else [v.splitlines()[0] for v in work.values()],
                   profile=memory["PROFILE.md"][:50], commitments=memory["CONTINUITY.md"][:50],
                   feedback=memory["REFLECTION.md"][:50],
                   reminders=[row[0] for row in r.db.execute("SELECT title FROM tasks LIMIT 40")])
    model = yaml.safe_load((r.home / "config.yaml").read_text())["model"]["default"]
    raw = await asyncio.to_thread(isolated_reply, Path(__file__).with_name("CARE.md").read_text(),
                                  json.dumps(payload, ensure_ascii=False), model,
                                  r.home / "codex/auth.json", max_chars=500, timeout=22)
    result = parse(raw, payload)
    if not result or seq != r.hist.seq or r.busy():
        return ""
    kind, text = result
    ticket = uuid.uuid4().hex
    r.care_draft = (ticket, seq, time.monotonic()+8, night, kind, text)
    return ticket


async def deliver(r, ticket):
    draft = getattr(r, "care_draft", None)
    if not draft or draft[0] != ticket:
        return False
    r.care_draft = None
    _, seq, expires, night, kind, text = draft
    now = int(time.time())
    if seq != r.hist.seq or time.monotonic() > expires or not available(r, now, night, r.hist.page("owner", None, 30)[0]):
        return False
    key = "care:" + ("night:" if night else "day:") + kind + ":" + ticket
    r.db.execute("INSERT INTO nudges VALUES (?,?,1)", (key, now))
    await r.a.send("owner", text, metadata={"personal_check": True})
    return True
