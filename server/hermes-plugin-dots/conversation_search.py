"""Search the verified sender’s own conversations."""
from contextlib import closing
import html
import json
from pathlib import Path
import re
import sqlite3

OWNER = "owner"


# Match NotificationCardText.kt, including legacy pushes without the fence.
_CARD_MARKUP = re.compile(
    r"(?im)(?:```|~~~)[ \t]*html\b|^[ \t>]*html-preview\b|<!doctype\b|<!--|"
    r"(?<!\w)</?[a-z][a-z0-9-]*(?=[\s>…]|/>|$)")


def _search_text(event):
    """Visible owner conversation only. Never send a stored reply fallback or raw card markup."""
    if (event.get("type") != "message" or event.get("role") not in ("user", "agent")
            or event.get("chat", OWNER) != OWNER or not event.get("id")
            or event.get("kind") not in (None, "text", "voice", "file") or not event.get("final", True)
            or any(event.get(k) for k in ("room", "speaker", "control", "hidden", "deleted"))
            or event["id"].startswith("review-")):
        return ""
    text = event.get("text") or ""
    if event.get("reply_to") and event["role"] == "user" and text.startswith("> "):
        text = text.partition("\n\n")[2]
    if event.get("kind") == "voice":
        text = event.get("transcript") or ""
    if event.get("kind") == "file":
        text = (event.get("name") or "File") + " " + text
    if event["role"] == "agent":
        if text.strip().startswith(("⚙", "⚡ Interrupting current task.", "Codex thread could not be resumed;")):
            return ""
        if _CARD_MARKUP.search(text):
            text = re.sub(r"(?is)<(style|script)\b[^>]*>.*?</\1\s*>|<!--.*?-->", " ", text)
            text = html.unescape(re.sub(r"(?i)<[^<>]+>|(?:```|~~~)(?:html(?:-preview)?)?", " ", text))
    return " ".join(text.split())


def _room_turns(db):
    # Exclude whole room turns, even the final answer without a speaker.
    return {row[0] for row in db.execute(
        """SELECT id FROM events WHERE chat=? AND json_array_length(data,'$.room')>0
           UNION SELECT json_extract(data,'$.turn') FROM events WHERE chat=? AND json_extract(data,'$.speaker') IS NOT NULL""",
        (OWNER, OWNER)) if row[0]}


def _app_messages(db):
    rooms = _room_turns(db)
    for (data,) in db.execute("SELECT data FROM events WHERE chat='owner' ORDER BY seq DESC"):
        event = json.loads(data)
        if event.get("turn") in rooms or event.get("internal"):
            continue
        text = _search_text(event)
        if text:
            yield dict(channel="app", id=event["id"], ts=(event.get("ts") or 0) / 1000,
                       role=event["role"], text=text, url="")


def _instagram_messages(db, role):
    rows = db.execute("""SELECT id, ts, direction, text, url FROM messages
                         WHERE role=? AND direction IN ('in','out')
                         ORDER BY ts DESC, rowid DESC""", (role,))
    for mid, ts, direction, text, url in rows:
        yield dict(channel="instagram", id=mid, ts=ts, role="user" if direction == "in" else "agent",
                   text=text or "", url=url or "")


def search(home: Path, query="", channel="both", limit=8, *, role=OWNER):
    """The gateway resolves role from the live turn, never from the query."""
    if (role not in (OWNER, "friend") or channel not in ("app", "instagram", "both") or not isinstance(query, str)
            or len(query) > 240 or type(limit) is not int or not 1 <= limit <= 20):
        return {"status": "invalid"}
    needle = query.strip().casefold()
    results = []
    sources = [("instagram", home / "instagram.db", lambda db: _instagram_messages(db, role))]
    if role == OWNER:
        sources.insert(0, ("app", home / "platforms/dots/history.db", _app_messages))
    for name, path, read in sources:
        if channel not in ("both", name) or not path.is_file():
            continue
        try:
            with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)) as db:
                count = 0
                for row in read(db):
                    pos = row["text"].casefold().find(needle)
                    if pos < 0 and needle not in row["url"].casefold():
                        continue
                    start = max(0, pos - 160)
                    row["text"] = row["text"][start:start + 800]
                    results.append(row)
                    count += 1
                    if count == limit:
                        break
        except (sqlite3.Error, ValueError, OSError):
            return {"status": "unavailable", "channel": name}
    results.sort(key=lambda row: row["ts"], reverse=True)
    return {"status": "ok", "messages": results[:limit]}
