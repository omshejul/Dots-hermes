#!/usr/bin/python3 -I
"""Hand off a project brief on stdin. Reads use t3 directly."""
import json
from pathlib import Path
import re
import subprocess
import sys

HOME = Path.home()
PIN = Path("/usr/local/lib/menaka-phone/technical-repairs.json")
THREAD = re.compile(r"[A-Za-z0-9][A-Za-z0-9_:%.-]{0,219}")


def thread(*args, body=""):
    result = subprocess.run([HOME / ".local/bin/t3", "thread", *args, "--json"],
                            cwd=HOME, input=body.encode(), capture_output=True, check=True, timeout=15)
    return json.loads(result.stdout)


def handoff(action, target, message):
    if not message.strip() or len(message.encode()) > 65536:
        raise ValueError
    if action == "send" and THREAD.fullmatch(target):
        if target == json.loads(PIN.read_text())["thread_id"]:
            raise ValueError  # Use technical_consult for the private repair thread.
        # t3 send would answer a pending question on the user's behalf.
        state = thread("show", target, "--messages", "1")["thread"]
        if (state["threadId"] != target or state["status"] not in ("idle", "completed")
                or state["runtimeMode"] != "full-access" or state["pendingRequestCount"] != 0
                or any(state.get(k) for k in ("activeRunId", "archived", "readOnly", "settled",
                    "pendingBackgroundTasks", "pendingQuestionRequestIds", "waitingForInput"))):
            raise ValueError
        result = thread("send", target, "-", body=message)
    elif action == "start" and target and not target.startswith(".") and Path(target).name == target:
        roots = {"Work": HOME / "Work", "scratch": HOME / ".t3/scratch"}
        path = roots.get(target, HOME / "Work" / target)
        if not path.is_dir() or path.resolve() != path:
            raise ValueError
        result = thread("start", str(path), "-", body=message)
    else:
        raise ValueError

    # Tracking failure must never turn a successful send into a retry.
    ident = (result.get("thread") or result).get("threadId") or (target if action == "send" else "")
    if isinstance(ident, str) and THREAD.fullmatch(ident):
        try:
            folder = HOME / ".hermes/heartbeat-threads"
            folder.mkdir(mode=0o700, parents=True, exist_ok=True)
            if not (folder / ident).is_symlink():
                (folder / ident).touch(mode=0o600)
        except OSError:
            pass
    return result


if __name__ == "__main__":
    if len(sys.argv) != 3 or sys.argv[1] not in ("start", "send") or sys.stdin.isatty():
        sys.exit("Pipe a brief to menaka-t3 start PROJECT or menaka-t3 send THREAD_ID")
    try:
        print(json.dumps(handoff(*sys.argv[1:], sys.stdin.read(65537))))
    except (ValueError, KeyError, AttributeError, TypeError, OSError, subprocess.SubprocessError):
        sys.exit("Handoff unconfirmed. Check thread history and pending input before retrying.")
