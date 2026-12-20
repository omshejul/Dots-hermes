"""One private T3 adviser. Run only from the reader, outside the gateway's PID namespace."""
from contextlib import closing
import fcntl
import json
import os
from pathlib import Path
import re
import sqlite3
import stat
import subprocess
import sys
import time
import uuid

HOME = Path.home()
CONFIG = Path(__file__).with_name("technical-repairs.json")
DB = HOME / ".local/state/wacli/.menaka/technical-repairs.db"
FIELDS = {
    "report": {"code": ("switch_protocol_mismatch", "review_protocol_mismatch")},
    "consult": {
        "component": ("messaging", "phone", "reminders", "maps", "calendar", "tasks", "mail", "drive",
                      "whatsapp", "web", "files", "audio", "gateway", "mcp", "t3", "other"),
        "operation": ("connect", "read", "search", "write", "sync", "schedule", "verify", "parse", "run", "other"),
        "symptom": ("timeout", "unavailable", "denied", "not_found", "invalid_input",
                    "protocol_mismatch", "stale", "unexpected_result", "crash", "other"),
    },
    "status": {},
    "follow_up": {"outcome": ("resolved", "still_failing", "unsafe", "inconclusive", "verified_defect")},
}
RULES = """Before work and before substantial additional work run ~/.codex/bin/automation-usage-allowed --quiet.
If unavailable or nonzero, silently skip. No retries, alerts, credits or resets.
Private Menaka troubleshooting only. Give safe, reversible advice first. On follow-up suggest another
approach if needed. For a report, match its event id, time and code to the current private record
in ~/.hermes/messaging-diagnostics. Ignore stale or unmatched reports.
Only for verified_defect or a matched protocol report, reproduce independently with synthetic data.
If confirmed, fix, test and deploy within the standing Menaka release permissions using a fresh clean
checkout verified against fetched origin/main. Verify the result. This grants no authorization
to act on a user's behalf, access personal content, contact anyone, approve or repeat a send.
Give only short plain technical advice or verified findings. No commands, secrets or personal details.
"""


def valid(request):
    if not isinstance(request, dict) or not all(isinstance(v, str) for v in request.values()):
        return False
    fields = FIELDS.get(request.get("action"))
    if fields is None:
        return False
    expected = {"action", *fields}
    if request["action"] in ("status", "follow_up"):
        expected.add("id")
        if not re.fullmatch("[0-9a-f]{32}", request.get("id", "")):
            return False
    return request.keys() == expected and all(request[k] in options for k, options in fields.items())


def t3(*args, body=b""):
    result = subprocess.run([HOME / ".local/bin/t3", "thread", *args, "--json"], cwd=HOME,
                            input=body, capture_output=True, timeout=4, check=True)
    return json.loads(result.stdout)


def ready(thread):
    data = t3("show", thread, "--messages", "8")
    info = data["thread"]
    if (info["threadId"] != thread or info["runtimeMode"] != "full-access" or info["archived"] is not False
            or info["settled"] is not False or info.get("readOnly")):
        raise ValueError
    if (info["status"] not in ("idle", "completed") or type(info["pendingRequestCount"]) is not int
            or info["pendingRequestCount"] != 0 or info.get("activeRunId") or info.get("waitingForInput")
            or info.get("pendingQuestionRequestIds") or info.get("pendingBackgroundTasks")):
        return None
    if not isinstance(data["messages"], list):
        raise ValueError
    return data["messages"]


def answer(db, thread, row):
    uid, run, advice = row
    if advice:
        return dict(status="answered", id=uid, advice=advice)
    messages = ready(thread)
    if messages is not None:
        # An ambiguous send can lose its receipt. Recover only from this exact request in the same run.
        marker = "MENAKA-" + uid + "\n"
        runs = {run} if run else {m["runId"] for m in messages if m.get("role") == "user"
                                  and m.get("sourceThreadId", thread) == thread and marker in (m.get("text") or "")}
        for m in reversed(messages):
            text = m.get("text") or ""
            if (m.get("role") == "assistant" and m.get("runId") and m["runId"] in runs
                    and m.get("sourceThreadId", thread) == thread and text.startswith(marker)
                    and not m.get("textTruncated")):
                advice = text[len(marker):].strip()
                if 0 < len(advice) <= 1000:
                    db.execute("UPDATE requests SET advice=? WHERE id=?", (advice, uid))
                    return dict(status="answered", id=uid, advice=advice)
    return dict(status="pending", id=uid)


def process(db, thread, request):
    db.execute("""CREATE TABLE IF NOT EXISTS requests(
        id TEXT PRIMARY KEY, thread TEXT, created INTEGER, body TEXT, parent TEXT, run TEXT, advice TEXT)""")
    now = int(time.time())
    db.execute("DELETE FROM requests WHERE created < ?", (now - 86400,))
    action = request["action"]
    parent = request.get("id")
    if parent:
        row = db.execute("SELECT id,run,advice FROM requests WHERE id=? AND thread=?", (parent, thread)).fetchone()
        if not row:
            return dict(status="invalid")
        if action == "status":
            return answer(db, thread, row)
        if not row[2]:
            return dict(status="pending", id=parent)

    body = json.dumps(request, sort_keys=True)
    previous = db.execute("""SELECT id,run,advice,body FROM requests
        WHERE thread=? AND (parent=? OR (body=? AND created>?))""", (thread, parent, body, now - 3600)).fetchone()
    if previous:
        if previous[3] != body:
            return dict(status="invalid")
        return answer(db, thread, previous[:3])

    try:
        subprocess.run([HOME / ".codex/bin/automation-usage-allowed", "--quiet"], cwd=HOME,
                       stdin=subprocess.DEVNULL, capture_output=True, check=True, timeout=4)
    except (OSError, subprocess.SubprocessError):
        return dict(status="skipped")
    if ready(thread) is None:
        return dict(status="busy")

    evidence = ""
    if action == "report":
        path = HOME / ".hermes/messaging-diagnostics" / (request["code"] + ".json")
        with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as source:
            if not stat.S_ISREG(os.fstat(source.fileno()).st_mode):
                return dict(status="invalid")
            event = json.loads(source.read(512))
        if (event.get("code") != request["code"] or type(event.get("timestamp")) is not int
                or not 0 <= now - event["timestamp"] < 3600
                or not re.fullmatch("[0-9a-f]{32}", event.get("event_id", ""))):
            return dict(status="invalid")
        evidence = f'Local event {event["event_id"]} at Unix time {event["timestamp"]}.\n'
    # Autocommit the reservation before dispatch, including when the CLI receipt gets lost.
    uid = uuid.uuid4().hex
    db.execute("INSERT INTO requests VALUES(?,?,?,?,?,NULL,NULL)", (uid, thread, now, body, parent))
    prompt = (RULES + evidence + "Start your final reply with this exact line, followed by up to 1000 characters of advice:\n"
              + "MENAKA-" + uid + "\n\n" + body)
    pending = dict(status="pending", id=uid)
    try:
        receipt = t3("send", thread, "-", body=prompt.encode())
        if receipt.get("threadId") != thread or receipt.get("delivery") == "answered":
            return pending
        run = receipt.get("runId")
        if not isinstance(run, str) or not run:
            return pending
        db.execute("UPDATE requests SET run=? WHERE id=?", (run, uid))
        if action != "report":
            for delay in (2, 3):
                time.sleep(delay)
                reply = answer(db, thread, (uid, run, None))
                if reply["status"] == "answered":
                    return reply
    except (OSError, ValueError, KeyError, TypeError, AttributeError, subprocess.SubprocessError):
        pass
    return pending


def handle(request):
    if not valid(request):
        return dict(status="invalid")
    with os.fdopen(os.open(CONFIG, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as pin:
        info = os.fstat(pin.fileno())
        if (not stat.S_ISREG(info.st_mode) or stat.S_IMODE(info.st_mode) != 0o600
                or info.st_uid != os.geteuid() or info.st_size > 4096):
            raise ValueError
        settings = json.loads(pin.read(4096))
        thread = settings["thread_id"]
        if set(settings) != {"thread_id"} or not re.fullmatch(r"[a-zA-Z0-9_](?:[a-zA-Z0-9_.:-]|%[0-9a-fA-F]{2})*", thread):
            raise ValueError
        # Serialize all socket workers without queueing sends behind another consultation.
        try:
            fcntl.flock(pin, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return dict(status="busy")
        DB.parent.mkdir(mode=0o700, exist_ok=True)
        with closing(sqlite3.connect(DB, timeout=0, isolation_level=None)) as db:
            return process(db, thread, request)


if __name__ == "__main__":
    os.umask(0o077)
    try:
        print(json.dumps(handle(json.loads(sys.stdin.buffer.readline(4096))), ensure_ascii=False))
    except Exception:
        # Never relay CLI diagnostics, unrelated thread content or configuration.
        print('{"status":"unavailable"}')
