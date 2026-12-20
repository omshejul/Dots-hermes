"""A one-shot request for the heartbeat planner. Only the expiry goes to Android."""
import time
import uuid
from datetime import datetime

if __package__:
    from .followups import DAY, IST, iso
else:
    from followups import DAY, IST, iso


def init(db):
    db.execute("""CREATE TABLE IF NOT EXISTS unlock_wake(
        id INTEGER PRIMARY KEY CHECK(id=1), reason TEXT, expires INTEGER,
        revision TEXT, triggered INTEGER DEFAULT 0)""")


def pending(db, now):
    row = db.execute("SELECT reason,expires FROM unlock_wake WHERE triggered=0 AND expires>?", (now,)).fetchone()
    return dict(reason=row[0], until=iso(row[1])) if row else None


def hint(db):
    row = db.execute("SELECT expires FROM unlock_wake WHERE triggered=0 AND expires>?", (time.time(),)).fetchone()
    return row[0]*1000 if row else 0


def decide(db, request, now):
    """Keep a confirmed wake intact if the scheduled planner was still thinking."""
    if request is None:
        db.execute("DELETE FROM unlock_wake WHERE triggered=0")
        return
    if not isinstance(request, dict):
        return
    reason = request.get("reason")
    if not isinstance(reason, str) or not 0 < len(reason.strip()) <= 180 or not reason.isprintable() or "://" in reason:
        return
    expires = now + 4*3600
    if request.get("until"):
        try:
            dt = datetime.fromisoformat(request["until"])
            expires = int((dt if dt.tzinfo else dt.replace(tzinfo=IST)).timestamp())
        except (ValueError, TypeError, OverflowError):
            return
    if not now+90 < expires <= now+DAY:
        return
    db.execute("""INSERT INTO unlock_wake(id,reason,expires,revision) VALUES(1,?,?,?)
        ON CONFLICT(id) DO UPDATE SET reason=excluded.reason,expires=excluded.expires,
        revision=excluded.revision WHERE triggered=0""", (reason.strip(),expires,uuid.uuid4().hex))


def offer(r, existing=""):
    """An existing timed/phone pair and the heartbeat may share one mobile confirmation."""
    now = int(time.time())
    row = r.db.execute("SELECT revision FROM unlock_wake WHERE triggered=0 AND expires>?", (now,)).fetchone()
    if not row or not 8 <= datetime.fromtimestamp(now, IST).hour < 22 or r.busy():
        return existing
    ticket = existing or "hb-" + uuid.uuid4().hex
    r.unlock_draft = (ticket, row[0], time.monotonic()+8, r.hist.seq)
    return ticket


def confirm(r, ticket):
    draft = getattr(r,"unlock_draft",None)
    if not draft or draft[0] != ticket:
        return False
    r.unlock_draft = None
    now = int(time.time())
    if (time.monotonic() > draft[2] or draft[3] != r.hist.seq or r.busy()
            or not 8 <= datetime.fromtimestamp(now, IST).hour < 22):
        return False
    if not r.db.execute("""UPDATE unlock_wake SET triggered=? WHERE revision=?
                           AND triggered=0 AND expires>?""", (now,draft[1],now)).rowcount:
        return False
    r.a.heartbeat_schedule.changed.set()
    return True


def triggered(db, now):
    db.execute("DELETE FROM unlock_wake WHERE expires<=? OR (triggered>0 AND triggered<=?)", (now,now-180))
    return db.execute("SELECT reason,revision FROM unlock_wake WHERE triggered>0").fetchone()


def take(db, now):
    row = triggered(db, now)
    if row and db.execute("DELETE FROM unlock_wake WHERE revision=?", (row[1],)).rowcount:
        return row[0]
