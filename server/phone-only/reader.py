#!/usr/bin/python3 -I
"""Socket-activated CLI bridge for Menaka. Only this side sees linked accounts."""
import json
from pathlib import Path
import re
import socket
import subprocess
import sys

HOME = Path.home()
SOCKET = HOME / ".hermes/menaka-reader.sock"
DENIED = "Use prepare_message for one explicit phone approval. Direct CLI sends are disabled."
GOOGLE = ("calendar,contacts,docs,drive,people,sheets,slides,tasks,time,"
          "gmail.messages.search,gmail.search,gmail.get,gmail.thread.get,gmail.attachment,"
          "gmail.url,gmail.history,gmail.labels.list,gmail.labels.get,gmail.drafts.list,gmail.drafts.get")


def command(tool, args):
    if not isinstance(args, list) or not all(isinstance(a, str) and "\0" not in a for a in args):
        raise ValueError
    if tool == "gog":
        if any(a.startswith(("--enable-commands", "--disable-commands", "--gmail-no-send",
                             "--client", "--access-token", "--home")) for a in args):
            raise ValueError
        # gog checks canonical names after parsing, including aliases and nested commands.
        return [HOME / ".local/bin/gog", "--gmail-no-send", "--enable-commands=" + GOOGLE, *args]
    if tool != "wacli" or any(a.startswith(("--read-only=", "--store", "--account")) for a in args):
        raise ValueError
    # Permit only a known command prefix to acquire the WhatsApp write lock. No user
    # argument is allowed before that prefix except the literal flags used by the skill.
    rest = args.copy()
    if rest[:1] == ["--json"]:
        rest.pop(0)
    if rest[:2] == ["--lock-wait", "15s"]:
        del rest[:2]
    if rest[:1] == ["sync"]:
        return [HOME / ".local/bin/wacli", "--json", "--lock-wait", "15s", "sync", "--once",
                "--idle-exit", "10s", "--presence-mode", "quiet", "--download-media=false", "--max-reconnect", "20s"]
    if rest[:2] in (["history", "backfill"], ["media", "download"]):
        return [HOME / ".local/bin/wacli", *args]
    if next((a for a in rest if not a.startswith("-")), None) == "send":
        raise ValueError
    return [HOME / ".local/bin/wacli", "--read-only", *args]


def project_request(args):
    """Run only project operations here, where the local T3 service is visible."""
    if not isinstance(args, list) or not all(isinstance(a, str) and "\0" not in a for a in args):
        raise ValueError
    binary = HOME / ".local/bin/t3"

    def thread(*params, body=""):
        result = subprocess.run([binary, "thread", *params, "--json"], cwd=HOME, timeout=15,
                                check=True, capture_output=True, input=body.encode())
        return json.loads(result.stdout)

    if len(args) in (2, 3) and args[0] in ("list", "create", "start"):
        name = args[1]
        if not name.strip() or name.startswith((".", "-")) or Path(name).name != name or not name.isprintable():
            raise ValueError
        roots = {"Work": HOME / "Work", "scratch": HOME / ".t3/scratch"}
        path = roots.get(name, HOME / "Work" / name)
        if path.resolve() != path:
            raise ValueError
        if args[0] == "create" and len(args) == 2 and name not in roots:
            path.mkdir(mode=0o700, exist_ok=True)
            subprocess.run([binary, "project", "add", str(path)], cwd=HOME, timeout=15,
                           check=True, capture_output=True, stdin=subprocess.DEVNULL)
            return {"project": name}
        if args[0] == "list" and len(args) == 2 and path.is_dir():
            return thread("list", "--project", str(path))
        if args[0] == "start" and len(args) == 3 and path.is_dir() and args[2].strip():
            return thread("start", str(path), "-", body=args[2])
    if len(args) == 3 and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_:%.-]{0,219}", args[1]):
        action, ident, value = args
        if action == "show" and re.fullmatch("[1-8]", value):
            return thread("show", ident, "--messages", value)
        if action == "send" and value.strip():
            # The repair thread has a dedicated case and approval protocol.
            pin = Path(__file__).with_name("technical-repairs.json")
            state = thread("show", ident, "--messages", "1")["thread"]
            if (state["threadId"] != ident or ident == json.loads(pin.read_text())["thread_id"]
                    or state["status"] not in ("idle", "completed") or state["runtimeMode"] != "full-access"
                    or state["pendingRequestCount"] != 0 or any(state.get(k) for k in (
                        "activeRunId", "archived", "readOnly", "settled", "pendingBackgroundTasks",
                        "pendingQuestionRequestIds", "waitingForInput"))):
                raise ValueError
            return thread("send", ident, "-", body=value)
    raise ValueError


def google_outcome(args, output):
    """Parse only canonical write commands and their positive JSON acknowledgements."""
    pos = 0
    while pos < len(args):
        arg = args[pos]
        if arg in ("--account", "-a"):
            pos += 2
        elif arg in ("--no-input", "--json", "-j", "--force", "-f", "--yes", "-y") or arg.startswith("--account="):
            pos += 1
        else:
            break
    op = tuple(args[pos:pos+2])
    labels = {
        ("tasks","add"): "Task added", ("tasks","update"): "Task updated",
        ("tasks","done"): "Task completed", ("tasks","undo"): "Task reopened",
        ("calendar","create"): "Calendar event created", ("calendar","update"): "Calendar event updated",
        ("drive","share"): "Document shared",
    }
    if op not in labels or any(x in ("-n", "--dry-run") or x.startswith("--dry-run=") for x in args):
        return
    result = json.loads(output)
    if not isinstance(result, dict) or result.get("error") or result.get("dry_run"):
        return
    if op[0] == "drive":
        perm = result.get("permission") or {}
        if result.get("permissionId") and perm.get("id") == result["permissionId"]:
            access = {"reader":"view", "commenter":"comment", "writer":"edit"}.get(perm.get("role"))
            yield labels[op], "Google Drive" + (f" · Can {access}" if access else "")
        return
    if op[0] == "calendar":
        event = result.get("event") or {}
        if event.get("id") and event.get("status") == "confirmed":
            start = event.get("start") or {}
            title = str(event.get("summary") or "Google Calendar")
            yield labels[op], title + "\n" + (start.get("dateTime") or start.get("date") or "")
        return
    for task in result.get("tasks") or [result.get("task") or {}]:
        if not task.get("id") or task.get("deleted"):
            continue
        if op[1] == "done" and task.get("status") != "completed":
            continue
        if op[1] == "undo" and task.get("status") != "needsAction":
            continue
        title = " ".join(str(task.get("title") or "").split()).lstrip("🔵🟢❓️ ")
        yield labels[op], title or "Google Tasks"


def record_google(args, output):
    # No plugin imports in this process. Never change the CLI result or repeat a Google write.
    import sqlite3
    import time
    import uuid
    from contextlib import closing
    try:
        rows = [("action-"+uuid.uuid4().hex, label, detail.strip()[:200], int(time.time()*1000))
                for label, detail in google_outcome(args, output)]
        if rows:
            path = HOME / ".hermes/platforms/dots/history.db"
            with closing(sqlite3.connect(path.as_uri()+"?mode=rw", uri=True, timeout=1)) as db, db:
                db.executemany("INSERT INTO chat_actions(id,label,detail,ts) VALUES(?,?,?,?)", rows)
    except (sqlite3.Error, ValueError, KeyError, TypeError, AttributeError, RecursionError):
        pass


def serve():
    # Never accept an executable, working directory, environment or shell fragment.
    try:
        tool, args = json.loads(sys.stdin.buffer.readline(131072))
        if tool == "t3_project":
            try:
                out = json.dumps(project_request(args)).encode()
                sys.stdout.buffer.write(json.dumps([0, len(out)]).encode() + b"\n" + out)
            except (ValueError, TypeError, KeyError, OSError, subprocess.SubprocessError):
                sys.stdout.buffer.write(b"[1, 0]\nCheck project, thread status and pending input before retrying.")
            return
        if tool == "technical_repair" and isinstance(args, dict):
            job = Path(__file__).with_name("technical_repairs.py")
            reply = subprocess.run(["/usr/bin/python3", "-I", job], input=json.dumps(args).encode(),
                                   capture_output=True, timeout=28, cwd=HOME)
            out = reply.stdout.strip()
            if reply.returncode or not out or len(out) > 8192:
                out = b'{"status":"unavailable"}'
            sys.stdout.buffer.write(json.dumps([0, len(out)]).encode() + b"\n" + out)
            return
        if tool == "phone_proof" and isinstance(args, dict):
            runner = HOME / ".local/share/hermes-agent/.venv314/bin/python"
            job = Path(__file__).with_name("dispatch.py")
            reply = subprocess.run([runner, "-I", job], input=json.dumps(args).encode(),
                                   capture_output=True, timeout=48, cwd=HOME)
            out = reply.stdout.strip()
            if not out or len(out) > 32768:
                out = b'{"status":"unknown"}'
            sys.stdout.buffer.write(json.dumps([0, len(out)]).encode() + b"\n" + out)
            return
        cmd = command(tool, args)
        result = subprocess.run(cmd, stdin=subprocess.DEVNULL, capture_output=True, timeout=150,
                                cwd=HOME / ".hermes/workspace")
        code, out, err = result.returncode, result.stdout, result.stderr
        if tool == "gog" and code == 0:
            record_google(args, out)
    except (ValueError, TypeError, OSError, subprocess.TimeoutExpired):
        code, out, err = 1, b"", DENIED.encode() + b"\n"
    sys.stdout.buffer.write(json.dumps([code, len(out)]).encode() + b"\n" + out + err)


def client(tool):
    with socket.socket(socket.AF_UNIX) as conn:
        conn.settimeout(160)
        conn.connect(str(SOCKET))
        args = sys.argv[1:]
        if tool == "t3_project" and args[:1] in (["send"], ["start"]):
            args.append(sys.stdin.read())
        conn.sendall(json.dumps([tool, args]).encode() + b"\n")
        with conn.makefile("rb") as stream:
            code, size = json.loads(stream.readline(128))
            sys.stdout.buffer.write(stream.read(size))
            sys.stderr.buffer.write(stream.read())
            return code


if __name__ == "__main__":
    name = Path(sys.argv[0]).name
    if name == "reader.py" and len(sys.argv) == 1:
        serve()
    else:
        sys.exit(client("t3_project" if name == "reader.py" else name))
