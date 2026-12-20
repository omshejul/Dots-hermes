#!/usr/bin/python3 -I
"""Socket-activated CLI bridge for Menaka. Only this side sees linked accounts."""
import json
from pathlib import Path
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


def serve():
    # Never accept an executable, working directory, environment or shell fragment.
    try:
        tool, args = json.loads(sys.stdin.buffer.readline(131072))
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
    except (ValueError, TypeError, OSError, subprocess.TimeoutExpired):
        code, out, err = 1, b"", DENIED.encode() + b"\n"
    sys.stdout.buffer.write(json.dumps([code, len(out)]).encode() + b"\n" + out + err)


def client(tool):
    with socket.socket(socket.AF_UNIX) as conn:
        conn.settimeout(160)
        conn.connect(str(SOCKET))
        conn.sendall(json.dumps([tool, sys.argv[1:]]).encode() + b"\n")
        with conn.makefile("rb") as stream:
            code, size = json.loads(stream.readline(128))
            sys.stdout.buffer.write(stream.read(size))
            sys.stderr.buffer.write(stream.read())
            return code


if __name__ == "__main__":
    name = Path(sys.argv[0]).name
    if name == "reader.py":
        serve()
    else:
        sys.exit(client(name))
