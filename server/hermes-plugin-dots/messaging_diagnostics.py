"""Best-effort protocol diagnostics. Never accept chat or request data."""
import fcntl
import hmac
from http.client import HTTPSConnection
import json
import os
from pathlib import Path
import stat
from tempfile import NamedTemporaryFile
from threading import Lock, Thread
import time
from urllib.parse import urlsplit
import uuid


_CODES = ("switch_protocol_mismatch", "review_protocol_mismatch")
_HOUR = 3600
_busy = {code: Lock() for code in _CODES}
_next = {}


def report(code: str) -> None:
    """Start at most one short-lived worker per code, without queuing any work."""
    if type(code) is not str or code not in _CODES:
        return
    if not _busy[code].acquire(blocking=False):
        return
    try:
        if time.time() < _next.get(code, 0):
            _busy[code].release()
            return
        # Bound repeated launch or filesystem failures even without a new record.
        _next[code] = time.time() + _HOUR
        Thread(target=_worker, args=(code,), daemon=True).start()
    except Exception:
        _busy[code].release()


def _worker(code):
    try:
        home = Path.home() / ".hermes"
        body = _record(home / "messaging-diagnostics", code)
        if body:
            _post(home / "messaging-diagnostics.json", body)
    except Exception:
        # Exceptions can contain endpoint, credential or response data.
        pass
    finally:
        _busy[code].release()


def _record(folder, code):
    folder.mkdir(mode=0o700, exist_ok=True)
    path = folder / (code + ".json")
    # Serialize the check and atomic replacement across overlapping gateways.
    directory = os.open(folder, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        fcntl.flock(directory, fcntl.LOCK_EX)
        now = time.time()
        if path.exists():
            expires = path.stat().st_mtime + _HOUR
            if now < expires:
                _next[code] = expires
                return
        event = dict(code=code, event_id=uuid.uuid4().hex, timestamp=int(now))
        body = json.dumps(event, separators=(",", ":")).encode()
        tmp = NamedTemporaryFile(dir=folder, delete=False)
        try:
            with tmp:
                tmp.write(body)
            os.replace(tmp.name, path)
        except Exception:
            Path(tmp.name).unlink(missing_ok=True)
            raise
        return body
    finally:
        os.close(directory)


def _post(path, body):
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as config:
        info = os.fstat(config.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_mode & 0o077 or info.st_size > 8192:
            return
        settings = json.loads(config.read(8192))
    url, secret = settings["url"], settings["secret"]
    if not isinstance(url, str) or not isinstance(secret, str) or not secret.strip():
        return
    target = urlsplit(url)
    if target.scheme != "https" or not target.hostname or target.username is not None or target.fragment:
        return
    signature = hmac.new(secret.encode(), body, "sha256").hexdigest()
    client = HTTPSConnection(target.hostname, target.port, timeout=3)
    try:
        route = (target.path or "/") + ("?" + target.query if target.query else "")
        client.request("POST", route, body=body, headers={
            "User-Agent": "Menaka/1.0", "Content-Type": "application/json",
            "X-Menaka-Signature": "sha256=" + signature})
        client.getresponse().close()  # No redirects, retries or response body.
    finally:
        client.close()
