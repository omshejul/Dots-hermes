"""Private technical requests and best-effort, code-only protocol evidence."""
import asyncio
from collections import Counter
import fcntl
import hashlib
import json
import logging
import os
from pathlib import Path
import re
import subprocess
from tempfile import NamedTemporaryFile
from threading import Lock, Thread
import time
import uuid


_CODES = ("switch_protocol_mismatch", "review_protocol_mismatch",
          "instagram_stream", "instagram_download", "instagram_audio", "instagram_reply", "instagram_delivery", "lookup_handoff")
instagram_failures = Counter()  # Consecutive failures per stage since gateway startup.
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
        call = event.get("audio_call")
        if isinstance(call, dict) and event["role"] == "agent" and event.get("final") is True:
            return "Missed audio call" if call.get("missed") is True else "Audio call"
        # Reply and reminder quotes can contain another message. Match the exact phone preview.
        lines = event.get("text", "").split("\n")
        return "\n".join(line for line in lines if not line.lstrip().startswith(">")).strip()[:1200]


# Only the local repair worker writes stages. No chat text or thread output is stored here.
_STAGES = {"reviewing", "working", "testing", "publishing", "released", "blocked", "closed"}


def _stage_path(receipt):
    if not isinstance(receipt, str) or not re.fullmatch("[0-9a-f]{64}", receipt):
        raise ValueError("Invalid change reference")
    return Path.home() / ".local/state/menaka/change-progress" / receipt


def record_stage(receipt, stage):
    path = _stage_path(receipt)
    if stage not in _STAGES:
        raise ValueError("Unknown change stage")
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=path.parent, mode="w", delete=False) as tmp:
        tmp.write(stage)
    try:
        os.replace(tmp.name, path)
    finally:
        Path(tmp.name).unlink(missing_ok=True)


def _read_stage(receipt):
    path = _stage_path(receipt)
    try:
        with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as source:
            stamp = os.fstat(source.fileno()).st_mtime_ns // 1_000_000
            stage = source.read(32).decode("ascii")
            if stage in _STAGES:
                return dict(stage=stage, updated_ms=stamp)
    except FileNotFoundError:
        return dict(stage="received")
    except (OSError, UnicodeError):
        pass
    return {}


async def change_progress(adapter, frame, ws):
    client = adapter._clients.get(ws, {})
    ref = frame.get("ref")
    if (client.get("native") is not True or client.get("web") is not None or not client.get("foreground")
            or adapter._agent_name != "Menaka" or not isinstance(ref, str) or not re.fullmatch("[0-9a-f-]{36}", ref)):
        return
    client["foreground"] = False
    result = dict(type="mobile_result", ref=ref)
    key = frame.get("id")
    if (set(frame) == {"type", "ref", "agent_id", "id"} and frame["agent_id"] == adapter._agent_id
            and "owner" not in adapter._rooms and isinstance(key, str)
            and re.fullmatch("action-support-[0-9a-f]{64}", key)):
        event = adapter._history.get(key)
        if (event and event.get("type") == "action" and event.get("chat") == "owner"
                and event.get("id") == key and event.get("label") == "Change request sent"):
            result.update(_read_stage(key.removeprefix("action-support-")))
    await adapter._push(result, ws)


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
        action = "support"
        if "submission_id" in data:
            uid = data["submission_id"]
            if not isinstance(uid, str) or str(uuid.UUID(uid, version=4)) != uid:
                raise ValueError
            fields.add("submission_id")
        if data["action"] == "problem":
            fields.update(("message_id", "message"))
            if data.get("context") == "relevant":
                fields.add("context")
            selected = _selected(adapter._history, data.get("message_id"))
            reference_only = data.get("context") == "relevant" and data.get("message") == "[Message preview omitted]"
            if not selected or (not reference_only and data.get("message") != selected):
                if "submission_id" not in data:
                    status = "missing_message"
                    raise ValueError
                # A lost confirmation may outlive the original message. Never initiate a send here.
                action = "support_lookup"
        elif not data.get("comment", "").strip():
            raise ValueError
        if (set(data) != fields or not isinstance(data["comment"], str) or len(data["comment"]) > 1000
                or adapter._token in data["comment"] or adapter._token in data.get("message", "")):
            raise ValueError
        status = "unknown"  # Only the broker can confirm it stopped before dispatch.
        result = await asyncio.to_thread(technical_request, dict(action=action, payload=raw, proof=proof))
        value = result.get("status")
        if value in ("sent", "busy", "invalid", "skipped", "unavailable", "missing_message"):
            status = value
    except (ValueError, KeyError, AttributeError, TypeError, RecursionError):
        pass
    # A slow feed broadcast must not delay the phone's receipt. A disconnected
    # phone still needs its confirmation in history on reconnect.
    try:
        await adapter._push(dict(type="mobile_result", ref=ref, status=status), ws)
    finally:
        if status == "sent" and hasattr(adapter, "reminders"):
            receipt = result.get("id")
            if not isinstance(receipt, str) or not re.fullmatch("[a-f0-9]{64}", receipt):
                receipt = hashlib.sha256(raw.encode()).hexdigest()  # Legacy broker.
            label = "Problem report sent" if data["action"] == "problem" else "Change request sent"
            # Android accepts 600 UTF-16 units, even when every character is an emoji.
            detail = data["comment"].strip() or "You reported a message without a comment."
            if len(detail) > 300:
                detail = detail[:299] + "…"
            try:
                await adapter.reminders.confirmed(label, detail, "support-" + receipt)
            except Exception:
                logging.getLogger(__name__).warning("Could not record support confirmation")


def report(code: str) -> bool:
    """Return whether a worker started. This does not confirm delivery."""
    if type(code) is not str or code not in _CODES:
        return False
    if not _busy[code].acquire(blocking=False):
        return False
    try:
        if time.time() < _next.get(code, 0):
            _busy[code].release()
            return False
        # Bound repeated launch or filesystem failures even without a new record.
        _next[code] = time.time() + _HOUR
        Thread(target=_worker, args=(code,), daemon=True).start()
        return True
    except Exception:
        _busy[code].release()
        return False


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
    """Call the local case handler directly. Leave phone approvals on the reader."""
    try:
        result = subprocess.run(
            ["/usr/bin/python3", "-I", "/usr/local/lib/menaka-phone/technical_repairs.py"],
            input=json.dumps(args).encode() + b"\n", cwd=Path.home(), capture_output=True,
            check=True, timeout=28)
        if 0 < len(result.stdout) <= 8192:
            reply = json.loads(result.stdout)
            if isinstance(reply, dict) and isinstance(reply.get("status"), str):
                return {k: reply[k] for k in ("status", "id", "advice") if k in reply}
    except (OSError, ValueError, TypeError, subprocess.SubprocessError):
        pass
    # Missing subprocess output does not establish whether the request was sent.
    return {"status": "unknown" if args.get("action") in ("support", "support_lookup") else "unavailable"}


if __name__ == "__main__":
    import sys

    if len(sys.argv) != 2:
        raise SystemExit("Pass one stage and supply the support reference on stdin")
    record_stage(sys.stdin.readline(66).strip(), sys.argv[1])
