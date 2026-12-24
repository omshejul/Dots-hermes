"""Clear only the paired Menaka owner's main conversation."""
import sqlite3
import time
import re
from contextlib import closing
import json
from . import topic_memory

KEY = "agent:main:dots:dm:owner"


def clear_main(runner, home, history, frame):
    mode = frame.get("mode")
    if mode not in ("history", "fresh") or not frame.get("ref"):
        return "invalid"
    if frame.get("seq") != history.seq:
        return "changed"
    if runner._is_session_running(KEY):
        return "busy"

    # Do not follow links to the user's shared Codex/T3 memory.
    memories = home / "memories"
    files = [memories / name for name in ("CONTINUITY.md", "REFLECTION.md")]
    if mode == "fresh":
        files.extend(memories / name for name in ("USER.md", "MEMORY.md", "PROFILE.md"))
    if memories.is_symlink() or any(p.is_symlink() or (p.exists() and (
            not p.is_file() or p.stat().st_nlink != 1)) for p in files):
        return "protected"

    try:
        with topic_memory.locked(home):
            topic_memory.snapshot(home)  # Detect unsafe entries before deleting any sessions.
            return _clear_owner(runner, home, history, mode, files)
    except BlockingIOError:
        return "busy"
    except (ValueError, OSError):
        return "protected"


def _clear_owner(runner, home, history, mode, files):
    # Snapshot only owner sessions before rotating. Never enumerate by display name.
    db = runner._session_db
    store = runner.session_store
    if db is None or db.scope.profile_dir != home:
        return "unavailable"
    with sqlite3.connect((home / "state.db").as_uri() + "?mode=ro", uri=True) as con:
        ids = [r[0] for r in con.execute(
            "SELECT id FROM sessions WHERE source='dots' AND session_key=? AND chat_id='owner' ORDER BY started_at DESC",
            (KEY,))]
    old = store.peek_session_id(KEY)
    if old and old not in ids:
        return "unavailable"
    runner._evict_cached_agent(KEY, commit_memory=False)
    if old:
        new = store.reset_session(KEY)
        if not new or new.session_id in ids:
            return "unavailable"
    from gateway.session_ingress_media import native_inputs_root
    from session_retention import after_sessions_removed
    for sid in ids:
        if db.sessions.get(sid) is None:
            continue
        removed = db.sessions.delete(sid, refuse_guarded=True, media_root=str(native_inputs_root()))
        if not removed:
            return "busy"
        after_sessions_removed(db, home, removed, reason="delete", primary=sid, sessions_dir=home / "sessions")
    # Remove only UUID-named copies owned by this chat, never originals.
    for (data,) in history._db.execute("SELECT data FROM events WHERE chat='owner'"):
        event = json.loads(data)
        for field, folder in (("audio", "voice"), ("file", "files")):
            name = event.get(field)
            if not name or not re.fullmatch(r"[0-9a-f]{32}(?:[.][^/]*)?", name) or name[:32] != event.get("id"):
                continue
            directory = home / "platforms" / "dots" / folder
            if directory.resolve() != directory:
                return "protected"
            (directory / name).unlink(missing_ok=True)
    topic_memory.clear(home)
    for path in files:
        path.unlink(missing_ok=True)
    history.clear_owner(fresh=mode == "fresh")
    return "ok"


# -- Forget selected exchanges ----------------------------------------------------------------------

_ROOT = re.compile(r'"owner_turn": "([0-9a-f]{32})"')
_OWNER_ROWS = """FROM agent.messages m JOIN agent.sessions s ON s.id=m.session_id
                 WHERE s.source='dots' AND s.session_key=? AND s.chat_id='owner'"""


def _roots(db):
    """Turns in Hermes' transcript: request id -> the user rows opening it, including private work returns."""
    roots = {}
    for row, sid, mid, content in db.execute(
            f"SELECT m.id, m.session_id, m.platform_message_id, m.content {_OWNER_ROWS} "
            "AND m.role='user' AND m.platform_message_id IS NOT NULL", (KEY,)):
        # Only a return may name its original request. Anything else could be quoting that text.
        linked = _ROOT.search(content or "") if mid.startswith("work-") else None
        roots.setdefault(linked[1] if linked else mid, []).append((sid, row))
    return roots


def exchange(db, roots, ids):
    """Every owner event in the exchanges containing ``ids``. None for a missing or unsupported message."""
    events = [json.loads(data) for data, in db.execute("SELECT data FROM events WHERE chat='owner' ORDER BY seq")]
    owner, current = {}, None
    for event in events:
        ident = event.get("id")
        known = event.get("exchange") or event.get("turn")
        known = owner.get(known, known)  # A follow-up can have its own reply inside the turn it joined.
        if event.get("role") != "user" or event.get("type") != "message":
            # Tickets from before ``exchange`` was recorded follow the request they answered.
            owner[ident] = known or (current if event.get("ticket") else None) or ident
            continue
        # So do follow-ups from then. They joined the running turn and have no row of their own.
        joined = (current in roots and ident not in roots and not (event.get("text") or "").startswith("/")
                  and event.get("kind") in (None, "text", "voice", "file") and not event.get("control"))
        owner[ident] = known or (current if joined else ident)
        current = owner[ident]
    if any(ident not in owner for ident in ids):
        return None
    wanted = {owner[ident] for ident in ids}
    found = [event for event in events if owner[event.get("id")] in wanted]
    # A room belongs to other people too. A call's transcript has no link to its summary.
    return None if any(event.get("room") or event.get("speaker") or event.get("audio_call")
                       for event in found) else (wanted, found)


def _context_rows(db, roots, wanted, found):
    """Rows from each request up to the next turn, plus every compaction copy of them."""
    rows = set()
    for sid, first in (row for ident in wanted for row in roots.get(ident, ())):
        # A follow-up that joined the turn has its own user row, but no message id.
        end = db.execute("""SELECT min(id) FROM agent.messages WHERE session_id=? AND role='user' AND id>?
                            AND (platform_message_id IS NOT NULL OR display_kind IS NOT NULL)""",
                         (sid, first)).fetchone()[0]
        # An announcement in the same stretch has its own message id and isn't part of this exchange.
        rows.update(row for row, in db.execute(
            """SELECT id FROM agent.messages WHERE session_id=? AND id>=? AND (? IS NULL OR id<?)
               AND (id=? OR platform_message_id IS NULL) AND coalesce(_compressed_summary,0)=0""",
            (sid, first, end, end, first)))
    for event in found:
        rows.update(row for row, in db.execute(
            f"SELECT m.id {_OWNER_ROWS} AND m.platform_message_id=?", (KEY, event.get("id"))))
    uids = {uid for row in rows for uid, in db.execute("SELECT message_uid FROM agent.messages WHERE id=?", (row,)) if uid}
    for uid in uids:
        rows.update(row for row, in db.execute(f"SELECT m.id {_OWNER_ROWS} AND m.message_uid=?", (KEY, uid)))
    return rows


def _unquote(db, roots, found):
    """Take copies of the forgotten messages out of later ones, keeping her own words there."""
    ids = {event.get("id") for event in found}
    texts = [" ".join((event.get("text") or event.get("transcript") or "").split()) for event in found]

    def replace(rows, old, new):
        # Rows holding attachments store their text as JSON.
        for a, b in {(old, new), *((json.dumps(old, ensure_ascii=x)[1:-1], json.dumps(new, ensure_ascii=x)[1:-1])
                                    for x in (True, False))}:
            db.executemany("UPDATE agent.messages SET content=replace(content,?,?), api_content=replace(api_content,?,?) "
                           "WHERE id=? AND (instr(content,?) OR instr(api_content,?))",
                           [(a, b, a, b, row, a, a) for row in rows])

    for data, in db.execute("SELECT data FROM events WHERE chat='owner'").fetchall():
        event = json.loads(data)
        text = event.get("text") or ""
        if event.get("id") in ids or event.get("role") != "user" or not text.startswith("> "):
            continue
        quote, _, rest = text.partition("\n\n")
        shown = quote[2:].rstrip("…")
        linked = event.get("reply_to")
        if linked in ids or not linked and shown and any(source.startswith(shown) for source in texts):
            replace(_context_rows(db, roots, {event.get("exchange") or event["id"]}, []), text, rest)
            event.update(text=rest)
            event.pop("reply_to", None)
            db.execute("UPDATE events SET data=? WHERE seq=?", (json.dumps(event, ensure_ascii=False), event["seq"]))
    for event in found:
        # Her next few requests carried a release announcement for reference.
        row = db.execute("SELECT facts FROM release_receipts WHERE id=?", (event.get("id"),)).fetchone()
        if row and row[0]:
            copy = ', "already_announced_for_reference_only": ' + json.dumps(dict(facts=row[0], sent=event["text"]))
            replace([r for r, in db.execute(f"SELECT m.id {_OWNER_ROWS}", (KEY,))], copy, "")


def _owned_files(home, db, found):
    """Stored copies of these attachments, plus Hermes' cached duplicates. None if a folder isn't safe."""
    platform = home / "platforms" / "dots"
    paths, sizes = [], {}
    for event in found:
        for field, folder in (("audio", "voice"), ("file", "files")):
            name = event.get(field)
            if not name or not re.fullmatch(r"[0-9a-f]{32}(?:[.][^/]*)?", name) or name[:32] != event.get("id"):
                continue
            path = platform / folder / name
            if path.parent.resolve() != path.parent:
                return None
            if path.is_file() and not path.is_symlink():
                paths.append(path)
                if field == "file" and event.get("role") == "user":
                    sizes.setdefault(path.stat().st_size, set()).add(path.read_bytes())
    # The same picture may have been sent twice. Leave the copy another message still uses.
    gone = {event["seq"] for event in found}
    for seq, name in db.execute("SELECT seq, json_extract(data,'$.file') FROM events WHERE json_extract(data,'$.file') IS NOT NULL"):
        path = platform / "files" / name
        if seq not in gone and path.is_file() and path.stat().st_size in sizes:
            sizes[path.stat().st_size].discard(path.read_bytes())
    for folder in ("images", "documents", "videos", "audio"):
        directory = home / "cache" / folder
        if directory.is_dir() and directory.resolve() == directory:
            paths.extend(path for path in directory.iterdir() if path.is_file() and not path.is_symlink()
                         and path.stat().st_size in sizes and path.read_bytes() in sizes[path.stat().st_size])
    return paths


def forget(runner, home, history, ids, confirm=None):
    """Preview, then remove, whole exchanges from chat, search and Menaka's working context.

    Returns the result, every affected sequence and how many of those are messages.
    ``confirm`` is the exact list of sequences she was shown. Saved notes, reminders and earlier
    summaries stay. Call only while the owner conversation is idle, without yielding to the event loop.
    """
    if (not isinstance(ids, list) or not 1 <= len(ids) <= 50
            or not all(isinstance(i, str) and 0 < len(i) <= 128 for i in ids)):
        return "invalid", [], 0
    if runner._is_session_running(KEY):
        return "busy", [], 0
    store = runner._session_db
    if store is None or store.scope.profile_dir != home:
        return "unavailable", [], 0
    # One transaction over both databases, so chat and context can't disagree.
    with closing(sqlite3.connect(history.path, timeout=2, isolation_level=None, uri=True)) as db:
        db.execute("ATTACH DATABASE ? AS agent", ((home / "state.db").as_uri() + "?mode=rw",))
        db.execute("BEGIN IMMEDIATE")
        try:
            roots = _roots(db)
            match = exchange(db, roots, ids)
            if match is None:
                return "unsupported", [], 0
            wanted, found = match
            seqs = [event["seq"] for event in found]
            count = sum(event.get("type") == "message" for event in found)
            turns = [*wanted, *("resume:" + ident for ident in wanted)]
            marks = ",".join("?" * len(turns))
            jobs = db.execute("SELECT 1 FROM main.sqlite_master WHERE name='work_jobs'").fetchone()
            # Its private lookup would answer a request that no longer exists.
            if jobs and db.execute(
                    f"""SELECT 1 FROM work_jobs WHERE turn IN ({marks}) AND return_session IS NOT NULL
                        AND state IN ('pending','ready') AND created>?""", (*turns, time.time() - 86400)).fetchone():
                return "busy", [], 0
            if confirm is None:
                return "preview", seqs, count
            if confirm != seqs:
                return "changed", seqs, count
            files = _owned_files(home, db, found)
            if files is None:
                return "protected", [], 0
            runner._evict_cached_agent(KEY, commit_memory=False)
            _unquote(db, roots, found)
            rows = [(row,) for row in _context_rows(db, roots, wanted, found)]
            # Hermes shows inactive rows beside a search result, so hiding them isn't enough.
            db.executemany("DELETE FROM agent.messages WHERE id=?", rows)
            # The model keeps its own copy. Every owner session starts again from the remaining chat.
            db.execute("""UPDATE agent.sessions SET transcript_revision=transcript_revision+1,
                          message_count=(SELECT count(*) FROM agent.messages m WHERE m.session_id=agent.sessions.id AND m.active=1),
                          model_config=CASE WHEN json_valid(model_config) THEN json_remove(model_config,'$.codex_thread_id')
                                       ELSE model_config END
                          WHERE source='dots' AND session_key=? AND chat_id='owner'""", (KEY,))
            if jobs:
                db.execute(f"UPDATE work_jobs SET state='cancelled',return_session=NULL WHERE turn IN ({marks}) "
                           "AND state='unconfirmed'", turns)
            boundary = history.forget(db, found)
            for path in files:
                path.unlink(missing_ok=True)
            db.execute("COMMIT")
        finally:
            if db.in_transaction:
                db.execute("ROLLBACK")
    history.seq = boundary
    return "ok", seqs, count
