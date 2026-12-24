"""On-demand personal Instagram reads. Run in a separate interpreter from the DM gateway."""
import json
import os
from pathlib import Path
import sys

STREAM = Path("/opt/menaka-instagram/stream")
HOME = Path.home() / ".local/share/menaka-instagram-personal"


def thread_id(target):
    return target.isascii() and target.isdecimal() and len(target) <= 24


def read(client, target):
    if target in ("inbox", "requests"):
        threads = client.list_threads(target)["threads"]
        return [{"id": str(t["thread_fbid"]), "title": t["title"],
                 "participants": [u["username"] for u in t["users"]],
                 "last_activity_ms": t["last_activity_ms"]} for t in threads]
    if not thread_id(target):
        raise ValueError("Expected a numeric thread ID")
    messages = client.thread(target)["messages"]
    return [dict(sender=m["sender_username"], from_me=m["is_from_me"], time_ms=m["timestamp_ms"],
                 kind=m["kind"], text=m["text"], url=(m.get("share") or {}).get("url"))
            for m in messages[-20:]]


def main(target):
    if target not in ("status", "inbox", "requests") and not thread_id(target):
        return {"status": "invalid"}
    session = HOME / "cookies.json"
    if not session.is_file() or not (HOME / "owner-id").is_file():
        return {"status": "disconnected"}
    if target == "status":
        return {"status": "configured", "verified": False}
    os.umask(0o077)
    os.environ["IGDM_HOME"] = str(HOME)
    sys.path.insert(0, str(STREAM))
    from igdm.client import IGDirect, SessionExpired
    expected = (HOME / "owner-id").read_text().strip()
    if not expected.isdecimal() or HOME.is_symlink() or session.is_symlink():
        return {"status": "invalid_profile"}
    client = IGDirect()
    try:
        if client.s.cookies.get("ds_user_id") != expected:
            return {"status": "wrong_account"}
        return {"status": "ok", "items": read(client, target)}
    except SessionExpired:
        return {"status": "login_required"}
    finally:
        client.s.close()


if __name__ == "__main__":
    try:
        print(json.dumps(main(sys.argv[1] if len(sys.argv) == 2 else "status"), ensure_ascii=False))
    except Exception:
        print('{"status":"unavailable"}')
