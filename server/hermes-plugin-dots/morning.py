"""Private Menaka morning maintenance. No messages, account writes or transcript edits."""
import asyncio
import json
import logging
import re
import sqlite3
from contextlib import closing, nullcontext, suppress
from datetime import datetime, timedelta
from pathlib import Path

from . import topic_memory
from .clear_main import KEY
from .heartbeat import allowed
from .reminders import IST
from .reminder_voice import isolated_reply

log = logging.getLogger(__name__)
FILES = ("PROFILE.md", "CONTINUITY.md", "REFLECTION.md")
LIMIT = 49


def notes(home):
    result = {name: [] for name in FILES}
    if not home.exists():
        return result
    try:
        with topic_memory._directory(home, optional=True) as fd:
            if fd is not None:
                for name in FILES:
                    with suppress(FileNotFoundError):
                        result[name] = topic_memory._read(fd, name).decode().splitlines()
    except OSError as exc:
        raise ValueError("Unsafe or inaccessible note") from exc
    return result


def validate(data):
    if not isinstance(data, dict) or set(data) != set(FILES):
        raise ValueError("Missing notes")
    for lines in data.values():
        if not isinstance(lines, list) or len(lines) > LIMIT:
            raise ValueError("Note limit")
        for line in lines:
            if not isinstance(line, str) or not line.strip() or len(line) > 240 or not line.isprintable():
                raise ValueError("Invalid note")
    return data


def save(home, data):
    validate(data)
    notes(home)  # reject links before any writes
    with topic_memory._directory(home, create=True) as fd:
        for name, lines in data.items():
            topic_memory._write(fd, name, "".join(s.strip()+"\n" for s in lines).encode())


def _context(previous, messages, topics):
    """Send complete matching notes only. A clipped note cannot safely be rewritten."""
    def words(text):
        return set(re.findall(r"[^\W_]{2,}", text.casefold()))

    recent = words(" ".join(text for _, role, text in messages if role == "user"))
    active = words(" ".join(previous["CONTINUITY.md"]))
    keywords = {word for word in recent | active if len(word) >= 4}

    def score(path):
        name = words(path[:-3])
        return (len(name & recent), len(name & active), len(keywords & words(" ".join(topics[path]))))

    ranked = sorted(((score(path), path) for path in topics), reverse=True)[:64]
    shown, space = {}, 12000
    for rank, path in ranked:
        if not any(rank) or len(shown) == 4:
            break
        size = sum(map(len, topics[path]))
        if size <= space:
            shown[path] = topics[path]
            space -= size
    return [path for _, path in ranked], shown


def reflect(home, previous, messages, day, model, topics):
    prompt = Path(__file__).with_name("REFLECT.md").read_text()
    index, shown = _context(previous, messages, topics)
    payload = json.dumps(dict(today=day, previous=previous, messages=messages,
                              topic_index=index, topics=shown), ensure_ascii=False)
    raw = isolated_reply(prompt, payload, model, home / "codex/auth.json", max_chars=60000,
                         timeout=120, effort="low", tools_off=True, allow_links=True)
    result = json.loads(raw)
    changes = topic_memory.validate(result.pop("topics", {}) if isinstance(result, dict) else {})
    validate(result)
    if changes.keys() & (topics.keys() - shown.keys()):
        raise ValueError("Invalid or unseen topic change")
    # Carry changes only in this review's working copy until all batches succeed.
    for path, lines in changes.items():
        if lines == []:
            topics.pop(path, None)
        else:
            topics[path] = lines
    return result


def forget_through(db, seq):
    """Never replay pre-forget chat, including on a retry of an interrupted review."""
    db.execute("""INSERT INTO morning(id,day,reviewed) VALUES(1,'',?)
                  ON CONFLICT(id) DO UPDATE SET reviewed=max(coalesce(reviewed,0),excluded.reviewed)""", (seq,))


def _cursor(db):
    return db.execute("SELECT day,reviewed,reviewed_day FROM morning WHERE id=1").fetchone()


def binding(r):
    sid = r.runner.session_store.peek_session_id(KEY)
    if not sid:
        return None
    with closing(sqlite3.connect((r.home / "state.db").as_uri()+"?mode=ro", uri=True)) as db:
        row = db.execute("""SELECT json_extract(model_config,'$.codex_thread_id') FROM sessions
            WHERE id=? AND source='dots' AND chat_id='owner' AND session_key=? AND ended_at IS NULL""",
            (sid, KEY)).fetchone()
    return (sid, row[0]) if row and row[0] else None


def compact(session, thread, cold):
    try:
        # Resume explicitly. On failure never let ensure_started fall back to thread/start.
        if session.ensure_started() != thread:
            return False
        result = session.compact_thread(turn_timeout=180)
        return bool(result.compacted and not result.error and not result.interrupted)
    finally:
        if cold:
            session.close()
        else:
            # compact_thread leaves the interrupt flag set. Don't cancel the incoming chat.
            session._interrupt_event.clear()


class Morning:
    def __init__(self, r):
        self.r = r
        self.session = None
        self.idle = asyncio.Event()
        self.idle.set()
        r.db.execute("CREATE TABLE IF NOT EXISTS morning (id INTEGER PRIMARY KEY, day TEXT, reviewed INTEGER, reviewed_day TEXT)")
        if "reviewed_day" not in {row[1] for row in r.db.execute("PRAGMA table_info(morning)")}:
            r.db.execute("ALTER TABLE morning ADD COLUMN reviewed_day TEXT")

    async def yield_to_chat(self):
        if self.session:
            self.session.request_interrupt()
            await self.idle.wait()

    async def check(self, day):
        import yaml
        r = self.r
        saved = _cursor(r.db)
        if saved and (saved[0] or "") >= day:
            return True
        if r.busy():
            return False
        target = binding(r)
        if not target:
            return not r.runner.session_store.peek_session_id(KEY)
        sid, thread = target
        seq = r.hist.seq
        last = max(r.hist.reset_seq, (saved[1] or 0) if saved else 0)
        with topic_memory.locked(r.home) if (r.home / "memories").exists() else nullcontext():
            previous = notes(r.home)
            original = topic_memory.snapshot(r.home)
        topics = original.copy()
        updated = previous
        model = yaml.safe_load((r.home/"config.yaml").read_text())["model"]["default"]
        batch, size = [], 0
        for (raw,) in r.db.execute("SELECT data FROM events WHERE chat='owner' AND seq>? AND seq<=? ORDER BY seq", (last, seq)).fetchall():
            event = json.loads(raw)
            text = event.get("text") or event.get("transcript")
            if (event.get("type") != "message" or event.get("role") not in ("user","agent")
                    or not text or event.get("room") or event.get("speaker") or event.get("control")
                    or (event.get("reminder") and not event.get("personal_check"))
                    or text.startswith(("/drafts", "/habits"))):
                continue
            if batch and size + len(text) > 60000:
                updated = await asyncio.to_thread(reflect, r.home, updated, batch, day, model, topics)
                if r.hist.seq != seq or r.busy() or _cursor(r.db) != saved:
                    return False
                batch, size = [], 0
            batch.append([event.get("ts"),event["role"],text[:12000]])
            size += len(text)
        if batch or (any(previous.values()) and (not saved or saved[2] != day)):
            updated = await asyncio.to_thread(reflect, r.home, updated, batch, day, model, topics)
        if r.busy() or seq != r.hist.seq or binding(r) != target:
            return False
        with topic_memory.locked(r.home):
            if _cursor(r.db) != saved or notes(r.home) != previous or topic_memory.snapshot(r.home) != original:
                return False
            changes = {path: topics.get(path, []) for path in topics.keys() | original.keys()
                       if topics.get(path) != original.get(path)}
            if changes:
                if original.keys() - topics.keys():
                    topic_memory.rotate_epoch(r.home)
                topic_memory.apply(r.home, changes)
            if updated != previous:
                save(r.home, updated)
            # Persist review progress separately so interrupted compaction can retry alone.
            r.db.execute("INSERT OR REPLACE INTO morning (id,day,reviewed,reviewed_day) VALUES (1,?,?,?)",
                         (saved[0] if saved else "", seq, day))
        agent = r.runner._cached_agent_for(KEY, lockless_fallback=True)
        session = getattr(agent, "_codex_session", None)
        cold = session is None
        if cold:
            from agent.transports.codex_app_server_session import CodexAppServerSession
            session = CodexAppServerSession(cwd=str(r.home/"workspace"), codex_home=str(r.home/"codex"),
                codex_bin=str(Path.home()/".local/bin/codex"), model=model, resume_thread_id=thread)
        elif getattr(agent,"session_id",None) != sid or session._thread_id != thread or session._active_turn_id:
            return False
        self.idle.clear()
        self.session = session
        try:
            completed = await asyncio.to_thread(compact, session, thread, cold)
            if not completed:
                return False
            r.db.execute("UPDATE morning SET day=? WHERE id=1", (day,))
            log.info("Menaka morning notes saved and owner thread compacted")
            return True
        finally:
            self.session = None
            self.idle.set()

    async def run(self):
        while True:
            now = datetime.now(IST)
            start = now.replace(hour=6, minute=0, second=0, microsecond=0)
            if now < start:
                log.info("Menaka memory review and compaction scheduled for 06:00 IST")
                await asyncio.sleep((start-now).total_seconds())
                continue
            tomorrow = start + timedelta(days=1)
            # A late restart can catch up from the saved cursor. Completed days are cheap no-ops.
            if await asyncio.to_thread(allowed):
                try:
                    if not await self.check(now.date().isoformat()):
                        await asyncio.sleep(600)
                        continue
                except BlockingIOError:
                    # A brief backup lock may overlap a late start.
                    await asyncio.sleep(600)
                    continue
                except Exception as exc:
                    log.warning("Menaka morning maintenance deferred (%s)", type(exc).__name__)
                    if now.hour < 9:
                        await asyncio.sleep(600)
                        continue
            await asyncio.sleep(max(1, (tomorrow-datetime.now(IST)).total_seconds()))
