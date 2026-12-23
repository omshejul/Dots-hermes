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


# Static line art shares the phone's accent. Only exact catalog keys can select it.
_ART = {
    "postcard": """<svg aria-hidden="true" class="art scene" viewBox="0 0 360 108">
<defs><linearGradient id="lake" x1="0" x2="0" y1="0" y2="1"><stop stop-color="currentColor" stop-opacity=".21"/><stop offset="1" stop-color="currentColor" stop-opacity="0"/></linearGradient><g id="rip"><path d="M0 0h10m5 0h20m-30 3h26M9 6h7m4 0h6"/></g><g id="tower">
<path fill="var(--background)" d="M-7 0h14v19H-7z"/>
<path d="M-8 0h16L6-2H-6ZM-6-2Q-7-6-1-9L0-11 1-9Q8-6 6-2Z" fill="var(--accent-surface)"/>
<path d="M0-14v4M-2-10h4M-6 7H6M-9 1H9M-8 8H8M-2-2Q-3-5 0-10q3 5 2 8"/>
<path d="M-5 7V3Q-3 0-1 3V7M1 7V3Q3 0 5 3V7M-5 10h10" stroke-width=".8"/>
</g></defs>
<circle cx="241" cy="43" r="34" fill="currentColor" opacity=".072"/>
<circle cx="241" cy="43" r="24" fill="currentColor" opacity=".24"/>
<path d="M0 40Q18 32 36 43T110 49L192 60Q215 43 228 49T261 49L290 36Q303 28 313 37T342 33L360 24V78H0" fill="currentColor" opacity=".1"/>
<path d="m0 64 13-6 20 6 25-5 98 7q28 6 49-4t34 0q14 6 41-7t39-7q11 6 41-8v38H0" fill="currentColor" opacity=".19"/>
<path d="M0 76h360v32H0Z" fill="url(#lake)"/>
<g fill="none" stroke="currentColor" stroke-width="1.1" stroke-linejoin="round" stroke-linecap="round">
<path d="M4 76h352M18 81h21m-12 3h6m118-3h43m8 0h12m114 4h20M145 90h33m-19 4h7m-85 4h17m197 1h16" opacity=".45"/>
<path d="M37 26q5 0 7 4 0-5 7-6m10-9q5 0 6 4 2-4 6-5m216 8q5 0 7 4 2-4 6-5m-22-7q3 0 5 3 2-4 5-4" />
<g transform="translate(17 0)">
<path d="M5 73v-7q-2-7 4-6 0-10 8-5 5-3 6 3t6 7v7M165 68q-6-7-1-8-3-8 3-8 4-9 8-1 8-1 7 7 8-1 4 10" fill="var(--accent-surface)"/>
<path d="M16 73v-19h16V42h24V31h20V19h32V39h29V47h23V73" fill="var(--background)"/>
<path d="M84 20q-1-4 7-8 8 4 7 8M91 8v4M75 20h33M80 27h23v10H80zM87 38v-8q4-5 9 0v8M31 46h25M50 40h20M53 33h21m46 10h16"/>
<use href="#tower" transform="translate(77 21) scale(0.81)"/>
<use href="#tower" transform="translate(106 21) scale(0.81)"/>
<use href="#tower" transform="translate(54 34) scale(0.75)"/>
<use href="#tower" transform="translate(127 39) scale(0.79)"/>
<use href="#tower" transform="translate(33 45) scale(0.7)"/>

<path d="M12 69v-9h25V49h31V39h47v12h25v-5h19v14h14v9Z" fill="var(--background)"/>
<path d="M64 41h55l-6-4H69ZM33 52h36m46 1h25m-72-9h47M12 62h24m31 0h48M38 59h29m48 0h24M75 47v15m33-15v15M7 69h174l9 7H-1Z" fill="var(--accent-surface)"/>
<use href="#tower" transform="translate(147 44) scale(0.95)"/>
<use href="#tower" transform="translate(24 58) scale(0.64)"/>
<use href="#tower" transform="translate(164 58) scale(0.63)"/>

<g stroke-width=".8" fill="var(--accent-surface)"><path d="M79 55v-5q1.4-2.7 2.8 0v5Z"/>
<path d="M85 55v-5q1.4-2.7 2.8 0v5Z"/>
<path d="M91 55v-5q1.4-2.7 2.8 0v5Z"/>
<path d="M97 55v-5q1.4-2.7 2.8 0v5Z"/>
<path d="M103 55v-5q1.4-2.7 2.8 0v5Z"/>
<path d="M42 58v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M48 58v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M54 58v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M60 58v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M119 58v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M125 58v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M131 58v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M39 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M45 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M51 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M57 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M63 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M69 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M75 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M81 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M87 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M98 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M104 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M110 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M116 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M122 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M128 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M134 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M142 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M147 67v-3q1.25-2.7 2.5 0v3Z"/>
<path d="M152 67v-3q1.25-2.7 2.5 0v3Z"/></g>
<path d="M87 69V59q4-5 9 0v10M2 73h184M67 48h7v12h-7m41-12h7v12h-7M11 71h162" stroke-width=".9"/>
</g>
<g stroke-width="1" opacity=".36"><use href="#rip" x="65" y="81"/><use href="#rip" x="98" y="86"/><use href="#rip" x="110" y="79"/><use href="#rip" x="221" y="82"/><path d="M229 92h14m-12 4h20m-9 3h3"/></g>
<g transform="translate(273 86)"><path d="M-5-1Q16 3 43-2L37 4H2Z" fill="var(--background)"/><path d="M4-1v-8h22v9M0-8l5-4h21l5 4ZM15-8v8M32-3l7 9" fill="var(--accent-surface)"/><path d="M1 7h18m5 0h8" opacity=".55"/></g>
</g></svg>""",
    "jaipur": """<svg class="art" viewBox="0 0 145 104" aria-hidden="true">
<circle class="wash" cx="70" cy="53" r="45"/>
<circle cx="109" cy="23" r="11" fill="currentColor" opacity=".27"/>
<g class="draw" stroke-width="1.25">
<path d="M14 38h30m-26 0q3-7 9-4 4-6 11 4M33 19q5 0 7 4 2-4 7-4m-1-7q4 0 5 3 1-3 5-3M4 96h134"/>
<g transform="translate(13,0)">
<path class="pale" d="M0 96V70H17V96"/>
<path class="paper" d="M0 70h17q-1-8-8.5-11Q1 62 0 70Z"/>
<path d="M8.5 59v-4M-1 71h19"/><defs>
<path id="window-row" d="M0 0h17m-15-2v-6l2-1.7 1.7 1.7v6m.9 0v-6l2-1.7 1.7 1.7v6m.9 0v-6l2-1.7 1.7 1.7v6" stroke-width=".95"/></defs><use href="#window-row" y="96"/><use href="#window-row" y="83"/></g>
<g transform="translate(30,0)">
<path class="pale" d="M0 96V57H17V96"/>
<path class="paper" d="M0 57h17q-1-8-8.5-11Q1 49 0 57Z"/>
<path d="M8.5 46v-4M-1 58h19"/><use href="#window-row" y="96"/><use href="#window-row" y="83"/><use href="#window-row" y="70"/></g>
<g transform="translate(47,0)">
<path class="pale" d="M0 96V44H17V96"/>
<path class="paper" d="M0 44h17q-1-8-8.5-11Q1 36 0 44Z"/>
<path d="M8.5 33v-4M-1 45h19"/><use href="#window-row" y="96"/><use href="#window-row" y="83"/><use href="#window-row" y="70"/><use href="#window-row" y="57"/></g>
<g transform="translate(64,0)">
<path class="pale" d="M0 96V31H17V96"/>
<path class="paper" d="M0 31h17q-1-8-8.5-11Q1 23 0 31Z"/>
<path d="M8.5 20v-4M-1 32h19"/><use href="#window-row" y="96"/><use href="#window-row" y="83"/><use href="#window-row" y="70"/><use href="#window-row" y="57"/><use href="#window-row" y="44"/></g>
<g transform="translate(81,0)">
<path class="pale" d="M0 96V44H17V96"/>
<path class="paper" d="M0 44h17q-1-8-8.5-11Q1 36 0 44Z"/>
<path d="M8.5 33v-4M-1 45h19"/><use href="#window-row" y="96"/><use href="#window-row" y="83"/><use href="#window-row" y="70"/><use href="#window-row" y="57"/></g>
<g transform="translate(98,0)">
<path class="pale" d="M0 96V57H17V96"/>
<path class="paper" d="M0 57h17q-1-8-8.5-11Q1 49 0 57Z"/>
<path d="M8.5 46v-4M-1 58h19"/><use href="#window-row" y="96"/><use href="#window-row" y="83"/><use href="#window-row" y="70"/></g>
<g transform="translate(115,0)">
<path class="pale" d="M0 96V70H17V96"/>
<path class="paper" d="M0 70h17q-1-8-8.5-11Q1 62 0 70Z"/>
<path d="M8.5 59v-4M-1 71h19"/><use href="#window-row" y="96"/><use href="#window-row" y="83"/></g>
<path class="paper" d="M62 96V79h21v17"/>
<path class="pale" d="M66 96V86l6.5-5 6.5 5v10"/>
<path d="M5 100h31m5 0h4m59 0h32" opacity=".7"/></g></svg>""",
    "train": """<svg class="art" viewBox="0 0 85 54" aria-hidden="true">
<path class="wash" d="M12 47V33a30 30 0 0 1 60 0v14Z"/>
<g class="draw" stroke-width="1.65">
<path d="M19 48h47M31 41l-6 7m28-7 6 7m-30-3h27"/>
<rect class="paper" x="23" y="8" width="38" height="33" rx="7.5"/>
<path d="M30 8V5h24v3M37 12h10"/>
<rect x="27" y="16" width="30" height="12" rx="2" class="pale"/>
<path d="M42 16v12M38 35h8m-8 3h8"/>
<circle cx="31" cy="34.5" r="2.1" class="solid"/>
<circle cx="53" cy="34.5" r="2.1" class="solid"/></g></svg>""",
    "taxi": """<svg class="art" viewBox="0 0 85 54" aria-hidden="true">
<path class="wash" d="M12 47V33a30 30 0 0 1 60 0v14Z"/>
<g class="draw" stroke-width="1.65">
<path d="M9 48h66M24 27l-5-4h-4v2l4 2m41 0 5-4h4v2l-4 2M36 15l1-5h10l1 5"/>
<path class="paper" d="M20 41v-8q0-4 4-7l5-10q1-2 4-2h18q3 0 4 2l5 10q4 3 4 7v8Z"/>
<path class="pale" d="m28 26 4-9h20l4 9Z"/>
<path d="M23 41v4h6v-4m32 0v4h-6v-4M36 34h12m-11 3h10"/>
<path class="solid" d="m25 31 6 1 1 3h-6Zm34 0-6 1-1 3h6Z"/></g></svg>""",
    "music": """<svg class="art" viewBox="0 0 140 136" aria-hidden="true">
<circle class="wash" cx="74" cy="75" r="53"/>
<g class="draw" stroke-width="1.6">
<path d="M22 51v-18l15-4v16M22 36l15-4m62 52V68l14 4v15" stroke-width="2"/>
<g class="solid" stroke="none" transform="rotate(-18 19 51)"><ellipse cx="18" cy="51" rx="5.5" ry="3.7"/></g>
<g class="solid" stroke="none"><ellipse cx="33" cy="45" rx="4.8" ry="3.4" transform="rotate(-15 33 45)"/><ellipse cx="95.5" cy="84" rx="4.8" ry="3.4" transform="rotate(-15 95.5 84)"/><ellipse cx="109" cy="87" rx="4.8" ry="3.4" transform="rotate(-15 109 87)"/></g>
<path d="M61 10q0 8-7 8 7 0 7 8 0-8 7-8-7 0-7-8ZM119 36q0 8-7 8 7 0 7 8 0-8 7-8-7 0-7-8ZM15 61v9m-4-4h8m78 37v12m-6-6h12m-22 12v6m-3-3h6"/>
<g transform="rotate(30 67 69)">
<path class="paper" d="M66 55C48 47 42 58 46 73Q49 80 41 87C15 112 46 132 66 129C93 132 113 107 91 87Q84 81 86 73C91 58 84 47 66 55Z"/>
<path class="pale" d="M66 60C51 54 47 60 50 71Q54 82 44 91C26 108 46 126 66 124C85 126 106 108 87 91Q78 83 82 71C86 58 79 54 66 60Z"/>
<path class="paper" d="M61 71l1-55h8l1 55zM61 16 59 0h14l-2 16Z"/>
<path d="M59 3h-3m3 5h-3m3 5h-3M73 3h3m-3 5h3m-3 5h3M62 24h8m-8 7h8m-8 7h8m-8 7h8m-8 7h8m-8 7h8m-8 7h8"/>
<circle cx="66" cy="84" r="11" class="paper"/>
<circle cx="66" cy="84" r="8" class="solid"/>
<path d="M55 105h22v2H55Z" class="solid"/>
<path d="M64 4v100m4-100v100" stroke-width=".8"/>
<path d="M64 76v16m4-16v16" stroke-width=".7" class="cut"/></g></g></svg>""",
    "desk": """<svg class="art" viewBox="0 0 140 105" aria-hidden="true">
<path class="wash" d="M26 99Q11 86 12 57A47 47 0 0 1 58 11h13a44 44 0 0 1 44 44v44Z"/>
<g class="draw" stroke-width="1.55">
<path d="M5 98h127M33 31h70v3H33z" class="paper"/>
<path d="M42 30V16h4v14m2 0V13h5v17m6-1-4-13 4-1 4 13Z"/>
<path class="paper" d="M70 29V8h16v21z"/>
<path d="M73 24l4-5 2 2 4-5"/>
<circle cx="75.5" cy="14" r="1" class="solid"/>
<path class="pale" d="M92 30l-1-8h10l-2 8z"/>
<path d="M96 21q0-10-6-9 0 5 6 7m1 2q0-10 7-9 0 5-7 7"/>
<path class="paper" d="M19 60h98v5H19zM22 65v32h3V65m64 0v32h24V65z"/>
<path d="M90 75h22M90 85h22m-14-15h5m-5 10h5m-5 10h5"/>
<path class="paper" d="M44 57V40h30v17zM40 57h38l-2 3H42z"/>
<circle class="solid" cx="59" cy="48" r="1.5"/>
<path d="M99 58l5-16-10-5m-1 19h12m-13 4h14"/>
<circle cx="104" cy="42" r="2.3" class="paper"/>
<path d="M82 41l6-5q5-3 7 3l-2 8Z" class="pale"/>
<path d="M84 43q-1 5 5 3"/>
<path d="M38 81h35m-30-1-3 17m28-17 4 17"/>
<path class="paper" d="M42 82q-4 0-5-7l-1-8q-1-6 5-6h25q5 0 5 6l-1 9q-1 6-5 6Z"/>
<path d="M42 67v6m6-6v6m6-6v6m6-6v6m6-6v6" opacity=".58"/>
<path class="pale" d="M12 97 9 83h17l-3 14Z"/>
<path d="M18 83q2-15-9-19-1 10 8 13m1 5q4-14 10-13 1 9-10 12m0 1q-3-5-13-5 0 5 11 5"/>
<path d="M122 21v10m-5-5h10m-4 16v4m-2-2h4" stroke-width="1.8"/>
</g></svg>""",
    "trip": """<svg class="art" viewBox="0 0 140 100" aria-hidden="true">
<circle class="wash" cx="70" cy="55" r="44"/>
<circle cx="95" cy="26" r="15" class="pale"/>
<g class="draw" stroke-width="1.6">
<path d="M10 82h120M22 87h77m7 0h10M11 75l40-47 41 49m-22-27 12-14 44 43M39 42l9-3 7 6 3-8M77 43l6 4 5-3M23 22q5-1 8 4 2-6 8-6m1-6q4 0 6 4 3-4 8-4"/>
<path class="paper" d="M8 82Q43 58 80 65t52 17z"/>
<path d="M31 82q-2-10 24-13t6-5m-8 18q-6-7 11-11t2-7"/>
<path class="pale" d="m90 74 10-23 10 23zm17-3 8-17 8 17Z"/>
<path d="M100 68v14m15-15v13"/></g></svg>""",
    "ticket": """<svg class="art" viewBox="0 0 140 105" aria-hidden="true">
<circle class="wash" cx="70" cy="53" r="48"/>
<g class="draw" stroke-width="1.75">
<g transform="rotate(-19 69 54)">
<path class="paper" d="M20 25h99v18a10 10 0 0 0 0 20v18H20V63a10 10 0 0 0 0-20Z"/>
<path d="M89 26v55" stroke-dasharray="3 4"/>
<path class="pale" d="m58 36 5 11 12 2-9 9 2 12-10-6-11 6 2-12-9-9 12-2Z"/>
<path d="M97 36v34m5-34v17m0 6v11"/></g>
<path d="M34 9v14m-7-7h14m77 56v14m-7-7h14M12 28v6m-3-3h6"/></g></svg>""",
}


# Cards are compiled before storage so chat, replay, image notifications and
# clipboard export all receive the same ordinary, self-contained HTML block.
_CARD_STYLE = """
body{font-variant-numeric:tabular-nums;overflow-wrap:anywhere;letter-spacing:-.012em}
.lid,.line,.when,.facts{display:flex;align-items:baseline;justify-content:space-between;gap:.5rem}
.lid{align-items:center;margin-bottom:.65rem}h1{letter-spacing:-.026em}
.postcard{display:block}
.postcard h1{font:600 1.375rem/1.16 Georgia,serif !important}
.postcard .art{width:auto;max-width:100%;height:6rem;margin:0 auto .5rem}
.postcard .scene{width:100%;height:auto;max-height:9rem}
.art{display:block;width:40%;flex:none;color:var(--accent)}
.draw{fill:none;stroke:currentColor;stroke-linecap:round;stroke-linejoin:round}
.wash{fill:currentColor;opacity:.12}.solid{fill:currentColor}
.paper{fill:var(--background)}.cut{stroke:var(--background)}.pale{fill:var(--accent-surface)}
@media(max-width:14em){.art{display:none}}
"""
_ESTIMATE = """
.line{font-size:.94rem;padding:.54rem 0;border-top:1px solid var(--border)}
.line>:last-child{text-align:right;font-weight:550}
.sum{border-top:1px dashed var(--muted-foreground);padding:.62rem 0 0;font-size:1rem;font-weight:600}
.sum data{font-size:1.38rem;color:var(--accent);line-height:1.15}
"""
_INDEX = """
.stops{display:grid;grid-template-columns:fit-content(34%) minmax(0,1fr);font-size:.94rem;line-height:1.35}
.stops>*{padding:.53rem 0;border-top:1px solid var(--border);min-width:0}
.stops>:nth-last-child(-n+2){padding-bottom:0}
.stops>aside{padding-right:.9rem;font-size:.82rem;line-height:1.28rem;color:var(--accent);font-weight:600}
.stop{font-weight:500;text-wrap:pretty}
.stop aside{font-size:.86rem;font-weight:400;color:var(--muted-foreground)}
.postcard+.stops>*{border:0;padding-top:.3rem;padding-bottom:.3rem}
.postcard+.stops>aside{font-weight:400;color:var(--muted-foreground)}
@media(max-width:15rem){
    .stops{grid-template-columns:1fr}
    .stops>.stop{padding-top:0;border:0}
    .stops>aside{padding-right:0;padding-bottom:0}
}
"""
_COMPARE = """
table{width:100%;table-layout:fixed;border-collapse:collapse;font-size:.9rem}
th,td{text-align:center;padding:.52rem .16rem}
th:first-child{text-align:left;font-weight:400;padding-left:0}
td{border-top:1px solid var(--border);font-weight:550}
tbody th{border-top:1px solid var(--border)}
th aside{color:var(--muted-foreground)}
th .art{width:4.5rem;max-width:100%;margin:0 auto .2rem}
thead th{padding-top:0;vertical-align:bottom}
.take{margin-top:.55rem;font-size:.94rem}
"""
_TICKET = """
address{font-style:normal;margin-top:.4rem;color:var(--muted-foreground);font-size:.94rem}
.when,.facts{flex-wrap:wrap;font-weight:600}
.facts{border-top:1px dashed var(--muted-foreground);margin-top:1rem;padding-top:.85rem}
.facts div{flex:1 1 auto;text-align:center}
.facts div:last-child{text-align:right}.facts div:first-child{text-align:left}
.facts aside{font-size:.82rem;font-weight:400;color:var(--muted-foreground);margin-bottom:.15rem}
"""


def _card(style, title, contents, art="", venue=""):
    illustration = _ART.get(art, "")
    lid = "lid postcard" if illustration else "lid"
    heading = f'<div class="{lid}">{illustration}<h1>{title}</h1>{venue}</div>'
    return ('```html-preview\n<!doctype html><html><head><meta charset="utf-8"><style>'
            + _CARD_STYLE + style + '</style></head><body>' + heading + contents + '</body></html>\n```')


def _layout(kind, art, title, rows):
    # Cells are already escaped. Reject a broken shape instead of dropping values.
    if kind == "estimate":
        if len(rows) < 2:
            raise ValueError
        lines = "".join(f'<div class="line"><div>{k}</div><data>{v}</data></div>' for k, v in rows[:-1])
        label, total = rows[-1]
        lines += f'<div class="line sum"><div>{label}</div><data>{total}</data></div>'
        return _card(_ESTIMATE, title, lines, art)
    if kind in ("index", "timeline"):
        stops = []
        for row in rows:
            if len(row) not in (2, 3):
                raise ValueError
            note = f'<aside>{row[2]}</aside>' if len(row) == 3 else ""
            stops.append(f'<aside>{row[0]}</aside><div class="stop">{row[1]}{note}</div>')
        return _card(_INDEX, title, '<div class="stops">' + "".join(stops) + '</div>', art)

    first, second = rows[0]
    icons = art.split(",") if "," in art else ("", "")
    a, b = (_ART.get(icon, "") for icon in icons)
    take = f'<div class="take">{rows.pop()[0]}</div>' if len(rows[-1]) == 1 else ""
    if len(rows) < 2:
        raise ValueError
    header = f'<thead><tr><th></th><th>{a}{first}</th><th>{b}{second}</th></tr></thead>'
    data = "".join(f'<tr><th scope="row"><aside>{k}</aside></th><td>{x}</td><td>{y}</td></tr>'
                   for k, x, y in rows[1:])
    return _card(_COMPARE, title, f'<table>{header}<tbody>{data}</tbody></table>{take}',
                 art if "," not in art else "")


_FENCE = re.compile(r"(?m)^ {0,3}(`{3,}|~{3,})([^\n]*)$")


def render_card(text, limit, *, streaming=False):
    """Expand one owner reply. Leave quoted examples, other fences and ordinary text alone."""
    if "menaka-" not in text.lower():
        return text
    start = _FENCE.search(text)
    if not start:
        return text
    info = start[2].strip().lower().split()
    if not info or info[0] not in ("menaka-index", "menaka-estimate", "menaka-timeline", "menaka-compare"):
        return text
    before = text[:start.start()]
    end = _FENCE.search(text, start.end())
    if not end or not end[1].startswith(start[1]) or end[2].strip():
        if streaming:
            return before + "…"
        return text
    body = text[start.end():end.start()].strip()
    after = text[end.end():]
    # Preserve the readable rows as literal text on malformed or oversized cards.
    fallback = before + "```text\n" + body + "\n```" + after
    if not body or len(body) > 6000 or _FENCE.search(after):
        return fallback
    lines = [html.escape(line.strip()).replace("`", "&#96;") for line in body.splitlines() if line.strip()]
    if len(lines) < 2:
        return fallback
    rows = [[cell.strip() for cell in line.split("|")] for line in lines[1:]]
    if any(not cell for row in rows for cell in row):
        return fallback
    try:
        card = _layout(info[0][7:], "".join(info[1:]), lines[0], rows)
    except ValueError:
        return fallback
    result = before + card + after
    return result if len(result) <= limit else fallback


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
    art = fields.get("illustration", "ticket")
    if art not in ("music", "ticket", "minimal"):
        raise ValueError
    details = "".join(f'<div><aside>{label}</aside>{value}</div>' for label, value in (
        ("Gates open", field("gates_open", 16)), ("Section", section),
        ("Row", field("row", 16)), ("Seats", seats)) if value)
    when = at.strftime("%a, %-d %b %Y")
    clock = at.strftime("%-I:%M %p IST")
    content = f'<div class="when"><time>{when}</time><time>{clock}</time></div>'
    if details:
        content += f'<div class="facts">{details}</div>'
    card = _card(_TICKET, title, content, art, f"<address>{venue}</address>" if venue else "")
    return card, int(at.timestamp()+6*3600)*1000
