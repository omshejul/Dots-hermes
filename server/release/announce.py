"""Hand one permitted announcement to Menaka on the VPS. JSON in, receipt status out."""
import http.client
import json
from pathlib import Path
import sqlite3
import sys
from contextlib import closing


def count(path, sql, params):
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)) as db:
        return db.execute(sql, params).fetchone()[0]


def announce(payload, home):
    token = next(line.partition("=")[2].strip().strip("\"'") for line in
                 (home / ".env").read_text().splitlines() if line.startswith("DOTS_TOKEN="))
    if not token or set(payload) != {"release", "context", "text"}:
        raise ValueError
    with closing(http.client.HTTPConnection("127.0.0.1", 8787, timeout=90)) as conn:
        conn.request("POST", "/dots/release", json.dumps(payload),
                     {"Authorization": "Bearer " + token, "Content-Type": "application/json"})
        response = conn.getresponse()
        receipt = json.load(response)
        status = receipt.get("status")
        if response.status != 200 or receipt.get("ok") is not True or status not in ("sent", "already_sent"):
            return status if status in ("busy", "conflict", "mismatch", "unavailable") else "uncertain"
    params = (receipt["message_id"], payload["text"])
    if not params[0] or count(home / "platforms/dots/history.db", """
        SELECT count(*) FROM events WHERE id=? AND chat='owner'
        AND json_extract(data,'$.role')='agent' AND json_extract(data,'$.text')=?""", params) != 1:
        return "uncertain"
    if count(home / "state.db", """
        SELECT count(*) FROM messages WHERE platform_message_id=?
        AND role='assistant' AND content=?""", params) != 1:
        return "uncertain"
    return status


if __name__ == "__main__":
    try:
        result = announce(json.load(sys.stdin), Path.home() / ".hermes")
    except Exception:
        result = "uncertain"
    print(result)
    sys.exit(0 if result in ("sent", "already_sent") else 1)
