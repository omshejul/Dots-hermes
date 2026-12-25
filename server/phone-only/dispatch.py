"""Own one-shot approvals and authenticate events from the paired phone."""
import hashlib
import hmac
import json
import re
import sqlite3
import subprocess
import sys
import time
from contextlib import closing
from pathlib import Path
from tempfile import TemporaryDirectory

HOME = Path.home()
PRIVATE = HOME / ".local/state/wacli/.menaka"
FILES = HOME / ".hermes/platforms/dots/files"
EMAIL = r"[a-zA-Z0-9_+.-]+@[a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)+"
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


def attachment(file, folder):
    """Copy the exact file she approved, under its real name, so nothing can change it while it is sent."""
    if not re.fullmatch("[a-f0-9]{32}", file["id"]):
        raise ValueError
    stored, = FILES.glob(file["id"] + "*")
    if stored.is_symlink():
        raise ValueError
    data = stored.read_bytes()
    if hashlib.sha256(data).hexdigest() != file["sha256"]:
        raise ValueError
    # gog splits attachment paths on commas.
    path = Path(folder) / (re.sub(r"[/\\,\x00-\x1f\x7f]", "_", file["name"]).lstrip(".") or "file")
    path.write_bytes(data)
    return path


def drive_command(data):
    file, to = data["file"], data["recipient"]
    account = file.get("account") or (PRIVATE / "account").read_text().strip()
    if (data["body"] or data["subject"] or not re.fullmatch("[A-Za-z0-9_-]{10,200}", file["id"]) or
            file["role"] not in ("reader", "commenter", "writer") or not re.fullmatch(EMAIL, account)):
        raise ValueError
    if to == "anyone":
        target = ["--to=anyone"]
    elif len(to) <= 254 and re.fullmatch(EMAIL, to):
        target = ["--to=user", "--email=" + to, "--notify"]
    else:
        raise ValueError
    return [str(HOME / ".local/bin/gog"), "--account", account, "--no-input", "--json", "drive", "share",
            *target, "--role=" + file["role"], "--", file["id"]]


def command(data, path="file"):
    channel, to, body, subject = (data[k] for k in ("channel", "recipient", "body", "subject"))
    file = data.get("file")
    if channel == "drive":
        return drive_command(data)
    if ((not body.strip() and not file) or len(body.encode()) > 6000 or len(subject) > 180 or
            re.search(r"[\x00-\x08\x0b-\x1f\x7f\u202a-\u202e\u2066-\u2069]", body + subject)):
        raise ValueError
    if channel == "whatsapp" and not subject and re.fullmatch(r"\+[1-9][0-9]{6,14}", to):
        # Use an exact WhatsApp JID so the CLI cannot fall back to fuzzy contact matching.
        send = [str(HOME / ".local/bin/wacli"), "--json", "--lock-wait", "15s", "send"]
        jid = ["--to", to[1:] + "@s.whatsapp.net"]
        if file:
            # WhatsApp drops captions on audio, so send captioned audio as a document.
            kind = "document" if body and file["mime"].startswith("audio/") else "auto"
            return [*send, "file", *jid, f"--file={path}", "--filename=" + file["name"],
                    "--mime=" + file["mime"], "--caption=" + body, "--as=" + kind]
        return [*send, "text", *jid, "--no-preview", "--message=" + body]
    if (channel == "email" and subject.strip() and not re.search(r"[\r\n\t]", subject) and
            len(to) <= 254 and re.fullmatch(EMAIL, to)):
        account = (PRIVATE / "account").read_text().strip()
        if account:
            return [str(HOME / ".local/bin/gog"), "--account", account, "--no-input", "--json", "gmail", "send",
                    "--to=" + to, "--subject=" + subject, "--body=" + body, *([f"--attach={path}"] if file else [])]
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
        if data.get("file") and (delivery != "now" or data["channel"] == "sms"):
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
    if data.get("file") and data["channel"] != "drive":
        with TemporaryDirectory(dir=PRIVATE) as folder:
            try:
                path = attachment(data["file"], folder)
            except (ValueError, OSError):
                return dict(status="rejected")
            status = submit(command(data, path))
    else:
        status = submit(command(data))
    if status == "failed" and data["delivery"] != "now":
        status = "unknown"  # Arrival and departure events on the phone only know this outcome.
    return dict(status=status, channel=data["channel"])


def submit(cmd):
    try:
        result = subprocess.run(cmd, stdin=subprocess.DEVNULL, capture_output=True, cwd=HOME, timeout=35)
        if result.returncode == 0:
            response = json.loads(result.stdout)
            if "wacli" in cmd[0] and response.get("success") is True:
                return "submitted"
            if "gog" in cmd[0] and any(response.get(k) for k in ("messageId", "id", "permissionId")):
                return "submitted"
        elif never_sent(result.stdout) or never_sent(result.stderr):
            return "failed"
    except (FileNotFoundError, PermissionError):
        return "failed"
    except (ValueError, OSError, AttributeError, subprocess.TimeoutExpired):
        pass
    return "unknown"


def never_sent(output):
    """Only errors raised before anything leaves the server. Everything else stays unknown."""
    try:
        error = json.JSONDecoder().raw_decode(output.decode().strip())[0]["error"]
    except (ValueError, KeyError, TypeError, AttributeError):
        return False
    if isinstance(error, dict):
        return error.get("class") == "auth_required"
    return isinstance(error, str) and error.startswith(("not authenticated", "timed out waiting for store lock"))


# Private input uses the phone's existing pinned identity, with its own proof
# domain and replay ledger. Values never go into the approvals or chat databases.
SECRET_NAME = re.compile(r"[A-Z][A-Z0-9_]{0,46}_(?:KEY|TOKEN|PASSWORD|SECRET)")
CONSUMERS = Path("/usr/local/lib/menaka-secrets")
CHECKS = {
    "GITHUB_TOKEN": ("api.github.com", "/user"),
    "OPENAI_API_KEY": ("api.openai.com", "/v1/models"),
}


def consumer(name):
    """One fixed operation per label. Never accept a command or URL from chat."""
    import hashlib
    import stat
    if name in CHECKS:
        domain, path = CHECKS[name]
        return "Check access at " + domain, domain + path
    executable = CONSUMERS / name
    description = executable.with_suffix(".txt")
    try:
        for entry in (CONSUMERS, executable, description):
            st = entry.lstat()
            if st.st_uid or st.st_mode & 0o022 or not (
                    stat.S_ISDIR(st.st_mode) if entry == CONSUMERS else stat.S_ISREG(st.st_mode)):
                raise ValueError
        title = description.read_text().strip()
        if not 1 <= len(title) <= 100 or not title.isprintable() or not executable.stat().st_mode & 1:
            raise ValueError
        return title, hashlib.sha256(title.encode()+b"\0"+executable.read_bytes()).hexdigest()
    except (ValueError, OSError):
        return "", ""


def use_credential(name, value, target):
    """Return only a fixed outcome, including when a provider echoes the key."""
    if not target or consumer(name)[1] != target:
        return "changed"
    if name in CHECKS:
        import http.client
        if not re.fullmatch(r"[!-~]+", value):
            return "invalid"
        host, path = CHECKS[name]
        with closing(http.client.HTTPSConnection(host, timeout=8)) as client:
            client.request("GET", path, headers={"Authorization": "Bearer " + value, "User-Agent": "Menaka"})
            # No redirects, retries, response bodies or upstream error strings.
            with client.getresponse() as response:
                if response.status in (401, 403):
                    return "denied"
                return "verified" if response.status == 200 else "unconfirmed"
    # Reviewed, administrator-installed noninteractive task. No shell, arguments,
    # inherited environment, terminal or command output in the agent's session.
    result = subprocess.run([str(CONSUMERS / name)], env={"PATH": "/usr/bin:/bin", name: value},
                            cwd="/", stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                            stderr=subprocess.DEVNULL, timeout=12)
    return "used" if result.returncode == 0 else "unconfirmed"


def secret_cipher(create):
    import os
    import stat
    from cryptography.fernet import Fernet
    path = HOME / ".config/menaka-vault.key"
    if create:
        path.parent.mkdir(mode=0o700, exist_ok=True)
        with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as out:
            out.write(Fernet.generate_key())
            out.flush()
            os.fsync(out.fileno())
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW), "rb") as stream:
        st = os.fstat(stream.fileno())
        if not stat.S_ISREG(st.st_mode) or st.st_uid != os.getuid() or st.st_mode & 0o077 or st.st_nlink != 1:
            raise ValueError
        return Fernet(stream.read())


def secret_process(data, now):
    import os
    if (set(data) != {"action", "name", "version", "target", "value", "request", "nonce", "ts"}
            or type(data["ts"]) is not int or abs(now-data["ts"]) > 90_000
            or not all(isinstance(v, str) for k, v in data.items() if k != "ts")
            or not re.fullmatch("[a-f0-9]{32}", data["nonce"])
            or not re.fullmatch("(?:[a-f0-9]{32})?", data["request"])):
        raise ValueError
    action, name, value = data["action"], data["name"], data["value"]
    if (action not in ("list", "inspect", "save", "delete", "once", "use")
            or (not SECRET_NAME.fullmatch(name) if action != "list" else name != "")
            or bool(value) != (action in ("save", "once")) or len(value.encode()) > 4096
            or (value and (not value.strip() or any(c in value for c in "\x00\n\r")))
            or (data["request"] and action in ("list", "delete"))):
        raise ValueError

    directory = HOME / ".local/state/menaka-secrets"
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    if directory.is_symlink() or directory.stat().st_uid != os.getuid() or directory.stat().st_mode & 0o077:
        raise ValueError
    path = directory / "store.db"
    if path.is_symlink():
        raise ValueError
    with closing(sqlite3.connect(path, isolation_level=None)) as db:
        os.chmod(path, 0o600)
        db.execute("BEGIN IMMEDIATE")
        db.execute("CREATE TABLE IF NOT EXISTS vault(name TEXT PRIMARY KEY, version TEXT, sealed BLOB)")
        db.execute("CREATE TABLE IF NOT EXISTS used(nonce TEXT PRIMARY KEY, ts INTEGER)")
        db.execute("DELETE FROM used WHERE ts < ?", (now-90_000,))
        if db.execute("INSERT OR IGNORE INTO used VALUES(?,?)", (data["nonce"], data["ts"])).rowcount != 1:
            return {"status": "expired"}
        if action == "list":
            db.commit()
            return {"status": "listed", "names": [r[0] for r in db.execute("SELECT name FROM vault ORDER BY name")]}
        row = db.execute("SELECT version,sealed FROM vault WHERE name=?", (name,)).fetchone()
        version = row[0] if row else ""
        purpose, target = consumer(name)
        if action == "inspect":
            db.commit()
            return dict(status="ready", version=version, purpose=purpose, target=target)
        if version != data["version"] or data["target"] != target:
            db.commit()
            return {"status": "changed"}
        if action == "save":
            count = db.execute("SELECT count(*) FROM vault").fetchone()[0]
            if not row and count >= 50:
                db.commit()
                return {"status": "full"}
            cipher = secret_cipher(not count and not (HOME / ".config/menaka-vault.key").exists())
            # Bind ciphertext to the exact label and generation.
            sealed = cipher.encrypt(json.dumps([name, data["nonce"], value]).encode())
            db.execute("INSERT OR REPLACE INTO vault VALUES (?,?,?)", (name, data["nonce"], sealed))
            db.commit()
            return {"status": "replaced" if row else "saved"}
        if action == "delete" and row:
            db.execute("DELETE FROM vault WHERE name=?", (name,))
            db.commit()
            return {"status": "deleted"}
        if action == "use" and row:
            stored, generation, value = json.loads(secret_cipher(False).decrypt(row[1]))
            if (name, version) != (stored, generation):
                raise ValueError
        elif action != "once":
            raise ValueError
        db.commit()  # Consume before any network or subprocess side effect.
    try:
        return {"status": use_credential(name, value, target)}
    except Exception:
        return {"status": "unconfirmed"}


def reveal(name):
    """Read one saved value for its owner's request in the private chat. Printed only to the caller."""
    if not SECRET_NAME.fullmatch(name):
        raise ValueError
    path = HOME / ".local/state/menaka-secrets/store.db"
    with closing(sqlite3.connect(f"file:{path}?mode=ro", uri=True)) as db:
        row = db.execute("SELECT version,sealed FROM vault WHERE name=?", (name,)).fetchone()
    if not row:
        return None
    stored, generation, value = json.loads(secret_cipher(False).decrypt(row[1]))
    if (name, row[0]) != (stored, generation):
        raise ValueError
    return value


def secret_reply(key, request, now):
    raw = request["payload"]
    if len(raw.encode()) > 12000 or not hmac.compare_digest(mac(key, "vault:" + raw), request["proof"]):
        raise ValueError
    result = secret_process(json.loads(raw), now)
    answer = json.dumps(result, ensure_ascii=False)
    return dict(status=result["status"], answer=answer, proof=mac(key, "vault-reply:" + raw + "\n" + answer))


def handle(request):
    key = (PRIVATE / "device.key").read_text().strip()
    if not re.fullmatch("[a-f0-9]{64}", key):
        raise ValueError
    now = int(time.time() * 1000)
    if request.get("action") == "secret":
        return secret_reply(key, request, now)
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
    if len(sys.argv) == 3 and sys.argv[1] == "reveal":
        try:
            value = reveal(sys.argv[2])
        except Exception:
            sys.exit("Could not read the saved value")
        sys.exit("Nothing saved under that name" if value is None else print(value))
    try:
        print(json.dumps(handle(json.loads(sys.stdin.buffer.readline(65536))), ensure_ascii=False))
    except Exception:
        # Do not log credentials, proofs, addresses, message contents or CLI arguments.
        print('{"status":"rejected"}')
