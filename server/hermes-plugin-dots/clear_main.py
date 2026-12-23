"""Clear only the paired Menaka owner's main conversation."""
import sqlite3
import re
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
