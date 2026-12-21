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
    db.execute("""CREATE TABLE IF NOT EXISTS commitments(
        id TEXT PRIMARY KEY, title TEXT NOT NULL, state TEXT NOT NULL, note TEXT DEFAULT '',
        review_at INTEGER, changed INTEGER, evidence INTEGER DEFAULT 0, last_sent INTEGER DEFAULT 0,
        checks INTEGER DEFAULT 0, version TEXT NOT NULL)""")
    # Existing ordinary reminders that already fired used to repeat at a fixed hour.
    # Keep the batch for notification actions. Leave unserved requests and alarms alone.
    db.execute("""INSERT OR IGNORE INTO commitments(id,title,state,review_at,changed,last_sent,checks,version)
        SELECT id,title,'pending',0,last,last,max(0,tries-1),lower(hex(randomblob(16))) FROM tasks
        WHERE urgent=0 AND explicit=0 AND batch IS NOT NULL""")
    db.execute("UPDATE tasks SET next=NULL WHERE urgent=0 AND explicit=0 AND batch IS NOT NULL AND next IS NOT NULL")


def snapshot(db, now, *, closed=False):
    rows = db.execute("""SELECT c.id,c.title,c.state,c.note,c.review_at,c.changed,c.evidence,c.last_sent,
        c.checks,c.version,t.next,EXISTS(SELECT 1 FROM followups f WHERE f.commitment=c.id
            AND (f.phone_until>? OR f.due>?))
        FROM commitments c LEFT JOIN tasks t ON t.id=c.id
        WHERE c.state NOT IN ('completed','no_longer_relevant') OR (? AND c.changed>?)
        ORDER BY c.changed DESC""", (now, now-followups.GAP, closed, now-followups.DAY))
    return {key: dict(id=key, title=title, state=state, note=note, changed=followups.iso(changed),
                      last_sent=followups.iso(sent), checks=checks, review_at=followups.iso(review),
                      scheduled=followups.iso(next_at), planned=bool(planned),
                      ready=bool(review is not None and review <= now and not planned and next_at is None
                                 and state not in CLOSED and now-sent >= followups.GAP),
                      version=version, evidence=evidence)
            for key,title,state,note,review,changed,evidence,sent,checks,version,next_at,planned in rows}


def public(row):
    return {k:v for k,v in row.items() if k not in ("version","evidence")}


def finish(db, key, state, now):
    db.execute("DELETE FROM followups WHERE commitment=?", (key,))
    db.execute("""UPDATE commitments SET state=?,changed=?,note='',review_at=NULL,version=?
                  WHERE id=? AND state NOT IN ('completed','no_longer_relevant')""",
               (state, now, uuid.uuid4().hex, key))
    db.execute("DELETE FROM tasks WHERE id=? AND urgent=0", (key,))


def defer(db, key, due, now):
    db.execute("DELETE FROM followups WHERE commitment=?", (key,))
    db.execute("""UPDATE commitments SET state='postponed',review_at=?,changed=?,version=? WHERE id=?""",
               (due, now, uuid.uuid4().hex, key))


def handed_off(db, key, title, now, sent):
    db.execute("""INSERT INTO commitments(id,title,state,review_at,changed,last_sent,version)
        VALUES(?,?,'pending',0,?,?,?) ON CONFLICT(id) DO UPDATE SET title=excluded.title,
        state='pending',review_at=0,changed=excluded.changed,last_sent=excluded.last_sent,
        version=excluded.version""", (key,title,now,now if sent else 0,uuid.uuid4().hex))


def contacted(db, key, now, *, sent=True):
    # A planned pair can still finish. New unsolicited checks need new evidence.
    # On SKIP keep the last change time, so the reply that stopped delivery
    # can still close the topic at the next heartbeat.
    db.execute("""UPDATE commitments SET review_at=NULL,version=?,checks=checks+?,
        last_sent=CASE WHEN ? THEN ? ELSE last_sent END WHERE id=?""",
               (uuid.uuid4().hex, int(sent), sent, now, key))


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
    if not evidence and (state != prior["state"] or not prior["ready"]):
        raise ValueError("Status changes and early reviews require new evidence")
    title = prior["title"] if prior else args.get("title","").strip()
    note = args.get("description") or (prior["note"] if prior else "")
    if not title or len(title)>120 or len(note)>200 or not (title+note).isprintable() or "://" in title+note:
        raise ValueError("Use a short, private commitment and note without links")
    if not key:
        key = "c-" + uuid.uuid4().hex[:16]
    mode = args.get("mode") or "review"
    at = args.get("at") or ""
    # While a plan exists, snapshot suppresses review. If the phone stays locked
    # until it expires, the next heartbeat can reconsider the still-open topic.
    review = 0 if mode in ("phone_use","time","both") else None
    if state not in CLOSED and mode == "review":
        if at:
            dt = datetime.fromisoformat(at)
            review = int((dt if dt.tzinfo else dt.replace(tzinfo=followups.IST)).timestamp())
            if review <= now:
                raise ValueError("Review time must be in the future")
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
        result = dict(id=key,state=state,status="saved",review_at=followups.iso(review))
        if mode not in ("review","none"):
            plan = dict(mode=mode,title=args.get("question",""),at=at,question=args.get("second",""),
                        call_number=args.get("call_number"))
            result["follow_up"] = followups.save(db,plan,now,commitment=key,cursor=cursor)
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
                if not can_nudge or saved or (prior and not prior["ready"] and not seq):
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
