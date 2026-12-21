"""Resolve a problem report locally. Return coordinates, never chat contents."""
from contextlib import closing
import hashlib
import json
from pathlib import Path
import re
import sqlite3
import sys


def locate(history, reference):
    if not re.fullmatch("[0-9a-f]{64}", reference):
        raise ValueError("Invalid reference")
    with closing(sqlite3.connect(history.as_uri() + "?mode=ro", uri=True)) as db:
        db.execute("BEGIN")
        matches = [seq for seq, uid in db.execute("SELECT seq,id FROM events WHERE chat='owner'")
                   if isinstance(uid, str) and hashlib.sha256(uid.encode()).hexdigest() == reference]
        if len(matches) != 1:
            raise ValueError("No unique match")
        event = json.loads(db.execute("SELECT data FROM events WHERE seq=?", matches).fetchone()[0])
        turn = db.execute("SELECT data FROM events WHERE id=? ORDER BY seq DESC LIMIT 1",
                          (event.get("turn"),)).fetchone()
        if (event.get("type") != "message" or event.get("chat") != "owner"
                or event.get("role") not in ("agent", "user") or event.get("room") or event.get("speaker")
                or (turn and json.loads(turn[0]).get("room"))):
            raise ValueError("Not a private owner message")
        return dict(seq=matches[0], ts=event.get("ts"), role=event["role"])


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("Expected one problem report reference")
    try:
        print(json.dumps(locate(Path.home() / ".hermes/platforms/dots/history.db", sys.argv[1])))
    except (ValueError, AttributeError, sqlite3.Error):
        sys.exit("No unique private message available for this reference")
