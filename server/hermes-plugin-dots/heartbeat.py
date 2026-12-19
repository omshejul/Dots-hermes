"""Menaka-only check. No writes to Google, WhatsApp or T3."""
import asyncio
from contextlib import closing
from functools import lru_cache
import hashlib
import json
import logging
import re
from email.utils import parseaddr
import sqlite3
import subprocess
import time
import uuid
from datetime import datetime, timedelta
from pathlib import Path

if __name__ == "__main__":
    from reminders import IST, midnight
else:
    from .reminders import IST, midnight

log = logging.getLogger(__name__)
BIN = Path.home() / ".local/bin"
GUARD = Path.home() / ".codex/bin/automation-usage-allowed"


def allowed():
    try:
        return subprocess.run([GUARD, "--quiet"], timeout=20, capture_output=True).returncode == 0
    except (OSError, subprocess.TimeoutExpired):
        return False


def read(tool, *args, timeout=40):
    output = subprocess.run([BIN / tool, *args], timeout=timeout, capture_output=True, check=True)
    return json.loads(output.stdout)


def key(*values):
    return hashlib.sha256(json.dumps(values).encode()).hexdigest()


def label(text):
    text = " ".join(text.split())
    return text[:70] if text and "://" not in text and "@" not in text else ""


def google(home, *args):
    import tomllib
    conf = tomllib.loads((home / "codex/config.toml").read_text())
    account = conf["mcp_servers"]["menaka_personal"]["env"]["MENAKA_GOOGLE_ACCOUNT"]
    return read("gog", "--account", account, "--json", "--no-input", "--readonly", *args)


@lru_cache(maxsize=1)
def outlook(home, today):
    """Read the longer horizon once per IST day. Keep only the next instance per series."""
    start = datetime.combine(today, datetime.min.time(), tzinfo=IST)
    rows = google(home, "calendar", "events", "primary", "--from=" + start.isoformat(),
                  "--to=" + (start + timedelta(days=91)).isoformat(), "--all-pages")["events"] or []
    upcoming = {}
    for row in rows:
        if row.get("status") != "confirmed" or any(
            a.get("self") and a.get("responseStatus") == "declined" for a in row.get("attendees", [])
        ):
            continue
        when = row.get("start", {})
        date = when.get("date")
        if when.get("dateTime"):
            date = datetime.fromisoformat(when["dateTime"]).astimezone(IST).date().isoformat()
        if not date or date <= today.isoformat():
            continue
        ident = row.get("recurringEventId") or row["id"]
        if ident not in upcoming or date < upcoming[ident][0]:
            upcoming[ident] = (date, label(row.get("summary") or "") or "Event")
    return sorted((date, title, key(ident,date)) for ident,(date,title) in upcoming.items())


def calendar(home, now):
    end = now + timedelta(hours=5)
    rows = google(home, "calendar", "events", "primary", "--from=" + now.isoformat(),
                  "--to=" + end.isoformat(), "--all-pages")["events"] or []
    items = []
    for row in rows:
        start = row["start"].get("dateTime")
        if not start or row.get("status") != "confirmed" or row.get("transparency") == "transparent":
            continue
        if any(a.get("self") and a.get("responseStatus") == "declined" for a in row.get("attendees", [])):
            continue
        at = datetime.fromisoformat(start).astimezone(IST)
        if now < at <= end:
            title = label(row.get("summary") or "") or "Your event"
            items.append((at.timestamp(), key("event", row["id"], start),
                          f"{title} starts at {at.strftime('%-I:%M %p').lower()}."))
    return sorted(items)



class TaskSnapshot(list):
    """Keep the existing overdue list and reuse the same Google read for planning."""


async def plan(r, results, recent, now, seen=()):
    import yaml
    from .reminder_voice import isolated_reply
    from .reminders import stamp
    db = r.db
    candidates = {}
    active = {}
    snapshot = results.get("tasks")
    if isinstance(snapshot, TaskSnapshot):
        for row in snapshot.rows:
            if row.get("status") != "needsAction" or row.get("deleted") or not row.get("id"):
                continue
            source = "task:" + key(row["id"], row.get("due"), row.get("title"), row.get("notes"))
            active[source] = [row.get("title","")[:120], (row.get("due") or "")[:10], (row.get("notes") or "")[:300]]
        for source, task in db.execute("SELECT source,task FROM planned WHERE source LIKE 'task:%'").fetchall():
            if source not in active and task:
                db.execute("DELETE FROM tasks WHERE id=? AND urgent=0", (task,))
                db.execute("DELETE FROM planned WHERE source=?", (source,))
    for name in ("whatsapp", "gmail", "delegated"):
        for flag, ident, text in results.get(name, [])[:8]:
            if ident in seen or (name != "delegated" and flag):
                continue
            candidates[name+":"+ident] = text[:300]
    for m in recent:
        if m.get("role") == "user" and m.get("text") and now-86400 < m.get("ts",0)/1000:
            candidates["chat:"+key(m.get("id"))] = m["text"][:500]
    today = datetime.fromtimestamp(now, IST).date()
    candidates.update((k,v) for k,v in active.items() if not v[1] or v[1] >= today.isoformat())
    known = dict(db.execute("SELECT source,task FROM planned"))
    remaining = 3 - db.execute("SELECT count(*) FROM planned WHERE sent>=?", (int(midnight(now).timestamp()),)).fetchone()[0]
    candidates = dict(list((k,v) for k,v in candidates.items() if k not in known)[:60])
    # Reserve space across the horizon so a busy week cannot crowd out later months.
    future = results.get("outlook", [])
    for low, high in ((1,7),(8,30),(31,90)):
        window = [(date,title,ident) for date,title,ident in future
                  if low <= (datetime.fromisoformat(date).date()-today).days <= high]
        for date,title,ident in window[:24]:
            if "event:"+ident not in known:
                candidates["event:"+ident] = [title,date]
    existing = list(db.execute("SELECT title,due FROM tasks ORDER BY due"))
    schedule = getattr(r.a, "heartbeat_schedule", None)
    remaining = max(0, min(remaining, 2))
    prompt = Path(__file__).with_name("HEARTBEAT.md").read_text()
    payload = json.dumps(dict(now=datetime.fromtimestamp(now, IST).isoformat(), sources=candidates,
                              existing=existing[:80], reminder_limit=remaining,
                              recent_chat=[m.get("text","")[:240] for m in recent if m.get("role")=="user"
                                           and now-7200 < m.get("ts",0)/1000],
                              calendar=results.get("calendar", [])), ensure_ascii=False)
    seq = r.hist.seq
    model = yaml.safe_load((r.home / "config.yaml").read_text())["model"]["default"]
    raw = await asyncio.to_thread(isolated_reply, prompt, payload, model, r.home / "codex/auth.json", max_chars=1024)
    items = json.loads(raw)
    if r.busy() or r.hist.seq != seq:
        return
    if isinstance(items, dict):
        if schedule:
            schedule.decide(items.get("next_minutes"))
        items = items.get("reminders")
    if not isinstance(items, list):
        return
    for item in items[:remaining]:
        try:
            source, title, due = item["source"], item["title"].strip(), stamp(item["at"])
            if source not in candidates or not 0 < len(title) <= 120 or not now+120 <= due <= now+604800:
                continue
            if source.startswith(("task:", "event:")) and candidates[source][1] and datetime.fromtimestamp(due, IST).date().isoformat() > candidates[source][1]:
                continue
        except (TypeError, KeyError, ValueError, AttributeError):
            continue
        if db.execute("SELECT 1 FROM tasks WHERE title=? COLLATE NOCASE", (title,)).fetchone():
            continue
        ident = uuid.uuid4().hex[:16]
        db.execute("SAVEPOINT plan_reminder")
        try:
            if not db.execute("INSERT OR IGNORE INTO planned VALUES (?,?,?)", (source, ident, now)).rowcount:
                continue
            db.execute("INSERT INTO tasks(id,title,due,priority,explicit,next) VALUES(?,?,?,1,1,?)", (ident,title,due,due))
            if ":" in source and source.split(":")[0] in ("whatsapp","gmail","delegated"):
                db.execute("INSERT OR IGNORE INTO heartbeat_seen VALUES (?,?)", (source.split(":",1)[1], now))
        except Exception:
            db.execute("ROLLBACK TO plan_reminder")
            raise
        finally:
            db.execute("RELEASE plan_reminder")
        r.wake.set()


def tasks(home, now):
    rows = google(home, "tasks", "list", "@default", "--all")["tasks"] or []
    result = []
    for row in rows:
        due = (row.get("due") or "")[:10]
        title = label(row.get("title", "").lstrip("🔵🟢❓ "))
        if title and row.get("status") == "needsAction" and due and due < now.date().isoformat():
            result.append((due, key("task", row["id"], due), f"Still need to do this? {title}"))
    snapshot = TaskSnapshot(sorted(result, reverse=True))
    snapshot.rows = rows
    return snapshot


def delegated(home, now):
    items = []
    for file in sorted((home / "heartbeat-threads").glob("*"), key=lambda f: -f.stat().st_mtime):
        if not file.is_file() or not re.fullmatch(r"[0-9a-fA-F-]{36}", file.name):
            continue
        try:
            thread_id = str(uuid.UUID(file.name))
        except ValueError:
            continue
        sent = file.stat().st_mtime
        if now.timestamp() - sent > 7 * 86400:
            file.unlink(missing_ok=True)
            continue
        thread = read("t3", "thread", "show", thread_id, "--messages", "1", "--json")["thread"]
        updated = thread.get("updatedAt")
        if isinstance(updated, str) and datetime.fromisoformat(updated).timestamp() < sent - 5:
            continue
        if thread.get("waitingForInput"):
            status = "needs your input"
        elif thread.get("status") in ("failed", "error", "interrupted"):
            status = "stopped before finishing"
        elif thread.get("status") == "completed":
            status = "has a result ready"
        else:
            continue
        title = label(thread.get("title") or "") or "Your project"
        items.append((status, key("t3", file.name, sent, status), f"{title} {status} in T3."))
    return items


def review(rows, answer):
    reasons = {"reply": "may need a reply", "deadline": "has a deadline",
               "change": "mentions a change of plans", "safety": "needs urgent attention",
               None: "needs your attention"}
    items = {}
    if answer == "SKIP":
        return []
    if not re.fullmatch(r"!?[0-9]{1,3}(?::[a-z]+)?(?:, *!?[0-9]{1,3}(?::[a-z]+)?){0,2}", answer):
        raise ValueError("Invalid selection")
    for part in answer.split(",")[:3]:
        match = re.fullmatch(r"(!?)([0-9]{1,3})(?::(reply|deadline|change|safety))?", part.strip())
        if not match or int(match[2]) >= len(rows):
            raise ValueError("Invalid selection")
        source, ident, sender = rows[int(match[2])]
        name = label(sender)
        who = f" from {name}" if name and len(name) <= 36 and all(
            c.isalpha() or c in " .'-" for c in name) else ""
        items[ident] = (source.lower(), bool(match[1]), ident, f"{source}{who} {reasons[match[3]]}.")
    return list(items.values())


def gmail(home, now, since, seen):
    query = f"in:inbox after:{since} -from:me -category:promotions -category:social"
    data = google(home, "gmail", "messages", "search", query, "--max=50",
                  "--include-body", "--sanitize-content")
    rows = []
    for m in data["messages"] or []:
        ident = key("gmail", m["id"])
        if ident in seen:
            continue
        sender = parseaddr(m.get("from") or "")[0]
        rows.append((ident, sender, [m.get("date"), sender[:70], (m.get("subject") or "")[:150],
                                    (m.get("body") or "")[:600]]))
    return rows


def whatsapp(home, now, since=None, seen=()):
    subprocess.run([BIN / "wacli", "--json", "sync", "--once", "--idle-exit", "10s",
                    "--presence-mode", "quiet", "--download-media=false"],
                   capture_output=True, check=True, timeout=90)
    args = ["--read-only", "--json", "messages", "list", "--after",
            (datetime.fromtimestamp(since, IST) if since else now - timedelta(minutes=40)).isoformat(), "--limit", "100"]
    messages = []
    cursor = []
    for _ in range(3):
        data = read("wacli", *args, *cursor)["data"]
        messages.extend(data["messages"] or [])
        if not data["page"]["has_more"]:
            break
        cursor = ["--cursor", data["page"]["next_cursor"]]
    answered = set()
    candidates = []
    for m in messages:
        chat = m["ChatJID"]
        if m["FromMe"]:
            answered.add(chat)
        elif (chat not in answered and (chat.endswith(("@s.whatsapp.net", "@lid"))
              or (since and chat.endswith("@g.us")))
              and not m.get("Revoked") and not m.get("DeletedForMe") and not m.get("IsForwarded")
              and m.get("Text") and not m.get("ReactionToID")):
            ident = key("wa", chat, m["MsgID"])
            if ident not in seen:
                candidates.append((ident, m.get("ChatName") or m.get("SenderName") or "",
                                   [m["Timestamp"], "group" if chat.endswith("@g.us") else "direct",
                                    m["Text"][:320]]))
    return candidates[:60]


def handoff(home):
    db = sqlite3.connect(home / "inbox.sqlite", timeout=5)
    db.executescript("""
        CREATE TABLE IF NOT EXISTS checks(source TEXT PRIMARY KEY, checked INTEGER);
        CREATE TABLE IF NOT EXISTS alerts(source TEXT, urgent INTEGER, id TEXT PRIMARY KEY, body TEXT, created INTEGER);
        CREATE TABLE IF NOT EXISTS batch(token TEXT PRIMARY KEY, created INTEGER, sources TEXT, metadata TEXT);
    """)
    return db


def prepare(home, db, now):
    stamp = int(now.timestamp())
    checked = dict(db.execute("SELECT * FROM checks"))
    sources, metadata, messages = [], [], []
    for source, fetch in (("WhatsApp", whatsapp), ("Email", gmail)):
        since = max(stamp - 86400, checked.get(source, stamp - 7200) - 180)
        try:
            rows = fetch(home, now, since, set())
        except Exception as exc:
            log.warning("%s unavailable (%s)", source, type(exc).__name__)
            continue
        sources.append(source)
        for ident, sender, content in rows:
            metadata.append([source, ident, sender[:70]])
            messages.append([len(messages), source, sender[:70], content])
    if not sources:
        raise RuntimeError("No inbox available")
    token = uuid.uuid4().hex
    with db:
        db.execute("DELETE FROM batch WHERE created < ?", (stamp - 1800,))
        db.execute("INSERT INTO batch VALUES (?,?,?,?)",
                   (token, stamp, json.dumps(sources), json.dumps(metadata)))
    return dict(token=token, now=now.isoformat(), sources=sources, messages=messages)


def publish(db, token, answer, stamp):
    urgent_added = False
    with db:
        row = db.execute("SELECT created,sources,metadata FROM batch WHERE token=?", (token,)).fetchone()
        if not row or stamp - row[0] > 1800:
            raise ValueError("Unknown or expired batch")
        alerts = review(json.loads(row[2]), answer)
        db.execute("DELETE FROM alerts WHERE created < ?", (stamp - 86400,))
        for source, urgent, ident, body in alerts:
            inserted = db.execute("INSERT OR IGNORE INTO alerts VALUES (?,?,?,?,?)",
                       ("gmail" if source == "email" else source, urgent, ident, body, stamp))
            urgent_added |= bool(urgent and inserted.rowcount)
        for source in json.loads(row[1]):
            db.execute("INSERT OR REPLACE INTO checks VALUES (?,?)", (source, row[0]))
        db.execute("DELETE FROM batch WHERE token=?", (token,))
    return urgent_added


INBOX_THREAD = "thread:project:mcp%3A3e51e4ab-8f8c-436a-b319-323e0908dadb:e3505780-6a6c-4085-88e5-223b79c0b476"


@lru_cache(maxsize=1)
def inbox_details(home, run_id):
    # Only refresh on a new completed review. Retain deferred alerts through quiet hours.
    with closing(handoff(home)) as db:
        return db.execute("SELECT * FROM alerts ORDER BY created DESC").fetchall()


def check_inbox_thread(home, now):
    data = read("t3", "thread", "show", INBOX_THREAD, "--messages", "1", "--json")
    thread = data["thread"]
    run = thread.get("latestRunId")
    if thread.get("status") != "completed" or not run or not any(
        m.get("role") == "assistant" and m.get("runId") == run for m in data["messages"]
    ):
        return {}
    results = {"whatsapp": [], "gmail": []}
    for src, urgent, ident, text, created in inbox_details(home, run):
        if now.timestamp() - created < (3600 if urgent else 86400):
            results[src].append((bool(urgent), ident, text))
    return results


def collect(home, now):
    results = {}
    for source in (calendar, tasks, delegated):
        try:
            results[source.__name__] = source(home, now)
        except Exception as exc:
            log.warning("Heartbeat %s unavailable (%s)", source.__name__, type(exc).__name__)
    try:
        results.update(check_inbox_thread(home, now))
    except Exception as exc:
        log.warning("Inbox thread unavailable (%s)", type(exc).__name__)
    if "calendar" in results:
        try:
            results["outlook"] = outlook(home, now.date())
        except Exception as exc:
            log.warning("Calendar outlook unavailable (%s)", type(exc).__name__)
    return results


def choose(results, now, seen, casual):
    options = []
    for source in ("calendar", "whatsapp", "gmail", "delegated", "tasks"):
        for flag, ident, body in results.get(source, []):
            if ident in seen:
                continue
            urgent = ((source == "calendar" and 0 < flag - now.timestamp() <= 1800)
                      or (source in ("whatsapp", "gmail") and flag))
            if source == "calendar" and not urgent:
                continue
            if urgent:
                return ident, body, True
            if casual and 8 <= now.hour < 22:
                options.append((ident, body, False))
    return options[0] if options else None


async def tick(r):
    if not await asyncio.to_thread(allowed):
        return
    if r.busy():
        r.a.heartbeat_schedule.decide(10)
        return
    seq = r.hist.seq
    now = int(time.time())
    db = r.db
    db.execute("CREATE TABLE IF NOT EXISTS heartbeat_seen(id TEXT PRIMARY KEY, sent INTEGER)")
    db.execute("DELETE FROM heartbeat_seen WHERE sent < ?", (now - 14 * 86400,))
    seen = {row[0] for row in db.execute("SELECT id FROM heartbeat_seen")}
    results = await asyncio.to_thread(collect, r.home, datetime.fromtimestamp(now, IST))
    log.info("Menaka heartbeat checked %s", ",".join(results))
    if r.busy() or seq != r.hist.seq:
        if hasattr(r.a, "heartbeat_schedule"):
            r.a.heartbeat_schedule.decide(10)
        return
    now = int(time.time())
    if hasattr(r.a, "heartbeat_schedule"):
        r.a.heartbeat_schedule.observe(results, now)
    recent = r.hist.page("owner", None, 6)[0]
    # Time-sensitive alerts should not wait on inference or a quiet chat.
    urgent_item = choose(results, datetime.fromtimestamp(now, IST), seen, False)
    if not urgent_item and hasattr(r, "wake"):
        try:
            await plan(r, results, recent, now, seen)
        except Exception as exc:
            log.warning("Reminder planning unavailable (%s)", type(exc).__name__)
            if hasattr(r.a, "heartbeat_schedule"):
                r.a.heartbeat_schedule.decide(10)
        seen.update(row[0] for row in db.execute("SELECT id FROM heartbeat_seen"))
        if r.busy() or seq != r.hist.seq:
            if hasattr(r.a, "heartbeat_schedule"):
                r.a.heartbeat_schedule.decide(10)
            return
    if not urgent_item and any(now - m.get("ts", 0)/1000 < 180 for m in recent if m.get("type") == "message"):
        return
    count, last = db.execute("SELECT sum(sent>=?),max(sent) FROM nudges WHERE casual=1",
                             (int(midnight(now).timestamp()),)).fetchone()
    casual = (count or 0) < 3 and now - (last or 0) >= 7200
    item = urgent_item or choose(results, datetime.fromtimestamp(now, IST), seen, casual)
    selected = [item] if item else []
    if item:
        ident, body, urgent = item
        inbox = [row for src in ("whatsapp", "gmail") for row in results.get(src, [])]
        if any(row[1] == ident for row in inbox):
            selected = [(k, text, flag) for flag, k, text in inbox if k not in seen and flag == urgent][:3]
            body = "\n".join(dict.fromkeys(text for _, text, _ in selected))
    if not item:
        return
    # Claim before push. A failed transport must not duplicate a persisted chat message.
    with db:
        if not db.execute("INSERT OR IGNORE INTO heartbeat_seen VALUES (?,?)", (ident, now)).rowcount:
            return
        db.executemany("INSERT OR IGNORE INTO heartbeat_seen VALUES (?,?)",
                       [(k, now) for k, _, _ in selected[1:]])
        db.execute("INSERT INTO nudges VALUES (?,?,?)", (ident, now, int(not urgent)))
    await r.a.send("owner", body)


class HeartbeatSchedule:
    """One model decision per check. Time-sensitive signals may shorten it."""
    def __init__(self, db):
        self.db = db
        self.changed = asyncio.Event()
        self.minutes = None
        self.last = 0
        db.execute("CREATE TABLE IF NOT EXISTS heartbeat_clock (id INTEGER PRIMARY KEY, checked INTEGER, minutes INTEGER)")
        row = db.execute("SELECT checked,minutes FROM heartbeat_clock WHERE id=1").fetchone()
        if row:
            self.last, self.minutes = row
        db.execute("CREATE TABLE IF NOT EXISTS heartbeat_signals (source TEXT, ident TEXT, expires INTEGER, PRIMARY KEY(source,ident))")

    def observe(self, results, now):
        self.db.execute("DELETE FROM heartbeat_signals WHERE expires < ?", (now - 86400,))
        for source in ("calendar", "whatsapp", "gmail", "delegated"):
            if source not in results:  # A failed read should not clear a valid signal.
                continue
            live = set()
            for flag, ident, _ in results[source]:
                if source == "calendar" and 0 < flag - now <= 18000:
                    end = int(flag)
                elif source in ("whatsapp","gmail") and flag:
                    end = now + 1200
                elif source == "delegated" and flag == "needs your input":
                    end = now + 1800
                else:
                    continue
                live.add(ident)
                self.db.execute("INSERT OR IGNORE INTO heartbeat_signals VALUES (?,?,?)", (source, ident, end))
            for (ident,) in self.db.execute("SELECT ident FROM heartbeat_signals WHERE source=? AND expires>?", (source, now)).fetchall():
                if ident not in live:
                    self.db.execute("UPDATE heartbeat_signals SET expires=? WHERE source=? AND ident=?", (now, source, ident))

    def context(self, situation):
        now = int(time.time())
        if situation == "urgent_inbox":
            self.db.execute("INSERT OR REPLACE INTO heartbeat_signals VALUES ('inbox','review',?)", (now+1200,))
        elif situation == "resolved":
            self.db.execute("DELETE FROM heartbeat_signals WHERE source='chat'")
        elif situation in ("imminent_deadline", "awaiting_reply"):
            end = now + (1200 if situation == "imminent_deadline" else 1800)
            self.db.execute("DELETE FROM heartbeat_signals WHERE source='chat' AND expires<=?", (now,))
            self.db.execute("INSERT OR IGNORE INTO heartbeat_signals VALUES ('chat',?,?)", (situation, end))
        else:
            return {"error": "Unknown situation"}
        self.changed.set()
        return {"status": "assessed", "interval_minutes": self.interval(now)}

    def decide(self, minutes):
        if type(minutes) is int and minutes in (5, 10, 30, 60, 120, 240):
            self.minutes = minutes

    def interval(self, now):
        hour = datetime.fromtimestamp(now, IST).hour
        night = hour >= 23 or hour < 7
        cadence = self.minutes or (240 if night else 60)
        if not night:
            cadence = min(cadence, 120)
        for source, ident, end in self.db.execute("SELECT source,ident,expires FROM heartbeat_signals WHERE expires>?", (now,)):
            if source == "calendar" and end - now > 2700:
                continue
            urgent = (source in ("whatsapp", "gmail", "inbox") or (source == "chat" and ident == "imminent_deadline")
                      or (source == "calendar" and end - now <= 900))
            cadence = min(cadence, 5 if urgent else 10)
        return cadence

    def due(self, now):
        local = datetime.fromtimestamp(now, IST)
        morning = local.replace(hour=7, minute=0, second=0, microsecond=0)
        if local >= morning:
            morning += timedelta(days=1)
        due = min(self.last + self.interval(now)*60, morning.timestamp())
        for (start,) in self.db.execute("SELECT expires FROM heartbeat_signals WHERE source='calendar' AND expires>?", (now,)):
            if start - now > 2700:
                due = min(due, start - 2700)
            elif start - now > 1800:
                due = min(due, start - 1800)
        return due

    def record(self, now):
        self.last = now
        self.db.execute("INSERT OR REPLACE INTO heartbeat_clock VALUES (1,?,?)", (now, self.minutes))
        log.info("Next Menaka check by %s IST", datetime.fromtimestamp(self.due(now), IST).strftime("%H:%M"))


async def heartbeat(reminders):
    schedule = reminders.a.heartbeat_schedule
    while True:
        try:
            schedule.changed.clear()
            delay = schedule.due(time.time()) - time.time()
            if delay > 0:
                try:
                    await asyncio.wait_for(schedule.changed.wait(), delay)
                    continue
                except asyncio.TimeoutError:
                    pass
            schedule.minutes = None
            try:
                await tick(reminders)
            except Exception as exc:
                log.warning("Heartbeat paused until next tick (%s)", type(exc).__name__)
                schedule.decide(10)
            schedule.record(int(time.time()))
        except Exception:
            log.exception("Heartbeat schedule unavailable, retrying in one minute")
            await asyncio.sleep(60)


if __name__ == "__main__":
    import sys
    import os
    os.umask(0o077)
    if not allowed():
        sys.exit(0)
    home = Path.home() / ".hermes"
    db = handoff(home)
    if sys.argv[1:] == ["prepare"]:
        print(json.dumps(prepare(home, db, datetime.now(IST)), ensure_ascii=False))
    elif len(sys.argv) == 4 and sys.argv[1] == "publish":
        if publish(db, sys.argv[2], sys.argv[3], int(time.time())):
            # Reuse the private gateway socket. Allow the T3 reviewer time to finish.
            import socket
            try:
                with socket.socket(socket.AF_UNIX) as client:
                    client.settimeout(3)
                    client.connect(str(home / "menaka-places.sock"))
                    client.sendall(b'{"tool":"heartbeat","situation":"urgent_inbox"}\n')
                    client.recv(1024)
            except OSError:
                log.warning("Gateway unavailable for early inbox check")
        print("Published")
    else:
        sys.exit("Expected prepare or publish TOKEN SELECTION")
