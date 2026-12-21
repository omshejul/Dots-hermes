"""Private technical requests and best-effort, code-only protocol evidence."""
import asyncio
import fcntl
import json
import os
from pathlib import Path
import re
import socket
from tempfile import NamedTemporaryFile
from threading import Lock, Thread
import time
import uuid


_CODES = ("switch_protocol_mismatch", "review_protocol_mismatch")
_HOUR = 3600
_busy = {code: Lock() for code in _CODES}
_next = {}


def _selected(history, uid):
    if not isinstance(uid, str) or not 0 < len(uid) <= 128:
        return None
    event = history.get(uid)
    if (not event or event.get("type") != "message" or event.get("chat") != "owner"
            or event.get("role") not in ("user", "agent") or event.get("room") or event.get("speaker")):
        return None
    if event.get("turn") and (history.get(event["turn"]) or {}).get("room"):
        return None
    kind = event.get("kind")
    if kind == "file":
        return "Photo" if event.get("mime", "").startswith("image/") else "File"
    if kind == "voice":
        return "Voice message"
    if kind is None:
        # Reply and reminder quotes can contain another message. Match the exact phone preview.
        lines = event.get("text", "").split("\n")
        return "\n".join(line for line in lines if not line.lstrip().startswith(">")).strip()[:1200]


async def support(adapter, frame, ws):
    # One-shot native request. Never route through chat, a turn, or an approval handler.
    client = adapter._clients.get(ws, {})
    ref = frame.get("ref")
    if (client.get("native") is not True or client.get("web") is not None or not client.get("foreground")
            or adapter._agent_name != "Menaka" or not isinstance(ref, str) or not re.fullmatch("[0-9a-f-]{36}", ref)):
        return
    client["foreground"] = False
    status = "invalid"
    try:
        raw, proof = frame.get("payload"), frame.get("proof")
        if (set(frame) != {"type", "ref", "payload", "proof"} or not isinstance(raw, str) or len(raw) > 16000
                or not isinstance(proof, str) or not re.fullmatch("[0-9a-f]{64}", proof)):
            raise ValueError
        data = json.loads(raw)
        if (not isinstance(data, dict) or data.get("chat") != "owner" or "owner" in adapter._rooms
                or data.get("agent_id") != adapter._agent_id or data.get("action") not in ("problem", "change")):
            raise ValueError
        fields = {"action", "agent_id", "chat", "comment", "ts"}
        if data["action"] == "problem":
            fields.update(("message_id", "message"))
            if data.get("context") == "relevant":
                fields.add("context")
            if not data.get("message") or data["message"] != _selected(adapter._history, data.get("message_id")):
                raise ValueError
        elif not data.get("comment", "").strip():
            raise ValueError
        if (set(data) != fields or not isinstance(data["comment"], str) or len(data["comment"]) > 1000
                or adapter._token in data["comment"] or adapter._token in data.get("message", "")):
            raise ValueError
        result = await asyncio.to_thread(technical_request, dict(action="support", payload=raw, proof=proof))
        value = result.get("status")
        status = value if value in ("sent", "busy", "invalid", "skipped") else "unknown"
    except (ValueError, KeyError, AttributeError, TypeError, RecursionError):
        pass
    if status == "sent" and hasattr(adapter, "reminders"):
        import hashlib
        problem = data["action"] == "problem"
        await adapter.reminders.confirmed("Problem reported" if problem else "Change requested",
            data["comment"].strip() or "You sent the selected message for review.",
            "support-" + hashlib.sha256(raw.encode()).hexdigest())
    await adapter._push(dict(type="mobile_result", ref=ref, status=status), ws)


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
