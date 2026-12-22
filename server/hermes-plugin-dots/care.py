"""Occasional phone-initiated check-ins. No raw unlock history or queued sends."""
import asyncio
import json
import time
import uuid
from datetime import datetime
from pathlib import Path

from . import commitments, initiative
from .heartbeat import allowed, google, label
from .morning import notes
from .reminders import IST, quiet_since, ready_after, wake_until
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
    if kind == "followup":
        def words(value):
            return "".join(c for c in value.casefold() if c.isalnum())
        proposed = words(text)
        if not proposed or proposed == words(payload["unanswered"]) or any(q in text for q in "?？؟"):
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


def followup_candidate(db, recent, last):
    """Only a private question or a practical check-in can get a second turn."""
    if not recent:
        return False
    question = recent[-1]
    if (question.get("role") != "agent" or question.get("type") != "message"
            or not question.get("final") or question.get("room") or question.get("speaker")
            or question.get("control") or question.get("kind") or not question.get("ts")
            or not question.get("text") or len(question["text"]) > 300):
        return False
    if question.get("personal_check"):
        # Match the original check-in, never a previous follow-up, habit prompt or late night.
        return bool(last and 0 <= question["ts"] / 1000 - last < 10 and db.execute(
            """SELECT 1 FROM nudges WHERE sent=? AND
               (id LIKE 'care:day:waiting:%' OR id LIKE 'care:day:prep:%')""", (last,)
        ).fetchone())
    if (question.get("reminder") or not question.get("turn")
            or not any(q in question["text"] for q in "?？؟")):
        return False
    owner = next((m for m in reversed(recent) if m.get("role") == "user"), None)
    return bool(owner and owner.get("id") == question["turn"] and not owner.get("room")
                and owner.get("ts", 0) > (last or 0) * 1000
                and not owner.get("control") and not (owner.get("text") or "").startswith("/"))


def quiet_moment(r, now, night, recent):
    hour = datetime.fromtimestamp(now, IST).hour
    if not (hour < 4 if night else 9 <= hour < 21) or r.busy() or wake_until(r.db, now) or ready_after(r.db, now) > now:
        return False
    if any(m.get("ts", 0) > (now-1800)*1000 for m in recent):
        return False
    return not r.db.execute("SELECT 1 FROM tasks WHERE next BETWEEN ? AND ? OR due BETWEEN ? AND ?",
                            (now-900, now+1800, now-900, now+1800)).fetchone()


def available(r, now, night, recent):
    """Return the eligible mode, or None when this opportunity must stay quiet."""
    if not quiet_moment(r, now, night, recent):
        return None
    last, late, any_nudge, count = r.db.execute(
        """SELECT max(CASE WHEN id LIKE 'care:%' THEN sent END),
                  max(CASE WHEN id LIKE 'care:night:%' THEN sent END), max(sent), sum(sent>=?)
           FROM nudges WHERE casual=1""", (quiet_since(r.db, now-86400),)).fetchone()
    if (count or 0) >= 3 or (any_nudge and now-any_nudge < 7200) or (night and late and now-late < 72*3600):
        return None
    if last and now - last < initiative.DAY:
        return None
    # A no-reply note doesn't replace the question she was asked.
    exchanges = [m for m in recent if not m.get("daily_note")]
    if followup_candidate(r.db, exchanges, last):
        age = now - exchanges[-1]["ts"] / 1000
        if not night and initiative.DAY <= age < 3 * initiative.DAY:
            return "followup"
        if age < 3 * initiative.DAY:
            return None
    # Reminder maintenance prunes old nudge rows. Silence in the private chat still counts.
    since = max(initiative.last_check(recent), (last or 0) * 1000)
    if since and not any(m.get("role") == "user" and not m.get("room") and not m.get("control")
                         and m.get("ts", 0) > since for m in recent):
        return None
    return "regular"


async def prepare(r, night):
    import yaml
    now = int(time.time())
    if now < getattr(r, "care_after", 0):
        return ""
    recent = r.hist.page("owner", None, 30)[0]
    mode = available(r, now, night, recent)
    if not mode:
        return ""
    local = datetime.fromtimestamp(now, IST)
    r.care_after = now + 4*3600
    seq = r.hist.seq
    if not await asyncio.to_thread(allowed):
        return ""
    finished = await asyncio.to_thread(calendar_context, r.home, local)
    if finished is None or seq != r.hist.seq or r.busy():
        return ""
    windows = initiative.response_windows(r.hist.page("owner", None, 400)[0], now)
    messages = [[m.get("ts"), m["role"], (m.get("text") or m.get("transcript"))[:300]] for m in recent
                if m.get("role") in ("agent","user") and (m.get("text") or m.get("transcript"))
                and not m.get("room") and not m.get("speaker") and not m.get("control") and not m.get("ticket")]
    memory = notes(r.home)
    payload = dict(now=local.isoformat(), night=night, messages=messages, response_windows=windows,
                   profile=memory["PROFILE.md"][:50], feedback=memory["REFLECTION.md"][:50])
    topics = {} if night else commitments.snapshot(r.db, now, closed=True)
    if not night:
        payload.update(finished=finished, commitments=memory["CONTINUITY.md"][:50],
                       tracked=[commitments.public(c) for c in topics.values()],
                       reminders=[row[0] for row in r.db.execute("SELECT title FROM tasks WHERE next IS NOT NULL LIMIT 40")])
    if night:
        payload["choices"] = ["night"]
    elif mode == "followup":
        question = next(m["text"] for m in reversed(recent) if not m.get("daily_note"))
        payload.update(choices=["followup"], unanswered=question, samples={}, drafts=[])
    else:
        work = initiative.drafts(r.db, now)
        samples = initiative.habit_samples(r.db, now)
        choices = ["outcome", "feeling", "waiting", "routine", "prep"]
        if any(c["ready"] for c in topics.values()):
            choices.append("commitment")
        if samples:
            choices.append("pattern")
        if work:
            choices.append("draft")
        if not r.db.execute("SELECT 1 FROM nudges WHERE id LIKE 'care:day:interest:%' AND sent>?",
                            (now-7*86400,)).fetchone():
            choices.append("interest")
        payload.update(choices=choices, samples=samples, drafts=[v.splitlines()[0] for v in work.values()])
    model = yaml.safe_load((r.home / "config.yaml").read_text())["model"]["default"]
    raw = await asyncio.to_thread(isolated_reply, Path(__file__).with_name("CARE.md").read_text(),
                                  json.dumps(payload, ensure_ascii=False), model,
                                  r.home / "codex/auth.json", max_chars=500, timeout=22, tools_off=True, effort="low")
    result = parse(raw, payload)
    if not result or seq != r.hist.seq or r.busy():
        return ""
    kind, text = result
    topic = None
    if kind == "commitment":
        key = json.loads(raw).get("id")
        if not isinstance(key, str) or key not in topics or not topics[key]["ready"]:
            return ""
        topic = topics[key]
    ticket = uuid.uuid4().hex
    r.care_draft = (ticket, seq, time.monotonic()+8, night, kind, text, topic)
    return ticket


async def deliver(r, ticket):
    draft = getattr(r, "care_draft", None)
    if not draft or draft[0] != ticket:
        return False
    r.care_draft = None
    _, seq, expires, night, kind, text, topic = draft
    now = int(time.time())
    if seq != r.hist.seq or time.monotonic() > expires:
        return False
    mode = available(r, now, night, r.hist.page("owner", None, 30)[0])
    if mode != ("followup" if kind == "followup" else "regular"):
        return False
    key = "care:" + ("night:" if night else "day:") + kind + ":" + ticket
    with r.db:
        r.db.execute("BEGIN IMMEDIATE")
        if topic:
            current = commitments.snapshot(r.db, now).get(topic["id"])
            if current != topic:
                return False
            commitments.contacted(r.db, topic["id"], now)
        r.db.execute("INSERT INTO nudges VALUES (?,?,1)", (key, now))
    await r.a.send("owner", text, metadata={"personal_check": True})
    return True
