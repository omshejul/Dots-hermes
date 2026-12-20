"""Outside the agent sandbox. Own one-shot approvals and authenticate events from the paired phone."""
import hmac
import json
import re
import sqlite3
import subprocess
import sys
import time
from contextlib import closing
from pathlib import Path

HOME = Path.home()
PRIVATE = HOME / ".local/state/wacli/.menaka"
DAY = 86_400_000


def challenge(digest, proof, validate=False):
    # Never trust a client-supplied push destination, including a newly paired browser.
    from google.oauth2 import service_account
    from google.auth.transport.requests import AuthorizedSession
    creds = service_account.Credentials.from_service_account_file(
        str(PRIVATE / "fcm.json"), scopes=["https://www.googleapis.com/auth/firebase.messaging"])
    message = dict(token=(PRIVATE / "phone").read_text().strip(), android={"ttl": "15s", "priority": "high"},
                   data=dict(kind="message_proof", digest=digest, proof=proof))
    with AuthorizedSession(creds) as session:
        response = session.post(f"https://fcm.googleapis.com/v1/projects/{creds.project_id}/messages:send",
                                json={"message": message, "validate_only": validate}, timeout=8)
        response.raise_for_status()


def command(data):
    channel, to, body, subject = (data[k] for k in ("channel", "recipient", "body", "subject"))
    if (not body.strip() or len(body.encode()) > 6000 or len(subject) > 180 or
            re.search(r"[\x00-\x08\x0b-\x1f\x7f\u202a-\u202e\u2066-\u2069]", body + subject)):
        raise ValueError
    if channel == "whatsapp" and not subject and re.fullmatch(r"\+[1-9][0-9]{6,14}", to):
        # Use an exact WhatsApp JID so the CLI cannot fall back to fuzzy contact matching.
        return [str(HOME / ".local/bin/wacli"), "--json", "--lock-wait", "15s", "send", "text",
                "--to", to[1:] + "@s.whatsapp.net", "--no-preview", "--message=" + body]
    if (channel == "email" and subject.strip() and not re.search(r"[\r\n\t]", subject) and
            len(to) <= 254 and re.fullmatch(r"[a-zA-Z0-9_+.-]+@[a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)+", to)):
        account = (PRIVATE / "account").read_text().strip()
        if account:
            return [str(HOME / ".local/bin/gog"), "--account", account, "--no-input", "--json", "gmail", "send",
                    "--to=" + to, "--subject=" + subject, "--body=" + body]
    raise ValueError


def mac(key, text):
    return hmac.digest(key.encode(), text.encode(), "sha256").hex()


def inspect_pending(db, request, now):
    # The phone supplies only monitor IDs belonging to this paired owner. A stale
    # explicit ID is never grounds to substitute an unrelated approval.
    ids = set(request["monitors"])
    wanted = request.get("replace_id")
    if wanted:
        ids.intersection_update([wanted])
    if not ids:
        return dict(status="closed")
    candidates = []
    placeholders = ",".join("?" for _ in ids)
    for uid, created, raw in db.execute(
            f"SELECT id, created, payload FROM approvals WHERE id IN ({placeholders}) "
            "AND created > ? AND payload IS NOT NULL", (*ids, now-DAY)):
        item = json.loads(raw)
        if not wanted and any(request.get(k) and request[k] != item[k] for k in ("recipient", "place", "delivery")):
            continue
        candidates.append(dict(status="pending", id=uid, version=item.get("nonce", uid),
                               expires=created+DAY, change=item.get("change", ""),
                               **{k:item[k] for k in ("channel", "recipient", "body", "subject", "place", "delivery")}))
    if not candidates:
        return dict(status="closed")
    return candidates[0] if len(candidates) == 1 else dict(status="ambiguous")


def process(db, data, now):
    action, uid = data["action"], data["id"]
    if not re.fullmatch("[a-f0-9-]{36}", uid) or abs(now - data["ts"]) > 90_000:
        return dict(status="rejected")
    if action == "inspect":
        return inspect_pending(db, data, now)
    db.execute("BEGIN IMMEDIATE")
    db.execute("DELETE FROM approvals WHERE created <= ?", (now-DAY,))
    if action in ("approve", "replace"):
        if action == "replace":
            row = db.execute("SELECT payload FROM approvals WHERE id=?", (uid,)).fetchone()
            if not row or not row[0]:
                return dict(status="closed")
            old = json.loads(row[0])
            if not data.get("change") or not data.get("nonce"):
                return dict(status="rejected")
            fields = ("recipient", "body", "delivery", "place")
            if any(old[k] != data[k] for k in fields):
                return dict(status="changed")
            if old.get("change") == data["change"] and old["channel"] == data["channel"]:
                return dict(status="scheduled")
            if (old.get("nonce", uid) != data.get("version") or old["channel"] == data["channel"] or
                    {old["channel"], data["channel"]} != {"sms", "whatsapp"}):
                return dict(status="changed")
        delivery = data["delivery"]
        if delivery not in ("now", "arrive", "leave") or (delivery == "now") != (data["place"] == ""):
            return dict(status="rejected")
        if data["channel"] == "sms":
            if (type(data.get("sim")) is not int or not 0 <= data["sim"] < 2147483647 or
                    not re.fullmatch(r"\+[1-9][0-9]{6,14}", data["recipient"]) or data["subject"] or
                    not data["body"].strip() or len(data["body"].encode()) > 6000):
                return dict(status="rejected")
        else:
            command(data)  # Validate the exact recipient and content before recording consent.
        if action == "replace":
            # Same lock as event/cancel. Preserve original creation, monitor and entry time.
            db.execute("UPDATE approvals SET payload=? WHERE id=?", (json.dumps(data), uid))
            return dict(status="scheduled")
        if db.execute("INSERT OR IGNORE INTO approvals VALUES (?,?,?,NULL)",
                      (uid, now, json.dumps(data))).rowcount != 1:
            return dict(status="closed")
        if delivery != "now":
            return dict(status="scheduled")
    elif action in ("cancel", "event"):
        row = db.execute("SELECT created, payload, entered FROM approvals WHERE id=?", (uid,)).fetchone()
        if not row or row[1] is None:
            return dict(status="closed")
        created, payload, entered = row
        if action == "cancel":
            db.execute("UPDATE approvals SET payload=NULL WHERE id=?", (uid,))
            return dict(status="cancelled")
        event, crossing = data["event"], data["crossing"]
        data = json.loads(payload)
        if crossing < created - 10_000 or not -10_000 <= now - crossing <= 600_000:
            return dict(status="waiting")
        if data["delivery"] == "arrive":
            if event in ("enter", "leave"):
                db.execute("UPDATE approvals SET entered=? WHERE id=?", (crossing if event == "enter" else None, uid))
            if event != "dwell" or entered is None or crossing < entered:
                return dict(status="waiting")
        elif data["delivery"] != "leave" or event != "leave":
            return dict(status="waiting")
    else:
        return dict(status="rejected")
    # A tombstone prevents replay even if the provider times out or the phone reconnects.
    db.execute("UPDATE approvals SET payload=NULL WHERE id=?", (uid,))
    db.commit()
    if data["channel"] == "sms":
        return dict(status="sms", recipient=data["recipient"], body=data["body"], sim=data["sim"])
    return dict(status=submit(command(data)), channel=data["channel"])


def submit(cmd):
    try:
        result = subprocess.run(cmd, stdin=subprocess.DEVNULL, capture_output=True, cwd=HOME, timeout=35)
        if result.returncode == 0:
            response = json.loads(result.stdout)
            if "wacli" in cmd[0] and response.get("success") is True:
                return "submitted"
            if "gog" in cmd[0] and (response.get("messageId") or response.get("id")):
                return "submitted"
    except (ValueError, OSError, AttributeError, subprocess.TimeoutExpired):
        pass
    return "unknown"


def handle(request):
    key = (PRIVATE / "device.key").read_text().strip()
    if not re.fullmatch("[a-f0-9]{64}", key):
        raise ValueError
    now = int(time.time() * 1000)
    with closing(sqlite3.connect(PRIVATE / "approvals.db", isolation_level=None)) as db:
        if request.get("action") == "review":
            # Bootstrap only to the pinned installation. Never return this key over the agent socket.
            digest = request["digest"]
            if not re.fullmatch("[0-9a-f]{64}", digest):
                raise ValueError
            db.execute("CREATE TABLE IF NOT EXISTS bootstrap(ts INTEGER)")
            db.execute("BEGIN IMMEDIATE")
            db.execute("DELETE FROM bootstrap WHERE ts < ?", (now - 60_000,))
            if db.execute("SELECT COUNT(*) FROM bootstrap").fetchone()[0] >= 4:
                raise ValueError
            db.execute("INSERT INTO bootstrap VALUES (?)", (now,))
            db.commit()
            challenge(digest, key)
            return dict(status="review")
        raw = request["payload"]
        if len(raw) > 16000 or not hmac.compare_digest(mac(key, "phone:" + raw), request["proof"]):
            return dict(status="rejected")
        db.execute("CREATE TABLE IF NOT EXISTS approvals(id TEXT PRIMARY KEY, created INTEGER, payload TEXT, entered INTEGER)")
        with db:
            result = process(db, json.loads(raw), now)
        answer = json.dumps(result, ensure_ascii=False)
        return dict(answer=answer, proof=mac(key, "server:" + raw + "\n" + answer))


if __name__ == "__main__":
    try:
        print(json.dumps(handle(json.loads(sys.stdin.buffer.readline(65536))), ensure_ascii=False))
    except Exception:
        # Do not log credentials, proofs, addresses, message contents or CLI arguments.
        print('{"status":"rejected"}')
