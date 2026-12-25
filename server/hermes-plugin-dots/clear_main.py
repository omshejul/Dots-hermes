"""Clear only the paired Menaka owner's main conversation."""
from contextlib import closing
import json
import logging
from pathlib import Path
import re
import sqlite3
import time
import uuid
from . import topic_memory

KEY = "agent:main:dots:dm:owner"
log = logging.getLogger(__name__)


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
_ORIGIN = re.compile(r'"message_id": "([0-9a-f]{32})"')
_OWNER_ROWS = """FROM agent.messages m JOIN agent.sessions s ON s.id=m.session_id
                 WHERE s.source='dots' AND s.session_key=? AND s.chat_id='owner'"""


def _sources(mid, content):
    """The messages a user row in Hermes' transcript came from. Never judged by their words."""
    if mid is None:  # Hermes notes the id of each follow-up it adds to a running turn.
        return _ORIGIN.findall(content or "")
    # Only a private return may name its original request. Anything else could be quoting that text.
    linked = _ROOT.search(content or "") if mid.startswith("work-") else None
    return [linked[1] if linked else mid]


def _roots(db):
    """Which turns each message opened, which turn each follow-up joined, and which had private work return."""
    roots, joined, returned, turn = {}, {}, set(), (None, None)
    for row, sid, mid, content, kind in db.execute(
            f"SELECT m.id, m.session_id, m.platform_message_id, m.content, m.display_kind {_OWNER_ROWS} "
            "AND m.role='user' ORDER BY m.session_id, m.id", (KEY,)):
        sources = _sources(mid, content)
        if mid is not None:
            roots.setdefault(sources[0], []).append((sid, row))
            if mid.startswith("work-"):
                returned.add(sources[0])
        if mid is not None or kind is not None or turn[0] != sid:
            turn = sid, sources[0] if mid is not None else None
        elif turn[1]:
            joined.update(dict.fromkeys(sources, turn[1]))
    return roots, joined, returned


def exchange(db, roots, joined, returned, ids):
    """The exchanges containing ``ids``: their requests, every event in them, and each event's request.

    None when a message is missing, shared, or can't be matched to what Hermes stored. Never guess:
    a wrong match would delete something else, or leave this behind while saying it's gone.
    """
    events = [json.loads(data) for data, in db.execute("SELECT data FROM events WHERE chat='owner' ORDER BY seq")]
    owner, unclear, latest, stray = {}, set(), None, False
    for event in events:
        ident, text = event.get("id"), event.get("text") or event.get("transcript") or ""
        known = event.get("exchange") or event.get("turn")
        owner[ident] = owner.get(known, known) or ident  # A follow-up can have its own reply in the turn it joined.
        if event.get("type") != "message":
            continue
        if event.get("role") == "user":
            # Before ``exchange`` was recorded, only Hermes' note of its id shows which turn a follow-up joined.
            if not known and ident in joined:
                owner[ident] = owner.get(joined[ident], joined[ident])
            elif owner[ident] in roots:
                latest = owner[ident]
                if stray and not known:
                    unclear.add(ident)  # Perhaps the last photo of an album whose others aren't linked to it.
                stray = False
            elif not text.startswith("/") and not event.get("control"):
                unclear.add(ident)
                stray = event.get("kind") == "file" and not known
        elif owner[ident] == ident:
            if event.get("audio_call"):
                unclear.add(ident)
            elif event.get("ticket") or str(ident).startswith("review-") or text and db.execute(
                    f"SELECT 1 {_OWNER_ROWS} AND m.role='assistant' AND m.platform_message_id IS NULL AND m.content=?",
                    (KEY, text)).fetchone():
                # Part of some earlier request: the one before it, or one that was waiting for private work.
                unclear.update((ident, latest), (owner[turn] for turn in returned if turn in owner))
    if any(ident not in owner for ident in ids):
        return None
    wanted = {owner[ident] for ident in ids}
    found = [event for event in events if owner[event.get("id")] in wanted]
    if any(event.get("room") or event.get("speaker") or event.get("id") in unclear for event in found) or wanted & unclear:
        return None
    gone = {event.get("id") for event in found}
    for event in events:
        # A later reply that quotes this has to be found in Hermes, or the quote would stay there.
        if (event.get("id") not in gone and event.get("reply_to") in gone and event.get("role") == "user"
                and unquoted(event.get("text") or "") != (event.get("text") or "")
                and not _own(event, owner) & (roots.keys() | joined.keys())):
            return None
    return wanted, found, owner


def _own(event, owner):
    """The ids Hermes may know this message by. It knows an album, never steered into a turn, by its last photo."""
    return {event["id"], owner[event["id"]]} if event.get("kind") == "file" else {event["id"]}


def _context_rows(db, roots, wanted, found):
    """Rows from each request up to the next turn, plus every compaction copy of them."""
    rows = set()
    for sid, first in (row for ident in wanted | {event.get("id") for event in found} for row in roots.get(ident, ())):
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


def _unquote(db, found, owner):
    """Take copies of the forgotten messages out of later ones, keeping her own words. Returns the changed events."""
    ids, changed = {event.get("id") for event in found}, []
    for data, in db.execute("SELECT data FROM events WHERE chat='owner'").fetchall():
        event = json.loads(data)
        text = event.get("text") or ""
        if event.get("id") in ids or event.get("reply_to") not in ids or event.get("role") != "user":
            continue
        event.pop("reply_to")
        event["text"] = unquoted(text)
        db.execute("UPDATE events SET data=? WHERE seq=?", (json.dumps(event, ensure_ascii=False), event["seq"]))
        changed.append(event)
        # Only this reply's own rows and request, and only where its whole text stands alone. Private returns keep
        # the first 800 characters, and rows holding attachments store their text as JSON.
        swaps = {}
        for a, b in ((text, event["text"]), (text.strip(), event["text"].strip()), (text[:800], event["text"][:800])):
            swaps.update({a: b, **{json.dumps(a, ensure_ascii=x)[1:-1]: json.dumps(b, ensure_ascii=x)[1:-1] for x in (True, False)}})
        whole = re.compile(r'(?:(?<![^\n"])|(?<=\\n))(?:' + "|".join(map(re.escape, sorted(swaps, key=len, reverse=True)))
                           + r')(?=["\n]|\\n|$)')

        # ticket_context places the recovered URLs immediately after the owner turn.
        quoted = re.compile(r'(' + re.escape('{"owner_turn": ' + json.dumps(event["id"])) +
                            r'), "quoted_page_links_for_reference_only": \["[^"]*"(?:, "[^"]*")*\]')

        def change(value):
            return value and quoted.sub(r"\1", whole.sub(lambda match: swaps[match[0]], value))

        own = _own(event, owner)
        requests = set(own)
        for row, mid, *old in db.execute(f"SELECT m.id, m.platform_message_id, m.content, m.api_content {_OWNER_ROWS} "
                                         "AND m.role='user'", (KEY,)).fetchall():
            if own.intersection(_sources(mid, old[0])):
                requests.add(mid)
                db.execute("UPDATE agent.messages SET content=?, api_content=? WHERE id=?", (*map(change, old), row))
        _rewrite_requests(db, change, requests)
    for event in found:
        # Her next few requests carried a release announcement for reference, perhaps with earlier wording.
        row = db.execute("SELECT facts FROM release_receipts WHERE id=?", (event.get("id"),)).fetchone()
        if row and row[0]:
            copy = re.compile(re.escape(', "already_announced_for_reference_only": {"facts": ' + json.dumps(row[0]))
                              + r', "sent": "(?:[^"\\]|\\.)*"}')
            for mid, content, api in db.execute(f"SELECT m.id, m.content, m.api_content {_OWNER_ROWS} AND m.role='user'", (KEY,)).fetchall():
                new = [value and copy.sub("", value) for value in (content, api)]
                if new != [content, api]:
                    db.execute("UPDATE agent.messages SET content=?, api_content=? WHERE id=?", (*new, mid))
            _rewrite_requests(db, lambda value: copy.sub("", value))
    return changed


def unquoted(text):
    """The app puts a quoted message above her own words, for Hermes and older clients."""
    return text.partition("\n\n")[2] if text.startswith("> ") else text


_ADMITTED = """FROM agent.session_admissions WHERE target_session_id IN (
               SELECT id FROM agent.sessions WHERE source='dots' AND session_key=? AND chat_id='owner')"""


def _busy(db, turns):
    """Work that could still write, or answer, after the messages have gone."""
    marks = ",".join("?" * len(turns))
    if db.execute(f"SELECT 1 {_ADMITTED} AND status IN ('queued','started')", (KEY,)).fetchone():
        return True
    for table, column in (("compression_locks", "session_id"), ("session_turn_leases", "conversation_id")):
        if db.execute(f"SELECT 1 FROM agent.{table} WHERE expires_at>? AND {column} IN (SELECT id FROM agent.sessions "
                      "WHERE source='dots' AND session_key=? AND chat_id='owner')", (time.time(), KEY)).fetchone():
            return True
    return _has(db, "work_jobs") and db.execute(
        f"""SELECT 1 FROM work_jobs WHERE turn IN ({marks}) AND return_session IS NOT NULL
            AND state IN ('pending','ready') AND created>?""", (*turns, time.time() - 86400)).fetchone() is not None


def _has(db, table, schema="main"):
    return db.execute(f"SELECT 1 FROM {schema}.sqlite_master WHERE name=?", (table,)).fetchone() is not None


def _map(value, change):
    if isinstance(value, dict):
        return {key: _map(item, change) for key, item in value.items()}
    if isinstance(value, list):
        return [_map(item, change) for item in value]
    return change(value) if isinstance(value, str) else value


def _rewrite_requests(db, change, only=None):
    """Hermes also keeps each finished request as it was sent."""
    for admission, request, payload in db.execute(
            f"SELECT admission_id, request_id, payload_json {_ADMITTED} AND status='terminal'", (KEY,)).fetchall():
        old = json.loads(payload)
        if (only is None or request in only) and (new := _map(old, change)) != old:
            db.execute("UPDATE agent.session_admissions SET payload_json=? WHERE admission_id=?",
                       (json.dumps(new, ensure_ascii=False), admission))


def _retire(db, requests, replies):
    """Drop Hermes' own copies of these requests, results and replies, keeping the ids that stop a repeat.

    Returns references to the attachments they held in its shared store.
    """
    shared = []
    for request in requests:
        for admission, payload in db.execute(f"SELECT admission_id, payload_json {_ADMITTED} AND request_id=? AND status='terminal'",
                                             (KEY, request)).fetchall():
            payload = json.loads(payload)
            shared.extend((payload.get("native_text_v1") or {}).get("media") or [])
            db.execute("UPDATE agent.session_admissions SET payload_json='{}' WHERE admission_id=?", (admission,))
            db.execute("DELETE FROM agent.state_meta WHERE key=?", ("gateway.admission.result.v1." + admission,))
    # Every request also carried Menaka's previous message in its instructions. A finished one no longer needs them.
    db.execute(f"""UPDATE agent.session_admissions SET payload_json=json_remove(payload_json,'$.native_text_v1.event.channel_prompt')
                   WHERE admission_id IN (SELECT admission_id {_ADMITTED} AND status='terminal') AND json_valid(payload_json)""", (KEY,))
    if _has(db, "delivery_obligations", "agent"):
        from gateway.delivery_ledger import compute_obligation_id
        db.executemany("UPDATE agent.delivery_obligations SET content='' WHERE obligation_id=?",
                       [(compute_obligation_id(KEY, request, text),) for request in requests for text in replies])
    return shared


def _unpin(runner):
    """Background results reuse the instructions of her last message, which quote Menaka's message before it."""
    guide = Path(__file__).with_name("ROUTINES.md").read_text(encoding="utf-8")
    pin = runner.session_store.get_prompt_pin(KEY)
    if pin and pin["channel_prompt"] != guide:
        runner.session_store.set_prompt_pin(KEY, {**pin, "channel_prompt": guide})
    state = runner._peek_session_state(KEY)
    if state and state.conversation.channel_pin:
        state.conversation.channel_pin = (guide, state.conversation.channel_pin[1])
    return guide


def _owned_files(home, found):
    """Stored copies of these attachments, and Hermes' working copy of each. None if a folder isn't safe."""
    paths = set()
    for event in found:
        for field, folder in (("audio", "voice"), ("file", "files")):
            name = event.get(field)
            if not name or not re.fullmatch(r"[0-9a-f]{32}(?:[.][^/]*)?", name) or name[:32] != event.get("id"):
                continue
            path = home / "platforms" / "dots" / folder / name
            if path.parent.resolve() != path.parent:
                return None
            paths.add(path)
        cached = Path(str(event.get("cached") or ""))
        if event.get("role") == "user" and len(cached.parts) == 2 and ".." not in cached.parts:
            path = home / "cache" / cached
            if path.parent.resolve() != path.parent:
                return None
            paths.add(path)
    return paths


def forget(runner, home, history, ids, confirm=None):
    """Preview, then remove, whole exchanges from chat, search and Menaka's working context.

    Returns the result, every affected sequence, how many of those are messages, and surviving
    messages that quoted them. ``confirm`` is the exact list of sequences she was shown. Saved notes,
    reminders and earlier summaries stay. Call only while the owner conversation is idle, without
    yielding to the event loop.
    """
    if (not isinstance(ids, list) or not 1 <= len(ids) <= 50
            or not all(isinstance(i, str) and 0 < len(i) <= 128 for i in ids)):
        return "invalid", [], 0, []
    if runner._is_session_running(KEY):
        return "busy", [], 0, []
    store = runner._session_db
    if store is None or store.scope.profile_dir != home:
        return "unavailable", [], 0, []
    trash = home / "platforms" / "dots" / "forgotten"
    moved = []
    # One transaction over both databases, so chat and context can't disagree.
    with closing(sqlite3.connect(history.path, timeout=2, isolation_level=None, uri=True)) as db:
        try:
            db.execute("ATTACH DATABASE ? AS agent", ((home / "state.db").as_uri() + "?mode=rw",))
            if confirm is not None:
                # Hermes' store needs its own turn, and would wait far longer for a busy database. Harmless if the rest fails.
                db.execute("BEGIN IMMEDIATE")
                db.execute("ROLLBACK")
                guide = _unpin(runner)
            db.execute("BEGIN" if confirm is None else "BEGIN IMMEDIATE")
            roots, joined, returned = _roots(db)
            match = exchange(db, roots, joined, returned, ids)
            if match is None:
                return "unsupported", [], 0, []
            wanted, found, owner = match
            seqs = [event["seq"] for event in found]
            count = sum(event.get("type") == "message" for event in found)
            if _busy(db, [*wanted, *("resume:" + ident for ident in wanted)]):
                return "busy", [], 0, []
            if confirm is None:
                return "preview", seqs, count, []
            if confirm != seqs:
                return "changed", seqs, count, []
            files = _owned_files(home, found)
            if files is None:
                return "protected", [], 0, []
            runner._evict_cached_agent(KEY, commit_memory=False)
            db.execute("""UPDATE agent.gateway_routing SET entry_json=json_set(entry_json,'$.prompt_pin.channel_prompt',?)
                          WHERE session_key=? AND json_extract(entry_json,'$.prompt_pin') IS NOT NULL""", (guide, KEY))
            changed = _unquote(db, found, owner)
            rows = [(row,) for row in _context_rows(db, roots, wanted, found)]
            gone = [db.execute("SELECT role, content, platform_message_id FROM agent.messages WHERE id=?", row).fetchone() for row in rows]
            shared = _retire(db, {event["id"] for event in found} | {mid for _, _, mid in gone if mid},
                                     {text for role, text, _ in gone if role == "assistant" and text}
                                     | {event["text"] for event in found if event.get("role") == "agent" and event.get("text")})
            # Hermes shows inactive rows beside a search result, so hiding them isn't enough.
            db.executemany("DELETE FROM agent.messages WHERE id=?", rows)
            # The model keeps its own copy. Every owner session starts again from the remaining chat.
            db.execute("""UPDATE agent.sessions SET transcript_revision=transcript_revision+1,
                          message_count=(SELECT count(*) FROM agent.messages m WHERE m.session_id=agent.sessions.id AND m.active=1),
                          model_config=CASE WHEN json_valid(model_config) THEN json_remove(model_config,'$.codex_thread_id')
                                       ELSE model_config END
                          WHERE source='dots' AND session_key=? AND chat_id='owner'""", (KEY,))
            boundary = history.forget(db, found)
            # Set the files aside first. They come back if anything fails before the commit.
            trash.mkdir(mode=0o700, exist_ok=True)
            for path in files:
                if path.is_file() and not path.is_symlink():
                    moved.append((path.rename(trash / uuid.uuid4().hex), path))
            db.execute("COMMIT")
        except BaseException as exc:
            if db.in_transaction:
                db.execute("ROLLBACK")
            for aside, path in moved:
                aside.rename(path)
            if isinstance(exc, sqlite3.OperationalError) and "locked" in str(exc):
                return "busy", [], 0, []
            raise
        finally:
            if db.in_transaction:
                db.execute("ROLLBACK")
    history.seq = boundary
    # The messages have gone, so nothing below may report otherwise. The next one empties what's left here.
    try:
        for path in trash.iterdir():
            path.unlink(missing_ok=True)
    except OSError as exc:
        log.warning("Could not empty the forgotten folder (%s)", type(exc).__name__)
    if shared:
        from gateway.session_ingress_media import release_unheld_media
        try:
            release_unheld_media(store, shared)
        except Exception as exc:  # Hermes' own cleanup can still collect this.
            log.warning("Could not release a cached attachment (%s)", type(exc).__name__)
    return "ok", seqs, count, changed
