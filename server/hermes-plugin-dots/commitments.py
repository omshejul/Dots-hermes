"""Durable, owner-only commitments. A review time is permission to reconsider, never a send."""
import uuid
from datetime import datetime

if __package__:
    from . import followups
else:
    import followups

CLOSED = ("completed", "no_longer_relevant")
STATES = ("pending", "in_progress", "postponed", "waiting", *CLOSED)


def init(db):
    # A local Done survives deletion of the reminder and a gateway restart.
    db.execute("""CREATE TABLE IF NOT EXISTS task_links(
        reminder TEXT PRIMARY KEY, list_id TEXT NOT NULL, task_id TEXT NOT NULL,
        etag TEXT NOT NULL, done INTEGER)""")
    db.execute("""CREATE TABLE IF NOT EXISTS commitments(
        id TEXT PRIMARY KEY, title TEXT NOT NULL, state TEXT NOT NULL, note TEXT DEFAULT '',
        review_at INTEGER, changed INTEGER, evidence INTEGER DEFAULT 0, last_sent INTEGER DEFAULT 0,
        checks INTEGER DEFAULT 0, version TEXT NOT NULL)""")
    columns = {r[1] for r in db.execute("PRAGMA table_info(commitments)")}
    if "one_off" not in columns:
        db.execute("ALTER TABLE commitments ADD COLUMN one_off INTEGER NOT NULL DEFAULT 0")
    if "retry_until" not in columns:
        db.execute("ALTER TABLE commitments ADD COLUMN retry_until INTEGER")
        # Bring forward open reminder checks only. Leave muted topics and old conversations alone.
        db.execute("""UPDATE commitments SET retry_until=0 WHERE state='pending' AND review_at IS NOT NULL
            AND (id IN (SELECT id FROM tasks WHERE urgent=0 AND next IS NULL AND last>0)
              OR id IN (SELECT commitment FROM followups WHERE due>0))""")
    # Existing ordinary reminders that already fired used to repeat at a fixed hour.
    # Keep the batch for notification actions. Leave unserved requests and alarms alone.
    db.execute("""INSERT OR IGNORE INTO commitments(id,title,state,review_at,changed,last_sent,checks,version)
        SELECT id,title,'pending',0,last,last,max(0,tries-1),lower(hex(randomblob(16))) FROM tasks
        WHERE urgent=0 AND explicit=0 AND batch IS NOT NULL""")
    db.execute("UPDATE tasks SET next=NULL WHERE urgent=0 AND explicit=0 AND batch IS NOT NULL AND next IS NOT NULL")

    # Older versions queued another automatic question after every delivery.
    # Leave the first check, user-set times and deliberately planned pairs intact.
    db.execute("""DELETE FROM followups WHERE id='fu-auto-' || commitment
        AND commitment IN (SELECT id FROM commitments WHERE checks>0 AND review_at IS NULL)""")


def next_slot(now):
    due = ((now + 7200 + 299) // 300) * 300
    return daytime(due)


def daytime(due):
    local = datetime.fromtimestamp(due, followups.IST)
    if 8 <= local.hour < 22:
        return due
    morning = int(local.replace(hour=9, minute=30, second=0, microsecond=0).timestamp())
    return morning + (followups.DAY if local.hour >= 22 else 0)


def _next(db, key, now, *, question=""):
    row = db.execute("""SELECT title,checks,retry_until,one_off FROM commitments
        WHERE id=? AND retry_until IS NOT NULL AND state NOT IN ('completed','no_longer_relevant')
        AND NOT EXISTS(SELECT 1 FROM tasks WHERE id=? AND next IS NOT NULL)
        AND NOT EXISTS(SELECT 1 FROM followups WHERE commitment=?)""", (key,key,key)).fetchone()
    if not row:
        return
    title, checks, expires, once = row
    due = next_slot(now)
    if now < expires <= due and not checks and db.execute(
            "SELECT 1 FROM tasks WHERE id=? AND batch IS NOT NULL", (key,)).fetchone():
        # No room for a follow-up before the next slot. Keep this notification's
        # Done and Snooze actions valid until then, including across restarts.
        return
    if (once and checks) or (expires and due >= expires):
        finish(db,key,"no_longer_relevant",now)
        return
    if once or medicine_check(title):
        question = NEUTRAL_CHECK
    elif not isinstance(question, str) or not question.strip() or not question.isprintable() or len(question)>150:
        clean = " ".join(title.split())[:120]
        question = ("Did you get to this? " + clean) if clean.isprintable() else NEUTRAL_CHECK
    cursor = 0
    if db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='events'").fetchone():
        cursor = db.execute("SELECT coalesce(max(seq),0) FROM events WHERE chat='owner'").fetchone()[0]
    return followups.save(db, dict(mode="time",at=followups.iso(due),title=question),
                          now, commitment=key, cursor=cursor, automatic=True)


def arm(db, key, title, now, *, question="", expires=0, one_off=False):
    """One task per alarm occurrence or place crossing, including on replay."""
    if expires and now >= expires:
        return
    once = one_off or medicine_check(title, question)
    created = db.execute("""INSERT OR IGNORE INTO commitments
        (id,title,state,changed,last_sent,version,retry_until,one_off)
        VALUES(?,?,'pending',?,?,?,?,?)""",
        (key,title[:120],now,now,uuid.uuid4().hex,expires,int(once)))
    if created.rowcount:
        return _next(db, key, now, question=question)


def snapshot(db, now, *, closed=False):
    rows = db.execute("""SELECT c.id,c.title,c.state,c.note,c.review_at,c.changed,c.evidence,c.last_sent,
        c.checks,c.version,t.next,c.retry_until,c.one_off,
        EXISTS(SELECT 1 FROM followups f WHERE f.commitment=c.id AND f.id LIKE 'fu-auto-%'),EXISTS(SELECT 1 FROM followups f WHERE f.commitment=c.id
            AND (f.phone_until>? OR f.due>?))
        FROM commitments c LEFT JOIN tasks t ON t.id=c.id
        WHERE c.state NOT IN ('completed','no_longer_relevant') OR (? AND c.changed>?)
        ORDER BY c.changed DESC""", (now, now-followups.GAP, closed, now-followups.DAY))
    return {key: dict(id=key, title=title, state=state, note=note, changed=followups.iso(changed),
                      last_sent=followups.iso(sent), checks=checks, review_at=followups.iso(review),
                      scheduled=followups.iso(next_at), planned=bool(planned),
                      ready=bool(review is not None and review <= now and not planned and next_at is None
                                 and state not in CLOSED and now-sent >= followups.GAP),
                      version=version, evidence=evidence, fallback=bool(fallback),
                      repeating=expires is not None, single_check=bool(once))
            for key,title,state,note,review,changed,evidence,sent,checks,version,next_at,expires,once,fallback,planned in rows}


def public(row):
    return {k:v for k,v in row.items() if k not in ("version","evidence")}


def link_task(db, key, row):
    if row.get("list") and row.get("id") and row.get("etag"):
        db.execute("INSERT OR IGNORE INTO task_links VALUES(?,?,?,?,NULL)",
                   (key, row["list"], row["id"], row["etag"]))


def finish(db, key, state, now):
    if state == "completed":
        db.execute("UPDATE task_links SET done=? WHERE reminder=? AND done IS NULL", (now, key))
    else:
        db.execute("DELETE FROM task_links WHERE reminder=? AND done IS NULL", (key,))
        db.execute("UPDATE planned SET task=NULL WHERE task=? AND source LIKE 'task:%'", (key,))
    db.execute("DELETE FROM followups WHERE commitment=?", (key,))
    db.execute("""UPDATE commitments SET state=?,changed=?,note='',review_at=NULL,retry_until=NULL,version=?
                  WHERE id=? AND state NOT IN ('completed','no_longer_relevant')""",
               (state, now, uuid.uuid4().hex, key))
    db.execute("DELETE FROM tasks WHERE id=? AND urgent=0 AND period=0", (key,))


def overlaps_next(db, key, due):
    # A later slot supersedes this occurrence. Never acknowledge a move that
    # maintenance would silently discard before it could be delivered.
    return db.execute("SELECT 1 FROM commitments WHERE id=? AND retry_until>0 AND retry_until<=?",
                      (key, due)).fetchone() is not None


def defer(db, key, due, now):
    db.execute("DELETE FROM followups WHERE commitment=?", (key,))
    db.execute("""UPDATE commitments SET state='postponed',review_at=?,changed=?,version=? WHERE id=?""",
               (due, now, uuid.uuid4().hex, key))


def handed_off(db, key, title, now, sent, *, expires=0):
    db.execute("""INSERT INTO commitments(id,title,state,review_at,changed,last_sent,version)
        VALUES(?,?,'pending',0,?,?,?) ON CONFLICT(id) DO UPDATE SET title=excluded.title,
        state='pending',review_at=0,changed=excluded.changed,last_sent=excluded.last_sent,
        version=excluded.version""", (key,title,now,now if sent else 0,uuid.uuid4().hex))
    question = ""
    # Skipping an intrusive first alert doesn't establish completion either.
    desc, prompt = db.execute("SELECT description,checkin FROM tasks WHERE id=?", (key,)).fetchone()
    if prompt:
        import json
        try:
            question = json.loads(prompt)["question"]
        except (ValueError, KeyError, TypeError):
            pass
    db.execute("UPDATE commitments SET retry_until=coalesce(retry_until,?),one_off=?,checks=0 WHERE id=?",
               (expires,int(medicine_check(title,desc,prompt)),key))
    _next(db, key, now, question=question)


def contacted(db, key, now, *, sent=True):
    # Wait for news after delivery. A planned pair keeps its other check.
    # Preserve changed so a late reply can still close the topic at the heartbeat.
    db.execute("""UPDATE commitments SET review_at=NULL,version=?,checks=checks+?,
        last_sent=CASE WHEN ? THEN ? ELSE last_sent END WHERE id=?""",
               (uuid.uuid4().hex, int(sent), sent, now, key))
    if not sent:
        db.execute("UPDATE commitments SET retry_until=NULL WHERE id=?", (key,))
    elif db.execute("SELECT 1 FROM commitments WHERE id=? AND one_off=1", (key,)).fetchone():
        finish(db, key, "no_longer_relevant", now)


def apply(db, args, now, *, evidence=None, prior=None, cursor=None):
    """Update just one topic and replace its check atomically. Heartbeat supplies its snapshot."""
    key = args.get("id") or ""
    if cursor is None:
        reply = db.execute("""SELECT seq FROM events WHERE chat='owner'
            AND json_extract(data,'$.role')='user' AND json_extract(data,'$.type')='message'
            AND json_extract(data,'$.room') IS NULL AND json_extract(data,'$.control') IS NULL
            AND json_extract(data,'$.ts') BETWEEN ? AND ? ORDER BY seq DESC LIMIT 1""",
                           ((now-1800)*1000, (now+1)*1000)).fetchone()
        if not reply:
            raise ValueError("Tracking needs a recent private reply")
        cursor = evidence = reply[0]
        prior = snapshot(db, now).get(key)
    if key and (not prior or prior["id"] != key or prior["state"] in CLOSED):
        raise ValueError("Choose an open commitment from list")
    if not key and not evidence:
        raise ValueError("A new commitment needs its owner's words")
    state = args.get("state") or (prior["state"] if prior else "pending")
    if state not in STATES or (state in CLOSED and not prior):
        raise ValueError("Choose a valid state for this commitment")
    refine = bool(prior and prior["fallback"] and args.get("mode") in ("time", "review"))
    if not evidence and (state != prior["state"] or not (prior["ready"] or refine)):
        raise ValueError("Status changes and early reviews require new evidence")
    title = prior["title"] if prior else args.get("title","").strip()
    note = args.get("description") or (prior["note"] if prior else "")
    if not title or len(title)>120 or len(note)>200 or not (title+note).isprintable():
        raise ValueError("Use a short, private commitment and note")
    if not key:
        key = "c-" + uuid.uuid4().hex[:16]
    mode = args.get("mode") or "review"
    at = args.get("at") or ""
    if prior and prior["repeating"] and state not in CLOSED:
        if prior["single_check"]:
            if mode == "phone_use":
                at = at or followups.iso(next_slot(now))
            if mode not in ("time", "both", "phone_use"):
                raise ValueError("Keep one neutral reminder check")
            mode = "time"
            args = dict(args, question=NEUTRAL_CHECK)
        elif mode == "none" and (not evidence or prior["planned"]):
            raise ValueError("Cancel the planned follow-up by id or keep a dated check")
        elif mode == "review" and not at:
            raise ValueError("Use a dated private review")
    # While a plan exists, snapshot suppresses review. If the phone stays locked
    # until it expires, the next heartbeat can reconsider the still-open topic.
    review = 0 if mode in ("phone_use","time","both") else None
    if state not in CLOSED and mode == "review":
        if at:
            dt = datetime.fromisoformat(at)
            review = int((dt if dt.tzinfo else dt.replace(tzinfo=followups.IST)).timestamp())
            if review <= now:
                raise ValueError("Review time must be in the future")
            if prior and overlaps_next(db, key, review):
                raise ValueError("Review before the next reminder")
        elif state not in ("waiting","postponed"):
            review = 0
    db.execute("SAVEPOINT change_commitment")
    try:
        if prior:
            if not db.execute("SELECT 1 FROM commitments WHERE id=? AND version=?",
                              (key,prior["version"])).fetchone():
                raise ValueError("Commitment changed during review")
        elif db.execute("""SELECT 1 FROM commitments WHERE title=? COLLATE NOCASE AND
                (state NOT IN ('completed','no_longer_relevant') OR changed>?)
                UNION ALL SELECT 1 FROM tasks WHERE title=? COLLATE NOCASE""", (title,now-followups.DAY,title)).fetchone():
            raise ValueError("Check existing reminders and commitments before tracking")
        if evidence:
            db.execute("INSERT OR IGNORE INTO followup_seen VALUES(?,?)",(evidence,now))
        if state in CLOSED:
            finish(db, key, state, now)
            return dict(id=key,state=state,status="saved")
        if prior and prior["scheduled"]:
            raise ValueError("Use later, done or cancel for a scheduled reminder")
        db.execute("DELETE FROM followups WHERE commitment=?", (key,))
        db.execute("""INSERT INTO commitments(id,title,state,note,review_at,changed,evidence,version)
            VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET state=excluded.state,note=excluded.note,
            review_at=excluded.review_at,changed=excluded.changed,evidence=excluded.evidence,version=excluded.version""",
            (key,title,state,note,review,now,evidence or prior["evidence"],uuid.uuid4().hex))
        if not prior and mode == "time" and state in ("pending","in_progress","postponed"):
            once = medicine_check(title,note,args.get("question"))
            db.execute("UPDATE commitments SET retry_until=0,one_off=? WHERE id=?", (int(once),key))
            if once:
                args = dict(args,question=NEUTRAL_CHECK)
        result = dict(id=key,state=state,status="saved",review_at=followups.iso(review))
        if mode not in ("review","none"):
            plan = dict(mode=mode,title=args.get("question",""),at=at,question=args.get("second",""),
                        call_number=args.get("call_number"))
            result["follow_up"] = followups.save(db,plan,now,commitment=key,cursor=cursor)
            scheduled = result["follow_up"].get("at")
            if scheduled and overlaps_next(db, key, datetime.fromisoformat(scheduled).timestamp()):
                raise ValueError("Choose a check before the next reminder")
        return result
    except Exception:
        db.execute("ROLLBACK TO change_commitment")
        raise
    finally:
        db.execute("RELEASE change_commitment")


def review(db, updates, topics, replies, now, cursor, can_nudge, candidates, eligible):
    """Apply bounded heartbeat suggestions, each tied to a known topic or fresh owner reply."""
    if not isinstance(updates, list):
        return None
    claimed = set()
    saved = None
    for change in updates[:8]:
        if not isinstance(change, dict):
            continue
        try:
            key, source = change.get("id"), change.get("source")
            prior = topics[key] if key else None
            if prior and (key in claimed or prior["scheduled"] or prior["state"] in CLOSED):
                continue
            if prior and prior["planned"] and not prior["fallback"] and change.get("state") not in CLOSED:
                continue  # A background review cannot replace an agreed plan.
            seq = None
            if source:
                seq, timestamp = replies[source]
                if prior and (seq <= prior["evidence"] or timestamp <= max(
                        int(datetime.fromisoformat(x).timestamp()) for x in
                        (prior["changed"],prior["last_sent"]) if x)):
                    continue
            if not prior and not seq:
                continue
            args = dict(change)
            mode = args.get("mode") or "review"
            if mode not in ("review","none"):
                refine = mode == "time" and prior and prior["fallback"]
                if saved or (not refine and (not can_nudge or (prior and not prior["ready"] and not seq))):
                    continue
                if mode == "now":
                    args.update(mode="time", at=followups.iso(now+1))
                elif mode in ("time","both"):
                    dt = datetime.fromisoformat(args["at"])
                    local = dt.astimezone(followups.IST) if dt.tzinfo else dt.replace(tzinfo=followups.IST)
                    if not 8 <= local.hour < 22:
                        continue
            result = apply(db, args, now, evidence=seq, prior=prior, cursor=cursor)
            claimed.add(result["id"])
            if source:
                candidates.pop(source, None)
                eligible.pop(source, None)
                replies.pop(source, None)
            if "follow_up" in result:
                saved = result["follow_up"]
        except (AttributeError, KeyError, TypeError, ValueError, OverflowError):
            continue
    return saved


NEUTRAL_CHECK = "Is that earlier reminder taken care of?"


def medicine_check(*texts):
    """Prefer a private, neutral, one-off question for recognizable medicine reminders."""
    import re
    return re.search(
        r"\b(?:medications?|medicines?|meds?|pills?|tablets?|doses?|capsules?|insulin|injections?|"
        r"dawa(?:i|yi)?|dava(?:i|yi)?|goli|golya|aushadh\w*)\b|"
        r"दवा|औषध|गोळी|गोळ्य|गोली|गोलिय|डोस|खुराक|टॅब्लेट|टैबलेट|इन्सुलिन|इंसुलिन",
        " ".join(s for s in texts if isinstance(s, str)), re.IGNORECASE,
    ) is not None
