"""Clear only the paired Menaka owner's main conversation."""
from contextlib import closing
import json
import re
import sqlite3
import time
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


def _remove_files(home, events):
    """Remove only UUID-named copies owned by these events, never originals."""
    for event in events:
        for field, folder in (("audio", "voice"), ("file", "files")):
            name = event.get(field)
            if not name or not re.fullmatch(r"[0-9a-f]{32}(?:[.][^/]*)?", name) or name[:32] != event.get("id"):
                continue
            directory = home / "platforms" / "dots" / folder
            if directory.resolve() != directory:
                return False
            (directory / name).unlink(missing_ok=True)
    return True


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
    events = [json.loads(data) for data, in history._db.execute("SELECT data FROM events WHERE chat='owner'")]
    if not _remove_files(home, events):
        return "protected"
    topic_memory.clear(home)
    for path in files:
        path.unlink(missing_ok=True)
    history.clear_owner(fresh=mode == "fresh")
    return "ok"


# -- Forget selected exchanges ----------------------------------------------------------------------

_ROOT = re.compile(r'"owner_turn": "([0-9a-f]{32})"')
_WAITING = "('pending','ready','unconfirmed')"


def _roots(state):
    """Owner requests in Hermes' transcript: request id -> its user rows, including later work returns."""
    roots = {}
    for row, sid, mid, content in state.execute(
            """SELECT m.id, m.session_id, m.platform_message_id, m.content FROM messages m
               JOIN sessions s ON s.id=m.session_id
               WHERE m.role='user' AND s.source='dots' AND s.session_key=? AND s.chat_id='owner'""", (KEY,)):
        linked = _ROOT.search(content) if isinstance(content, str) else None
        for ident in {mid, linked and linked[1]} - {None}:
            roots.setdefault(ident, []).append((sid, row))
    return roots


def exchange(db, roots, ids):
    """Every owner event in the exchanges containing ``ids``. None for a missing or shared-room message."""
    events = [json.loads(data) for data, in db.execute("SELECT data FROM events WHERE chat='owner' ORDER BY seq")]
    last_reply = {}
    for event in events:
        if event.get("turn"):
            last_reply[event["turn"]] = event["seq"]
    owner, current = {}, None
    for event in events:
        ident = event.get("id")
        if event.get("role") != "user" or event.get("type") != "message":
            owner[ident] = event.get("turn") or ident
            continue
        text = event.get("text") or ""
        # A follow-up sent during a reply joins that turn and never gets a row of its own.
        joined = (current and ident not in roots and ident not in last_reply and not text.startswith("/")
                  and event.get("kind") in (None, "text", "voice", "file") and not event.get("control")
                  and last_reply.get(current, 0) > event["seq"])
        owner[ident] = current if joined else ident
        if not joined:
            current = ident
    if any(ident not in owner for ident in ids):
        return None
    wanted = {owner[ident] for ident in ids}
    found = [event for event in events if owner[event.get("id")] in wanted]
    return None if any(event.get("room") or event.get("speaker") for event in found) else (wanted, found)


def _context_rows(state, roots, wanted, found):
    """Rows from each request up to the next one, plus every compaction copy of them."""
    rows = set()
    for sid, first in (row for ident in wanted for row in roots.get(ident, ())):
        end = state.execute("SELECT min(id) FROM messages WHERE session_id=? AND role='user' AND id>?",
                            (sid, first)).fetchone()[0]
        # An announcement in the same stretch has its own message id and isn't part of this exchange.
        rows.update(row for row, in state.execute(
            """SELECT id FROM messages WHERE session_id=? AND id>=? AND (? IS NULL OR id<?)
               AND (id=? OR platform_message_id IS NULL) AND coalesce(_compressed_summary,0)=0""", (sid, first, end, end, first)))
    for event in found:
        rows.update(row for row, in state.execute(
            """SELECT m.id FROM messages m JOIN sessions s ON s.id=m.session_id
               WHERE m.platform_message_id=? AND s.session_key=? AND s.chat_id='owner'""", (event.get("id"), KEY)))
    uids = {uid for row in rows for uid, in state.execute("SELECT message_uid FROM messages WHERE id=?", (row,)) if uid}
    for uid in uids:
        rows.update(row for row, in state.execute(
            """SELECT m.id FROM messages m JOIN sessions s ON s.id=m.session_id
               WHERE m.message_uid=? AND s.session_key=? AND s.chat_id='owner'""", (uid, KEY)))
    return rows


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
    db = history._db
    with closing(sqlite3.connect(home / "state.db", timeout=2, isolation_level=None)) as state:
        roots = _roots(state)
        match = exchange(db, roots, ids)
        if match is None:
            return "unsupported", [], 0
        wanted, found = match
        seqs = [event["seq"] for event in found]
        count = sum(event.get("type") == "message" for event in found)
        turns = [*wanted, *("resume:" + ident for ident in wanted)]
        marks = ",".join("?" * len(turns))
        # Its private lookup would answer a request that no longer exists.
        if db.execute("SELECT 1 FROM sqlite_master WHERE name='work_jobs'").fetchone() and db.execute(
                f"""SELECT 1 FROM work_jobs WHERE turn IN ({marks}) AND return_session IS NOT NULL
                    AND state IN {_WAITING} AND created>?""", (*turns, time.time() - 86400)).fetchone():
            return "busy", [], 0
        if confirm is None:
            return "preview", seqs, count
        if confirm != seqs:
            return "changed", seqs, count
        # Context goes first. If a later step fails the chat remains and the same request can be repeated.
        runner._evict_cached_agent(KEY, commit_memory=False)
        state.execute("BEGIN IMMEDIATE")
        try:
            rows = _context_rows(state, roots, wanted, found)
            # Hermes still searches compacted rows. Clear both flags, as its own undo does.
            state.executemany("UPDATE messages SET active=0, compacted=0 WHERE id=?", [(row,) for row in rows])
            state.execute("COMMIT")
        except BaseException:
            state.execute("ROLLBACK")
            raise
    # The model keeps its own copy of the conversation. The next turn starts from the remaining chat.
    session = runner.session_store.peek_session_id(KEY)
    if session:
        store.sessions.patch_model_config(session, {"codex_thread_id": None})
    if not _remove_files(home, found):
        return "protected", [], 0
    history.forget(found)
    return "ok", seqs, count
