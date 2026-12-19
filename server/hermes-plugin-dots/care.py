"""Occasional phone-initiated check-ins. No raw unlock history or queued sends."""
import asyncio
import json
import time
import uuid
from datetime import datetime
from pathlib import Path

from .heartbeat import allowed, google
from .morning import notes
from .reminders import IST
from .reminder_voice import isolated_reply


def occupied(home, local):
    from datetime import timedelta
    rows = google(home, "calendar", "events", "primary", "--from="+local.isoformat(),
                  "--to="+(local+timedelta(minutes=15)).isoformat(), "--all-pages")["events"]
    return any(e.get("status") == "confirmed" and e.get("transparency") != "transparent"
               and e.get("start", {}).get("dateTime")
               and not any(a.get("self") and a.get("responseStatus") == "declined"
                           for a in e.get("attendees", [])) for e in rows or [])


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
        m.get("role") == "user" and m.get("ts", 0) > last*1000 for m in recent))


async def prepare(r, night):
    import yaml
    now = int(time.time())
    recent = r.hist.page("owner", None, 30)[0]
    if now < getattr(r, "care_after", 0) or not available(r, now, night, recent):
        return ""
    r.care_after = now + 4*3600
    seq = r.hist.seq
    if not await asyncio.to_thread(allowed):
        return ""
    local = datetime.fromtimestamp(now, IST)
    if await asyncio.to_thread(occupied, r.home, local):
        return ""
    messages = [[m.get("ts"),m["role"],m["text"][:300]] for m in recent
                if m.get("role") in ("agent","user") and m.get("text") and not m.get("room")]
    memory = notes(r.home)
    payload = dict(now=local.isoformat(), night=night, messages=messages,
                   profile=memory["PROFILE.md"][:50], commitments=memory["CONTINUITY.md"][:50],
                   reminders=[row[0] for row in r.db.execute("SELECT title FROM tasks LIMIT 40")])
    model = yaml.safe_load((r.home / "config.yaml").read_text())["model"]["default"]
    raw = await asyncio.to_thread(isolated_reply, Path(__file__).with_name("CARE.md").read_text(),
                                  json.dumps(payload, ensure_ascii=False), model,
                                  r.home / "codex/auth.json", max_chars=180, timeout=18)
    text = raw.strip()
    if not text or text.upper().startswith("SKIP") or "\n" in text or seq != r.hist.seq or r.busy():
        return ""
    ticket = uuid.uuid4().hex
    r.care_draft = (ticket, seq, time.monotonic()+8, night, text)
    return ticket


async def deliver(r, ticket):
    draft = getattr(r, "care_draft", None)
    if not draft or draft[0] != ticket:
        return False
    r.care_draft = None
    _, seq, expires, night, text = draft
    now = int(time.time())
    if seq != r.hist.seq or time.monotonic() > expires or not available(r, now, night, r.hist.page("owner", None, 30)[0]):
        return False
    key = "care:" + ("night:" if night else "day:") + ticket
    r.db.execute("INSERT INTO nudges VALUES (?,?,1)", (key, now))
    await r.a.send("owner", text, metadata={"personal_check": True})
    return True
