"""Pass one operator instruction to Menaka or check its receipt on the VPS.

Stdin accepts {"target":"app","text":"…"} with an optional id. Omit text to
query an existing id. Only an explicit target of "all" addresses every chat.
Exit 0 for accepted or successful receipts, 1 for any other receipt, 2 for
invalid input. Check uncertain submissions by id without resending the text.
"""
import json
from pathlib import Path
import re
import socket
import sys
import uuid


SOCKET = Path.home() / ".hermes/menaka-agents.sock"
TARGETS = ("app", "instagram-om", "instagram-shruti")
ACCEPTED = ("queued", "running", "sent", "silent", "delegated")
STATUSES = ACCEPTED + ("unavailable", "invalid", "conflict", "unknown", "unconfirmed")


def unique_object(pairs):
    # A duplicate target must never silently turn a single instruction into a broadcast.
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError
    return obj


def request(raw):
    data = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
    if not isinstance(data, dict) or data.keys() - {"target", "id", "text"}:
        raise ValueError
    if data.get("target") not in (*TARGETS, "all"):
        raise ValueError
    if "text" in data:
        text = data["text"]
        if not isinstance(text, str) or not text.strip() or len(text) > 16000:
            raise ValueError
        text.encode("utf-8")
        if "id" not in data:
            data["id"] = uuid.uuid4().hex
    if not isinstance(data.get("id"), str) or not re.fullmatch("[0-9a-f]{32}", data["id"]):
        raise ValueError
    return data


def exchange(body):
    failure = "unavailable"
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
            client.settimeout(5)
            client.connect(str(SOCKET))
            failure = "unconfirmed"
            client.sendall(json.dumps(body, ensure_ascii=False).encode("utf-8") + b"\n")
            with client.makefile("rb") as stream:
                line = stream.readline(512)
            if line.endswith(b"\n"):
                reply = json.loads(line.decode("utf-8"), object_pairs_hook=unique_object)
                if isinstance(reply, dict) and reply.get("status") in STATUSES:
                    return reply["status"]
    except (OSError, ValueError, RecursionError):
        pass
    return failure


def main(args, stream):
    try:
        if args:
            raise ValueError
        data = request(stream.read())
    except (OSError, ValueError, RecursionError):
        print('{"status":"invalid"}')
        return 2
    target = data["target"]
    targets = TARGETS if target == "all" else (target,)
    results = {t: exchange(dict(data, target=t)) for t in targets}
    print(json.dumps({"id": data["id"], "results": results}))
    return 0 if all(s in ACCEPTED for s in results.values()) else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:], sys.stdin.buffer))
