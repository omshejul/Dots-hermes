"""Integration smoke test. Run as a module in a disposable Hermes profile only."""
import asyncio
import hashlib
import os
from pathlib import Path
from types import SimpleNamespace as NS
from unittest.mock import AsyncMock, Mock, patch


def main():
    home = Path(os.environ["HERMES_HOME"])
    assert home.parent.name.startswith("clear.") and not home.exists()
    home.mkdir()
    from gateway.config import GatewayConfig, Platform
    from gateway.session import SessionSource, SessionStore
    from hermes_constants import get_hermes_home
    from .adapter import DotsAdapter, _History, _refresh_owner_guide
    from .clear_main import KEY
    assert home == get_hermes_home()
    platform = Platform._add_pseudo_member("dots")
    store = SessionStore(home / "sessions", GatewayConfig())
    src = SessionSource(platform=platform, chat_id="owner", user_id="owner")
    entry = store.get_or_create_session(src)
    assert entry.session_key == KEY
    db = store._scoped_persistence()
    from persistence.conversation.messages import NewMessage
    db.messages.append(entry.session_id, NewMessage(role="user",content="example"))
    other = store.get_or_create_session(SessionSource(platform=platform, chat_id="another", user_id="owner"))
    runner = NS(_session_db=db, session_store=store, _is_session_running=Mock(return_value=False),
                _session_key_for_source=store._generate_session_key, _evict_cached_agent=Mock(),
                _peek_session_state=Mock(return_value=None))
    # A guide update changes only the owner model binding, once per revision.
    for sid in (entry.session_id, other.session_id):
        db.sessions.patch_model_config(sid, {"codex_thread_id": "old", "other_setting": "keep"})
    runner._is_session_running.return_value = True
    _refresh_owner_guide(runner, home)
    runner._is_session_running.return_value = False
    _refresh_owner_guide(runner, home / "other")
    assert db.sessions.get(entry.session_id).model_config["codex_thread_id"] == "old"
    _refresh_owner_guide(runner, home)
    row = db.sessions.get(entry.session_id)
    guide = Path(__file__).with_name("ROUTINES.md").read_bytes()
    assert row.model_config["menaka_guide"] == hashlib.sha256(guide).hexdigest()
    assert "codex_thread_id" not in row.model_config and row.model_config["other_setting"] == "keep"
    assert row.message_count == 1 and store.peek_session_id(KEY) == entry.session_id
    assert db.sessions.get(other.session_id).model_config["codex_thread_id"] == "old"
    db.sessions.patch_model_config(entry.session_id, {"codex_thread_id": "current"})
    _refresh_owner_guide(runner, home)
    assert db.sessions.get(entry.session_id).model_config["codex_thread_id"] == "current"
    hist = _History(home / "test.db")
    hist.add({"id":"keep","chat":"another"})
    hist.add({"id":"delete","chat":"owner"})
    audio = home / "platforms" / "dots" / "voice" / ("a"*32 + ".m4a")
    audio.parent.mkdir(parents=True, exist_ok=True)
    audio.write_bytes(b"mock")
    hist.add({"id":"a"*32, "audio":audio.name})
    folder = home / "memories"
    folder.mkdir(exist_ok=True)
    memory = folder / "USER.md"
    memory.write_text("saved")
    for name in ("PROFILE.md", "CONTINUITY.md", "REFLECTION.md"):
        (folder/name).write_text("saved")
    ws = object()
    adapter = NS(_history=hist, _agent_name="Menaka", _clients={ws:{"web":None}},
                 _activity_of=lambda _: "idle", _source=lambda _: src, _push=AsyncMock(), _end_work=Mock())
    from . import initiative
    initiative.init(hist._db)
    initiative.command(hist._db, "/habits on", hist.seq)
    prompt = DotsAdapter._channel_prompt(NS(reminders=NS(home=home, db=hist._db, last_prompt=lambda: "")), "owner")
    assert prompt.startswith(guide.decode("utf-8"))
    assert "phone_reminder" in prompt and "Return only compact JSON" not in prompt
    from .place_bridge import PlaceBridge
    items = [dict(id=str(i), period=1, title="untrusted title", next_ms=i*3600000) for i in range(3)]
    stub = NS(reminders=NS(busy=lambda:False, profile=lambda:dict(items=items)),
              morning=NS(idle=NS(is_set=lambda:True)), _source=lambda _:src,
              _channel_prompt=lambda _:prompt, handle_message=AsyncMock())
    bridge = PlaceBridge(stub)
    for ids in [["0"], ["0","1","2"]]:
        assert asyncio.run(bridge.call(dict(tool="alarm_notice", ids=ids)))["status"] == "submitted"
        event = stub.handle_message.call_args.args[0]
        assert event.internal and event.user_name == "System" and not event.allow_gateway_control
        assert event.text.count('"daily"') == len(ids) and "untrusted title" not in event.text
    assert asyncio.run(bridge.call(dict(tool="alarm_notice", ids=["missing"])))["status"] == "unverified"
    assert stub.handle_message.await_count == 2
    # Exercise actual Hermes persistence in a disposable profile. Never contact a model or phone.
    from .adapter import _announce, ticket_context
    from .reminders import Reminders
    import sqlite3
    release = NS(_history=hist, _push=AsyncMock(), _notify=Mock(), _rooms={}, places=NS(review=None),
                 morning=NS(idle=NS(is_set=lambda: True)), _activity_of=lambda _: "idle")
    release.reminders = Reminders(release, runner, home)
    body = dict(release="example", context="Fictional quiet bell", text="Try the new bell 🔔")
    with patch(f"{__package__}.adapter._release_reply", return_value=body["text"]) as generate:
        status, mid = asyncio.run(_announce(release.reminders, body))
        assert status == "sent" and hist.get(mid)["text"] == body["text"]
        assert asyncio.run(_announce(release.reminders, body)) == ("already_sent", mid)
        generate.assert_called_once()
    with sqlite3.connect((home/"state.db").as_uri()+"?mode=ro", uri=True) as read:
        assert read.execute("SELECT session_id,role,content FROM messages WHERE platform_message_id=?",
                            (mid,)).fetchall() == [(entry.session_id, "assistant", body["text"])]
    assert body["context"] not in str(release._push.await_args)
    incoming = hist.add(dict(id="example-question", role="user", type="message", text="How?"))
    assert body["context"] in ticket_context(release, incoming)
    def send(mode, seq=None):
        frame = dict(type="clear_main", ref="example", seq=hist.seq if seq is None else seq, mode=mode)
        with patch("gateway.run._gateway_runner_ref",return_value=runner):
            asyncio.run(DotsAdapter._on_frame(adapter, frame, ws))
        return adapter._push.call_args.args[0]["result"]
    assert send("other") == "invalid"
    assert send("fresh",0) == "changed"
    runner._is_session_running.return_value = True
    assert send("fresh") == "busy"
    runner._is_session_running.return_value = False
    shared = home / "shared"
    shared.write_text("keep")
    from . import topic_memory
    with topic_memory.locked(home):
        topic_memory.rotate_epoch(home)
        topic_memory.apply(home, {"plans/exhibit.md": ["A fictional idea"]})
    epoch = folder / ".forget-epoch"
    before = epoch.read_bytes()
    unexpected = folder / "topics/other.md"
    unexpected.symlink_to(shared)
    assert send("history") == "protected"
    assert hist.get("delete") and epoch.read_bytes() == before and shared.read_text() == "keep"
    unexpected.unlink()
    notes = folder / "MEMORY.md"
    notes.symlink_to(shared)
    assert send("fresh") == "protected"
    assert hist.get("delete") and memory.exists()
    adapter._end_work.assert_not_called()
    assert send("history") == "ok"
    assert not (folder / "topics").exists() and epoch.read_bytes() != before
    adapter._end_work.assert_called_once_with()
    assert not hist._db.execute("SELECT * FROM habit_consent").fetchall()
    assert not audio.exists()
    assert not (folder/"CONTINUITY.md").exists() and not (folder/"REFLECTION.md").exists()
    assert (folder/"PROFILE.md").exists()
    assert hist._db.execute("SELECT facts FROM release_receipts").fetchall() == [(None,)]
    assert not hist.get("delete") and hist.get("keep") and memory.read_text() == "saved"
    assert not db.sessions.get(entry.session_id) and db.sessions.get(other.session_id)
    assert store.peek_session_id(KEY) != entry.session_id
    notes.unlink()
    notes.write_text("notes")
    with topic_memory.locked(home):
        topic_memory.apply(home, {"work/launch.md": ["A fictional decision"]})
    before = epoch.read_bytes()
    hist.add({"id":"later"})
    assert send("fresh") == "ok"
    assert not (folder / "topics").exists() and epoch.read_bytes() != before
    assert not (folder/"PROFILE.md").exists()
    assert not notes.exists() and not memory.exists() and shared.read_text() == "keep"
    reopened = _History(home / "test.db")
    assert reopened.seq == reopened.reset_seq == hist.seq and reopened.get("keep") and not reopened.get("later")
    assert reopened.add({"id":"new"})["seq"] > hist.seq
    _forget(home, store, db, runner, src, other.session_id)
    print("Passed history, fresh, forget, isolation, stale, busy, symlink and restart checks")



def _forget(home, store, db, runner, src, other):
    """Fictional exchanges through Hermes' own storage, its compaction and its search."""
    import json
    import sqlite3
    import time
    from persistence.conversation.messages import NewMessage
    from .adapter import DotsAdapter, _History, ticket_context
    from gateway.delivery_ledger import compute_obligation_id
    from .clear_main import KEY
    from .heartbeat import key
    older = store.peek_session_id(KEY)
    db.messages.append(older, NewMessage(role="user", content="An earlier Quince note"))
    db.sessions.patch_model_config(older, {"codex_thread_id": "older"})
    sid = store.reset_session(KEY).session_id
    assert sid != older
    path = home / "forget.db"
    hist = _History(path)
    names = "plum late_reply plum_reply followup pear pear_reply fig fig_reply bell room photo1 photo2 photos_reply late quote " \
            "quote_reply call old_ticket release after ticket lost old1 old2 tiny tiny_reply long yes1 yes1_reply yes2 yes2_reply file steer slow_a slow_b slow_c need between card alb " \
            "alb_reply quoted1 quoted2 only back_a back_c".split()
    ids = {name: f"{i:032x}" for i, name in enumerate(names, 1)}
    folder = home / "platforms" / "dots"
    for name in ("voice", "files"):
        (folder / name).mkdir(parents=True, exist_ok=True)
    attached = folder / "voice" / (ids["plum"] + ".m4a")
    attached.write_bytes(b"mock")

    def event(name, role, text, **extra):
        return hist.add(dict(id=ids.get(name, name), type="message", role=role, text=text, **extra))["seq"]

    def row(role, text, name=None, session=sid, **extra):
        return db.messages.append(session, NewMessage(role=role, content=text, platform_message_id=ids.get(name), **extra))

    fig = [event("fig", "user", "Fig question"), event("fig_reply", "agent", "Fig answer", turn=ids["fig"])]
    # These came before their exchange was recorded, so there is nothing to prove what they belong to.
    unknown = [event("old_ticket", "agent", "", kind="file", ticket=True, reminder=True), event("lost", "user", "jam")]
    pear = [event("pear", "user", "Pear question"), event("pear_reply", "agent", "Pear answer", turn=ids["pear"])]
    row("user", "Pear question", "pear")
    row("assistant", "Pear answer")
    # The follow-up arrives after its reply started, so only the transcript shows that they belong together.
    plum = [event("plum", "user", "Quince secret", audio=attached.name),
            hist.add(dict(id="tool-1", type="tool", turn=ids["plum"], label="Quince lookup"))["seq"],
            event("plum_reply", "agent", "Quince answer", turn=ids["plum"]),
            event("followup", "user", "And the quince jam?"),
            event("late_reply", "agent", "Quince jam too", turn=ids["followup"]),
            event("ticket", "agent", "Quince ticket", ticket=True, reminder=True, exchange=ids["plum"])]
    row("user", "Quince secret", "plum")
    row("assistant", "Quince partial")
    row("tool", "Quince tool output", tool_call_id="call-1")
    row("user", 'Origin {"message_id": "%s"}\n\nAnd the quince jam?' % ids["followup"])
    row("assistant", "Quince answer")
    bell = event("bell", "agent", "Bell notice", reminder=True)
    row("assistant", "Bell notice", "bell")
    # Someone else's text that only looks like a reference to the exchange.
    row("user", 'Fig question {"owner_turn": "%s"}' % ids["plum"], "fig")
    row("assistant", "Fig answer")
    quote = [event("quote", "user", "> Quince answer\n\nThanks, noted", reply_to=ids["plum_reply"]),
             event("quote_reply", "agent", "Welcome", turn=ids["quote"])]
    row("user", 'Private references. {"owner_turn": "' + ids["quote"] +
        '", "quoted_page_links_for_reference_only": ["https://example.org/Quince"]}\n\n> Quince answer\n\nThanks, noted', "quote")
    row("assistant", "Welcome")

    # Hermes copies carried rows when it compacts. Both copies count.
    with sqlite3.connect(home / "state.db") as state:
        carried = state.execute("SELECT role,content,platform_message_id,message_uid,tool_call_id FROM messages "
                                "WHERE session_id=? AND active=1 ORDER BY id", (sid,)).fetchall()
    db.messages.compact(sid, [NewMessage(role="user", content="Earlier summary", compressed_summary=True)] + [
        NewMessage(role=r, content=c, platform_message_id=p, message_uid=u, tool_call_id=t) for r, c, p, u, t in carried])
    returned = ticket_context(NS(_history=hist, reminders=None, _rooms={}), hist.get(ids["plum"]))
    db.messages.append(sid, NewMessage(role="user", content=returned + "\nPrivate lookup complete", display_kind="internal_notification",
                                       platform_message_id="work-" + "f" * 32))
    row("assistant", "Quince afterthought")
    row("user", "Quince elsewhere", session=other)
    db.sessions.patch_model_config(sid, {"codex_thread_id": "old", "other_setting": "keep"})
    hist._db.executescript("""CREATE TABLE decisions (source TEXT, body TEXT);
        CREATE TABLE work_jobs (id TEXT, turn TEXT, return_session TEXT, state TEXT, created REAL);""")
    hist._db.executemany("INSERT INTO decisions VALUES (?,?)",
                         [("chat:" + key(ids["plum"]), "Quince"), ("chat:" + key(ids["pear"]), "Pear")])

    def rows(session=sid):
        with sqlite3.connect(home / "state.db") as state:
            return [r[0] for r in state.execute("SELECT content FROM messages WHERE session_id=? ORDER BY id", (session,))]

    ws, web, legacy = object(), object(), AsyncMock()
    team = NS(epoch=0)
    adapter = NS(_history=hist, _agent_name="Menaka", _clients={
        ws: {"web": None, "hello": True, "forget": True}, web: {"web": "session", "hello": True, "forget": True},
        legacy: {"web": None, "hello": True}},
                 _push=AsyncMock(), _owner_busy=Mock(return_value=False), heartbeat_schedule=NS(team=team))

    def send(chosen, confirm=None, client=ws):
        adapter._push.reset_mock()
        frame = dict(type="forget", ref="example", ids=chosen, **({} if confirm is None else {"confirm": confirm}))
        with patch("gateway.run._gateway_runner_ref", return_value=runner):
            asyncio.run(DotsAdapter._on_frame(adapter, frame, client))
        if not adapter._push.await_args:
            return None
        reply = adapter._push.await_args.args[0]
        assert reply["type"] == "forget_result" and reply["ref"] == "example"
        return reply["result"], reply["seqs"], reply["count"]

    before = rows()
    assert send([ids["plum"]], client=web) is None
    for bad in (None, [], "x", [1], [""], ["x"] * 51):
        assert send(bad)[0] == "invalid"
    assert send(["missing"])[0] == "unsupported"
    adapter._owner_busy.return_value = True
    assert send([ids["plum"]])[0] == "busy"
    adapter._owner_busy.return_value = False
    # Any part of the exchange selects all of it, including the follow-up and ticket.
    for name in ("plum", "plum_reply", "followup", "late_reply", "ticket"):
        assert send([ids[name]]) == ("preview", plum, 5), send([ids[name]])
    for name in ("old_ticket", "lost", "fig"):
        assert send([ids[name]])[0] == "unsupported"
    assert send([ids["bell"]]) == ("preview", [bell], 1)
    assert send([ids["plum"]], plum[:-1]) == ("changed", plum, 5)
    job = "INSERT INTO work_jobs VALUES ('job',?,?,?,?)"
    hist._db.execute(job, ("resume:" + ids["plum"], sid, "pending", time.time()))
    assert send([ids["plum"]], plum)[0] == "busy"
    hist._db.execute("DELETE FROM work_jobs")

    def state(sql, *args):
        with sqlite3.connect(home / "state.db") as con:
            return con.execute(sql, args).fetchall()

    def admit(name, payload, status="terminal"):
        state("""INSERT INTO session_admissions(admission_id,request_id,principal_id,target_session_id,lineage_json,payload_json,
                 payload_digest,intent,status) VALUES (?,?,'owner',?,'[]',?,'digest','queue',?)""",
              "adm-" + name, ids[name], sid, json.dumps(payload, ensure_ascii=False), status)

    # A queued message, a compaction or a turn that is still settling could write the text back.
    admit("pear", {}, "queued")
    assert send([ids["plum"]], plum)[0] == "busy"
    state("DELETE FROM session_admissions")
    for table, column in (("compression_locks", "session_id"), ("session_turn_leases", "conversation_id")):
        state(f"INSERT INTO {table}({column},holder,acquired_at,expires_at) VALUES (?,'x',0,?)", sid, time.time() + 60)
        assert send([ids["plum"]], plum)[0] == "busy"
        state(f"DELETE FROM {table}")
    store.set_prompt_pin(KEY, dict(version=1, context_key="k", context_prompt="c", redact_pii=False,
                                   channel_prompt="Last: Quince answer", parent_chat_id=None))
    with sqlite3.connect(home / "state.db") as locked:
        locked.execute("BEGIN IMMEDIATE")
        asked = time.monotonic()
        assert send([ids["plum"]])[0] == "preview" and send([ids["plum"]], plum)[0] == "busy"
        assert time.monotonic() - asked < 10
        locked.rollback()
    # Hermes' own copies of the request, its result and the delivered reply.
    admit("plum", {"native_text_v1": {"event": {"text": "Quince secret"}}})
    admit("quote", {"native_text_v1": {"event": {"text": "> Quince answer\n\nThanks, noted", "channel_prompt": "Last: Quince answer"}}})
    state("INSERT INTO state_meta(key,value) VALUES ('gateway.admission.result.v1.adm-plum','Quince answer')")
    state("""CREATE TABLE IF NOT EXISTS delivery_obligations(obligation_id TEXT, session_key TEXT, platform TEXT, chat_id TEXT,
             content TEXT, state TEXT, created_at REAL, updated_at REAL)""")
    state("""INSERT INTO delivery_obligations(obligation_id,session_key,platform,chat_id,content,state,created_at,updated_at)
             VALUES (?,?,'dots','owner','Quince answer','delivered',0,0)""", compute_obligation_id(KEY, ids["plum"], "Quince answer"), KEY)
    # The same words, owed for something else.
    state("""INSERT INTO delivery_obligations(obligation_id,session_key,platform,chat_id,content,state,created_at,updated_at)
             VALUES ('other',?,'dots','owner','Quince answer','failed',0,0)""", KEY)
    hist._db.execute(job, (ids["plum"], sid, "pending", time.time()))
    # An uncertain launch never returns, so it can't hold this up.
    hist._db.execute("UPDATE work_jobs SET state='unconfirmed'")
    # A failure part way through leaves everything in place.
    with patch.object(type(hist), "forget", side_effect=OSError):
        assert send([ids["plum"]], plum)[0] == "failed"
    with patch("pathlib.Path.mkdir"), patch("pathlib.Path.rename", side_effect=OSError):
        assert send([ids["plum"]], plum)[0] == "failed"
    history_forget = type(hist).forget

    def no_commit(self, db, events):
        # Reject the commit itself, after the files have been set aside.
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("PRAGMA defer_foreign_keys=ON")
        boundary = history_forget(self, db, events)
        db.execute("CREATE TABLE parent(id INTEGER PRIMARY KEY)")
        db.execute("CREATE TABLE child(id REFERENCES parent(id) DEFERRABLE INITIALLY DEFERRED)")
        db.execute("INSERT INTO child VALUES (1)")
        return boundary

    connect = sqlite3.connect

    def strict(*args, **kwargs):
        con = connect(*args, **kwargs)
        con.execute("PRAGMA foreign_keys=ON")
        return con

    with patch("sqlite3.connect", strict), patch.object(type(hist), "forget", no_commit):
        assert send([ids["plum"]], plum)[0] == "failed"
    assert attached.read_bytes() == b"mock"
    (folder / "voice").rename(folder / "elsewhere")
    (folder / "voice").symlink_to(folder / "elsewhere")
    assert send([ids["plum"]], plum)[0] == "protected"
    (folder / "voice").unlink()
    (folder / "elsewhere").rename(folder / "voice")
    assert rows() == before and attached.exists() and team.epoch == 0 and not hist.forgotten()["forgotten"]
    assert db.sessions.get(sid).model_config["codex_thread_id"] == "old"

    # What the last message's instructions quoted is reused for background results, even after a restart.
    conversation = NS(channel_pin=("Last: Quince answer", None))
    runner._peek_session_state.return_value = NS(conversation=conversation)
    store.set_prompt_pin(KEY, dict(version=1, context_key="k", context_prompt="c", redact_pii=False,
                                   channel_prompt="Last: Quince answer", parent_chat_id=None))
    seq = hist.seq
    # The messages have already gone when this fails, so it still counts and every app still hears of it.
    with patch("pathlib.Path.iterdir", side_effect=PermissionError):
        assert send([ids["followup"]], plum) == ("ok", plum, 5)
    assert len(list((folder / "forgotten").iterdir())) == 1
    pushed = [call.args[0] for call in adapter._push.await_args_list]
    assert pushed[0]["type"] == "forgotten" and pushed[0]["seqs"] == plum and pushed[0]["seq"] == seq + 1
    assert set(pushed[0]["ids"]) == {"tool-1", *(ids[n] for n in ("plum", "plum_reply", "followup", "late_reply", "ticket"))}
    assert pushed[1] == hist.get(ids["quote"]) and pushed[1]["text"] == "Thanks, noted"
    # An app that can't remove messages itself reconnects and starts its page again.
    legacy.close.assert_awaited_once()
    for table, column in (("session_admissions", "payload_json"), ("state_meta", "value"), ("delivery_obligations", "content")):
        kept = [("Quince answer",)] if table == "delivery_obligations" else []
        assert state(f"SELECT {column} FROM {table} WHERE {column} LIKE '%uince%'") == kept, table
    assert state("SELECT count(*) FROM session_admissions") == [(2,)]
    assert hist.unquoted({"reply_to": ids["plum_reply"]}, "> Quince answer\n\nLater") == "Later"
    assert hist.unquoted({"reply_to": ids["pear_reply"]}, "> Pear answer\n\nLater").startswith("> ")
    assert hist.seq == seq + 1  # Reminders and check-ins drop what they read before this.
    assert "uince" not in repr((conversation.channel_pin, store.get_prompt_pin(KEY)))
    assert not state("SELECT 1 FROM gateway_routing WHERE entry_json LIKE '%uince%'")
    left = rows()
    # Only its own exchange goes. Nothing remains in the rows, active or not.
    assert not any("uince" in text or "Private lookup" in text for text in left), left
    assert len(left) == len(before) - 2 * 5 - 2
    loaded = [m["content"] for m in store.load_transcript(sid)]
    assert loaded[:3] == ["Earlier summary", "Pear question", "Pear answer\nBell notice"] and loaded[4:] == [
        "Fig answer", 'Private references. {"owner_turn": "' + ids["quote"] + '"}\n\nThanks, noted', "Welcome"], loaded
    assert db.sessions.get(sid).message_count == 8
    assert hist.get(ids["quote"])["text"] == "Thanks, noted" and "reply_to" not in hist.get(ids["quote"])
    hits = db.search.search_messages("Quince")
    assert {hit.session_id for hit in hits} == {older, other}
    # Nor beside a neighbour that still matches.
    assert db.search.search_messages("Pear") and "uince" not in repr(db.search.search_messages("Pear"))
    # Every owner session starts a new model thread, including one reopened later.
    config = db.sessions.get(sid).model_config
    assert "codex_thread_id" not in config and config["other_setting"] == "keep"
    assert "codex_thread_id" not in db.sessions.get(older).model_config
    assert not attached.exists() and team.epoch == 1
    assert hist._db.execute("SELECT state,return_session FROM work_jobs").fetchall() == [("cancelled", None)]
    assert hist._db.execute("SELECT body FROM decisions").fetchall() == [("Pear",)]
    rest = [json.loads(r[0])["seq"] for r in hist._db.execute("SELECT data FROM events ORDER BY seq")]
    assert rest == [*fig, *unknown, *pear, bell, *quote]
    assert hist.forgotten()["forgotten"] == [*plum, seq + 1] and send([ids["plum"]])[0] == "unsupported"

    # Albums are known to Hermes by their last photo. The copies Hermes made for them go too, and only those.
    cache = home / "cache" / "images"
    cache.mkdir(parents=True, exist_ok=True)
    (folder / "files" / "original.jpg").write_bytes(b"not ours")
    for name, data in (("photo1", b"one"), ("photo2", b"two"), ("after", b"two")):
        (folder / "files" / (ids[name] + ".jpg")).write_bytes(data)
        (cache / (name + ".jpg")).write_bytes(data)
    (cache / "unrelated.jpg").write_bytes(b"six")
    album = [event(name, "user", "", kind="file", file=ids[name] + ".jpg", exchange=ids["photo2"],
                   cached=f"images/{name}.jpg") for name in ("photo1", "photo2")]
    row("user", "Two photos", "photo2")
    album.append(event("photos_reply", "agent", "Nice photos", turn=ids["photo2"]))
    row("assistant", "Nice photos")
    event("after", "user", "", kind="file", file=ids["after"] + ".jpg")
    row("user", "One photo", "after")
    assert send([ids["photo1"]], album) == ("ok", album, 3)
    assert "Two photos" not in rows() and "Nice photos" not in rows() and "One photo" in rows()
    assert sorted(p.name for p in cache.iterdir()) == ["after.jpg", "unrelated.jpg"]
    assert sorted(p.name for p in (folder / "files").iterdir()) == [ids["after"] + ".jpg", "original.jpg"]

    assert not list((folder / "forgotten").iterdir())  # Including what was left behind earlier.
    # An older album isn't linked together, so its last photo can't speak for the rest.
    event("old1", "user", "Two old photos", kind="file", file=ids["old1"] + ".jpg")
    event("old2", "user", "", kind="file", file=ids["old2"] + ".jpg")
    row("user", "Two old photos", "old2")
    assert send([ids["old1"]])[0] == send([ids["old2"]])[0] == "unsupported"

    # A tiny quote only comes out of the reply that made it. A private return keeps a shortened copy.
    small = [event("tiny", "user", "Two?"), event("tiny_reply", "agent", "2", turn=ids["tiny"])]
    row("user", "Two?", "tiny")
    row("assistant", "2")
    long = "> 2\n\n" + "Fig \"jam\" é " * 90
    event("after", "user", "> 2", kind="file", file=ids["after"] + ".jpg", reply_to=ids["tiny_reply"])
    row("user", "[photo]\n\n> 2", "after")
    row("assistant", "values > 20 and\nvalues > 2")
    event("long", "user", long, reply_to=ids["tiny_reply"])
    row("user", long, "long")
    row("assistant", "On it")
    db.messages.append(sid, NewMessage(role="user", content="Evidence " + json.dumps(
        dict(owner_turn=ids["long"], original_request=long[:800]), ensure_ascii=False), platform_message_id="work-" + "e" * 32))
    admit("pear", {"native_text_v1": {"event": {"text": "> 2"}}})
    assert send([ids["tiny"]], small) == ("ok", small, 2)
    kept = rows()
    assert "[photo]\n\n" in kept and "values > 20 and\nvalues > 2" in kept and long[5:] in kept
    assert not any("> 2" in text for text in kept if text.startswith(("Evidence", "Fig", "[photo]")))
    json.loads(next(text for text in kept if text.startswith("Evidence"))[9:])
    assert "> 2" in state("SELECT payload_json FROM session_admissions WHERE admission_id='adm-pear'")[0][0]
    assert hist.unquoted({"reply_to": ids["tiny_reply"]}, "> 2") == ""

    # The same words quoted from two places, by an upload and by a follow-up to it. Only one quote goes.
    first = [event("yes1", "user", "Ready?"), event("yes1_reply", "agent", "Yes", turn=ids["yes1"])]
    row("user", "Ready?", "yes1")
    row("assistant", "Yes")
    event("yes2", "user", "Sure?")
    event("yes2_reply", "agent", "Yes", turn=ids["yes2"])
    row("user", "Sure?", "yes2")
    row("assistant", "Yes")
    # An album that is only a quote. Hermes trims it before adding its note.
    event("file", "user", "> Yes\n\n", kind="file", exchange=ids["only"], reply_to=ids["yes1_reply"])
    event("only", "user", "", kind="file", exchange=ids["only"])
    row("user", "> Yes\n\n[2 photos]", "only")
    event("steer", "user", "> Yes\n\nOf it", exchange=ids["only"], reply_to=ids["yes2_reply"])
    row("user", 'Origin {"message_id": "%s"}\n\n> Yes\n\nOf it' % ids["steer"])
    row("assistant", "Noted")
    assert send([ids["yes1"]], first) == ("ok", first, 2)
    assert rows()[-3] == "\n\n[2 photos]" and rows()[-2].endswith("\n\n> Yes\n\nOf it")

    # An older follow-up joined the running turn after an upload had queued. The upload stays.
    slow = [event("slow_a", "user", "Slow question"), event("slow_b", "user", "Queued", kind="file"), event("slow_c", "user", "Hurry")]
    row("user", "Slow question", "slow_a")
    row("user", 'Origin {"message_id": "%s"}\n\nHurry' % ids["slow_c"])
    row("assistant", "Slow answer")
    row("user", "Queued", "slow_b")
    row("assistant", "Got it")
    assert send([ids["slow_a"]], [slow[0], slow[2]]) == ("ok", [slow[0], slow[2]], 2)
    assert rows()[-2:] == ["Queued", "Got it"]
    # So it does when private work later returned to that follow-up.
    slow = [event("back_a", "user", "Slower question"), event("back_c", "user", "Hurry more")]
    row("user", "Slower question", "back_a")
    row("user", 'Origin {"message_id": "%s"}\n\nHurry more' % ids["back_c"])
    db.messages.append(sid, NewMessage(role="user", content='Done {"owner_turn": "%s"}' % ids["back_c"], platform_message_id="work-" + "c" * 32))
    row("assistant", "Slower answer")
    assert send([ids["back_c"]], slow) == ("ok", slow, 2)
    assert rows()[-2:] == ["Queued", "Got it"]

    # An older ticket can arrive well after the request it answers.
    event("need", "user", "Find the ticket")
    row("user", "Find the ticket", "need")
    event("between", "user", "What time is it?")
    row("user", "What time is it?", "between")
    db.messages.append(sid, NewMessage(role="user", content='Done {"owner_turn": "%s"}' % ids["need"], platform_message_id="work-" + "d" * 32))
    event("card", "agent", "", kind="file", ticket=True, reminder=True)
    assert send([ids["need"]])[0] == send([ids["between"]])[0] == "unsupported"

    # Nor can an older album's quote be traced, so what it quotes can't be promised gone.
    event("alb", "user", "Album question")
    event("alb_reply", "agent", "Album answer", turn=ids["alb"])
    row("user", "Album question", "alb")
    row("assistant", "Album answer")
    event("quoted1", "user", "> Album answer\n\nThese", kind="file", reply_to=ids["alb_reply"])
    event("quoted2", "user", "", kind="file")
    row("user", "> Album answer\n\nThese", "quoted2")
    assert send([ids["alb"]])[0] == "unsupported"

    # A release announcement is repeated to Menaka for reference with her next requests.
    said = event("release", "agent", "The bell is new")
    hist._db.execute("INSERT INTO release_receipts VALUES ('r','d',?,'Bell facts')", (ids["release"],))
    row("assistant", "The bell is new", "release")
    late = hist.add(dict(id=ids["late"], type="message", role="user", text="Which bell?", chat="owner", ts=1))
    context = ticket_context(NS(_history=hist, reminders=None, _rooms={}), late)
    assert "Bell facts" in context
    row("user", context + "\n\nWhich bell?", "late")
    admit("late", {"native_text_v1": {"event": {"channel_context": context}}})
    hist.update(ids["release"], text="The bell is newer")  # A later correction leaves the first wording there.
    assert send([ids["release"]], [said]) == ("ok", [said], 1)
    assert "Which bell?" in rows()[-1] and "Bell facts" not in repr(rows()) and "bell is new" not in repr(rows())
    assert not state("SELECT 1 FROM session_admissions WHERE payload_json LIKE '%Bell facts%'")
    json.loads(rows()[-1].partition("display these references. ")[2].partition("\n\n")[0])

    # Shared rooms belong to other people too. Calls keep their transcript elsewhere.
    event("room", "user", "Hello all", room=["guest"])
    event("call", "agent", "Audio call", audio_call={"duration_s": 5})
    assert send([ids["room"]])[0] == send([ids["call"]])[0] == "unsupported"
    # Numbers are never handed out again, even after a restart, and a long-offline phone gets all of them.
    hist._db.executemany("INSERT INTO forgotten(seq) VALUES (?)", [(n,) for n in range(1000, 4000)])
    assert plum[0] in hist.forgotten()["forgotten"]
    tail = event("tail", "user", "Last")
    db.messages.append(sid, NewMessage(role="user", content="Last", platform_message_id="tail"))
    assert send(["tail"], [tail]) == ("ok", [tail], 1)
    hist._db.close()
    assert _History(path).seq == 3999


if __name__ == "__main__":
    main()
