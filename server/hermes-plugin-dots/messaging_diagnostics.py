"""Private technical requests and best-effort, code-only protocol evidence."""
import fcntl
import json
import os
from pathlib import Path
import socket
from tempfile import NamedTemporaryFile
from threading import Lock, Thread
import time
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
        if _record(home / "messaging-diagnostics", code):
            technical_request({"action": "report", "code": code})
    except Exception:
        # Never log private diagnostics or interfere with the caller.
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
        return True
    finally:
        os.close(directory)


def technical_request(args):
    """The restricted reader owns the pin, usage check, dispatch and reply matching."""
    try:
        with socket.socket(socket.AF_UNIX) as conn:
            conn.settimeout(30)
            conn.connect(str(Path.home() / ".hermes/menaka-reader.sock"))
            conn.sendall(json.dumps(["technical_repair", args]).encode() + b"\n")
            with conn.makefile("rb") as stream:
                code, size = json.loads(stream.readline(128))
                if code == 0 and type(size) is int and 0 < size <= 8192:
                    raw = stream.read(size)
                    reply = json.loads(raw)
                    if len(raw) == size and isinstance(reply, dict) and "status" in reply:
                        return {k: reply[k] for k in ("status", "id", "advice") if k in reply}
    except (OSError, ValueError, TypeError):
        pass
    return {"status": "unavailable"}
