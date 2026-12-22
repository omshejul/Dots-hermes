"""Owner-only working notes. No tool execution or external sends."""
import html
import json
import re
import time
import uuid
from datetime import datetime

if __package__:
    from .reminders import IST
else:
    from reminders import IST

DAY = 86400
COMMANDS = {"/habits", "/habits on", "/habits off", "/drafts", "/drafts clear"}


def init(db):
    from . import delegation
    delegation.init(db)
    db.execute("CREATE TABLE IF NOT EXISTS habit_consent(id INTEGER PRIMARY KEY, after_seq INTEGER)")
    db.execute("""CREATE TABLE IF NOT EXISTS preparations(
        source TEXT PRIMARY KEY, kind TEXT, title TEXT, body TEXT, created INTEGER)""")
    db.execute("CREATE TABLE IF NOT EXISTS inbox_cursor(source TEXT PRIMARY KEY, checked INTEGER)")
    db.execute("""CREATE TABLE IF NOT EXISTS decisions(
        source TEXT PRIMARY KEY, question TEXT, expires INTEGER, closed INTEGER DEFAULT 0)""")


def clear(db):
    if db.execute("SELECT 1 FROM sqlite_master WHERE name='commitments'").fetchone():
        db.execute("DELETE FROM tasks WHERE urgent=0 AND next IS NULL")
        db.execute("DELETE FROM commitments")
    for table in ("preparations", "habit_consent", "followups", "followup_seen", "unlock_wake", "decisions", "work_jobs", "specialist_sessions"):
        if db.execute("SELECT 1 FROM sqlite_master WHERE name=?", (table,)).fetchone():
            db.execute(f"DELETE FROM {table}")


def drafts(db, now):
    # Keep the source hash for a week to prevent regenerating dismissed work.
    db.execute("DELETE FROM preparations WHERE created<=?", (now - 7*DAY,))
    db.execute("UPDATE preparations SET title='',body='' WHERE created<=? AND body!=''", (now - 2*DAY,))
    return dict(db.execute("SELECT source, title || char(10) || body FROM preparations WHERE body!='' ORDER BY created DESC"))


def command(db, text, seq):
    text = text.strip().lower()
    if text not in COMMANDS:
        return None
    if text == "/habits on":
        db.execute("INSERT OR IGNORE INTO habit_consent VALUES (1,?)", (seq,))
        return "Habit learning is on. I’ll use new messages here for check-ins. Type /habits off to stop."
    if text == "/habits off":
        db.execute("DELETE FROM habit_consent")
        return "Habit learning is off. I won’t look for patterns anymore."
    if text == "/habits":
        state = "on" if db.execute("SELECT 1 FROM habit_consent").fetchone() else "off"
        return (f"Habit learning is {state}. With /habits on I can spot routines in new private messages "
                "from the last 28 days for check-ins. Use /habits off to stop.")
    if text == "/drafts clear":
        db.execute("UPDATE preparations SET title='',body=''")
        return "Cleared my drafts. Copies already in chat stay here."
    return "\n\n".join(drafts(db, int(time.time())).values()) or "No drafts ready right now."


def planning(db, candidates, active, now, *, context=()):
    if active is not None:
        for source, in db.execute("SELECT source FROM preparations WHERE source LIKE 'task:%' AND body!=''").fetchall():
            if source not in active:
                db.execute("UPDATE preparations SET title='',body='' WHERE source=?", (source,))
    ready = drafts(db, now)
    known = {row[0] for row in db.execute("SELECT source FROM preparations")}
    eligible = [s for s in candidates if s.startswith(("task:", "chat:", "event:", "open:")) and s not in known]
    eligible.extend(s for s in context if s not in known
                    and not (s.startswith("gmail-") and "gmail:" + s.partition(":")[2] in known))
    return dict(ready={k:v.splitlines()[0] for k,v in ready.items()}, can_prepare=eligible)


def record(db, plan, state, now):
    retire = plan.get("retire")
    if isinstance(retire, list):
        for key in retire:
            if isinstance(key, str) and key in state["ready"]:
                db.execute("UPDATE preparations SET title='',body='' WHERE source=?", (key,))
    item = plan.get("prepare")
    if not isinstance(item, dict) or item.get("source") not in state["can_prepare"]:
        return
    kind, title, body = item.get("kind"), item.get("title"), item.get("body")
    if kind not in ("draft", "comparison", "brief", "checklist"):
        return
    if not all(isinstance(v, str) and v.strip() and len(v) <= limit and "://" not in v and
               all(c.isprintable() or c == "\n" for c in v) for v, limit in ((title, 80), (body, 1200))):
        return
    if "\n" in title or db.execute("SELECT 1 FROM preparations WHERE title=? COLLATE NOCASE", (title.strip(),)).fetchone():
        return
    db.execute("INSERT OR IGNORE INTO preparations VALUES (?,?,?,?,?)",
               (item["source"], kind, title.strip(), body.strip(), now))


def habit_samples(db, now):
    # Infer on demand from the existing owner chat. No second history or inferred profile.
    row = db.execute("SELECT after_seq FROM habit_consent WHERE id=1").fetchone()
    if not row:
        return {}
    samples = {}
    for raw, in db.execute("""SELECT data FROM events WHERE chat='owner' AND seq>?
            AND json_extract(data,'$.role')='user' AND json_extract(data,'$.type')='message'
            ORDER BY seq DESC LIMIT 600""", (row[0],)):
        m = json.loads(raw)
        ts = m.get("ts", 0)/1000
        text = (m.get("text") or m.get("transcript") or "").strip()
        if m.get("room") or m.get("control") or not now-28*DAY < ts <= now or not text or text.startswith("/"):
            continue
        local = datetime.fromtimestamp(ts, IST)
        day = local.date().isoformat()
        if len(samples.get(day, [])) < 6:
            samples.setdefault(day, []).append([local.strftime("%H:%M"), text[:160]])
    return samples if len(samples) >= 3 else {}


def last_check(history):
    # A daily note never needs an answer, even before the next practical check.
    return max((m.get("ts", 0) for m in history if m.get("personal_check") and not m.get("daily_note")), default=0)


def response_windows(history, now):
    """Count conversation resuming within two hours, never infer sentiment."""
    counts = {}
    pending = None
    for m in history:
        ts = m.get("ts", 0)/1000
        if m.get("room") or m.get("control") or not now-28*DAY < ts <= now:
            continue
        if m.get("personal_check") and m.get("role") == "agent":
            slot = datetime.fromtimestamp(ts, IST).hour // 4 * 4
            pending = counts.setdefault(slot, [0, 0]), ts
            pending[0][0] += 1
        elif pending and m.get("role") == "user":
            if 0 < ts - pending[1] <= 7200:
                pending[0][1] += 1
            pending = None
    return counts


async def share_note(r, ident, text, now, previous):
    if (not isinstance(text, str) or not 0 < len(text.strip()) <= 150 or not text.isprintable()
            or text.strip().upper() == "SKIP" or any(text.strip() == old for _, old in previous)
            or re.search(r'https?[:/]|://|www\.|[@<>`?？؟]|\d{5,}', text, re.I)):
        return False
    with r._transaction():
        if not r.db.execute("INSERT OR IGNORE INTO nudges VALUES (?,?,1)", (ident, now)).rowcount:
            return False
        event = r.hist.add(dict(type="message", id=uuid.uuid4().hex, role="agent", chat="owner",
                                ts=now*1000, text=text.strip(), final=True, reminder=True,
                                personal_check=True, daily_note=True))
    await r.a._push(event)
    r.a._notify("message", event["id"], "New check-in from Menaka")
    return True


def pending_questions(db, now):
    """A question may wait for a quieter check. Retain no original inbox text."""
    # Keep only the digest through the separate inbox summary's retention window.
    db.execute("DELETE FROM decisions WHERE closed=1 AND expires<=?", (now,))
    db.execute("UPDATE decisions SET closed=1, question='', expires=? WHERE closed=0 AND expires<=?",
               (now+DAY, now))
    return dict(db.execute("SELECT source,question FROM decisions WHERE closed=0 ORDER BY expires"))


async def decide(r, plan, sources, pending, now, can_ask):
    """Ask at most once, on a fresh decision. A held question never fires by itself."""
    from .reminders import stamp
    db = r.db
    dropped = plan.get("drop_questions")
    if isinstance(dropped, list):
        for source in dropped:
            if isinstance(source, str) and source in pending:
                db.execute("UPDATE decisions SET closed=1, question='', expires=? WHERE source=? AND closed=0",
                           (now+DAY, source))
                pending.pop(source)
    item = plan.get("decision")
    if not isinstance(item, dict):
        return False
    source, question = item.get("source"), item.get("question")
    if (not isinstance(source, str) or (source not in sources and source not in pending)
            or (isinstance(dropped,list) and source in dropped)
            or not isinstance(question, str) or not 4 <= len(question.strip()) <= 150
            or not question.isprintable() or re.search(r'https?[:/]|www\.|[@<>`]|\d{5,}', question, re.I)):
        return False
    try:
        end = stamp(item["until"]) if item.get("until") else now + DAY
    except (ValueError, TypeError, AttributeError, OverflowError):
        return False
    if not now < end <= now + DAY:
        return False
    if source in pending:
        end = min(end, db.execute("SELECT expires FROM decisions WHERE source=?", (source,)).fetchone()[0])
    elif len(pending) >= 4 or db.execute("SELECT 1 FROM decisions WHERE source=?", (source,)).fetchone():
        return False
    ident = source.partition(":")[2]
    send = (can_ask and item.get("ask_now") is True and int(time.time()) < end and not r.busy())
    previous = r.hist.seq
    db.execute("BEGIN IMMEDIATE")
    try:
        db.execute("INSERT OR REPLACE INTO decisions VALUES (?,?,?,?)",
                   (source, "" if send else question, end, int(send)))
        if send:
            db.execute("INSERT INTO heartbeat_seen VALUES (?,?)", (ident, now))
            event = r.hist.add(dict(type="message", id=uuid.uuid4().hex, role="agent", chat="owner",
                                    ts=int(time.time()*1000), text=question.strip(), final=True,
                                    reminder=True, personal_check=True))
            db.execute("INSERT INTO nudges VALUES (?,?,1)", ("decision:"+ident, now))
        db.execute("COMMIT")
    except Exception:
        db.execute("ROLLBACK")
        r.hist.seq = previous
        raise
    if send:
        await r.a._push(event)
        r.a._notify("message", event["id"], "A question from Menaka")
    return send


def valid_ticket(data, mime):
    return (
        (mime == "image/jpeg" and data.startswith(b"\xff\xd8\xff") and data.endswith(b"\xff\xd9")) or
        (mime == "image/png" and data.startswith(b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR")
         and data.endswith(b"\x00\x00\x00\x00IEND\xaeB\x60\x82")) or
        (mime == "application/pdf" and re.match(rb"%PDF-(?:1\.[0-7]|2\.0)\s", data)
         and data.rstrip().endswith(b"%%EOF"))
    )


def ticket_card(fields, now):
    """Static, escaped display only. The original is always a separate attachment."""
    def field(name, limit):
        text = fields.get(name, "")
        if (not isinstance(text, str) or len(text) > limit or not text.isprintable()
                or re.search(r"`|://|www\.|@|\d{7,}", text, re.I)):
            raise ValueError
        return html.escape(text.strip())

    if not re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2})?([+-]\d{2}:\d{2}|Z)?", fields["starts_at"]):
        raise ValueError
    at = datetime.fromisoformat(fields["starts_at"])
    at = at.astimezone(IST) if at.tzinfo else at.replace(tzinfo=IST)
    title, venue = field("title", 100), field("venue", 120)
    section, seats = field("section", 40), field("seats", 60)
    if not title or not now-3600 < at.timestamp() <= now+DAY*365:
        raise ValueError
    details = "".join(f"<div>{label}<strong>{value}</strong></div>" for label, value in
                      (("Section", section), ("Seats", seats)) if value)
    when = at.strftime("%a, %-d %b %Y")
    clock = at.strftime("%-I:%M %p IST")
    card = f"""<!doctype html><html><head><meta charset="utf-8"><style>
body{{margin:0;font-family:var(--font-sans,system-ui);overflow-wrap:anywhere}}
article{{background:#132c4c;color:#fff;border-radius:18px;overflow:hidden}}
header{{padding:18px 20px}}h1{{margin:0 0 6px;font-size:1.45rem;line-height:1.16}}
address{{font-style:normal;color:#d1e5ff}}time{{display:block;margin-top:18px}}
strong{{display:block;font-size:1.42rem;line-height:1.25;font-variant-numeric:tabular-nums}}
time strong{{color:#9af2dc}}footer{{background:#dcf8f0;color:#102f39;
border-top:2px dashed #487983;display:flex;flex-wrap:wrap;gap:14px;padding:14px 20px}}
footer:empty{{display:none}}footer div{{flex:1 1 96px;font-size:.9rem}}
</style></head><body><article><header><h1>{title}</h1><address>{venue}</address>
<time>{when}<strong>{clock}</strong></time></header><footer>{details}</footer></article></body></html>"""
    return "```html-preview\n" + card + "\n```", int(at.timestamp()+6*3600)*1000
