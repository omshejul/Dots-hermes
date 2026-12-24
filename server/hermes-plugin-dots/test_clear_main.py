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
                _session_key_for_source=store._generate_session_key, _evict_cached_agent=Mock())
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
    from persistence.conversation.messages import NewMessage
    from .adapter import DotsAdapter, _History
    from .clear_main import KEY
    from .heartbeat import key
    sid = store.get_or_create_session(src).session_id
    path = home / "forget.db"
    hist = _History(path)
    ids = {name: f"{i:032x}" for i, name in enumerate(
        ("plum", "plum_reply", "followup", "pear", "pear_reply", "fig", "fig_reply", "bell", "room"), 1)}
    voice = home / "platforms" / "dots" / "voice"
    voice.mkdir(parents=True, exist_ok=True)
    attached = voice / (ids["plum"] + ".m4a")
    attached.write_bytes(b"mock")

    def event(name, role, text, **extra):
        return hist.add(dict(id=ids.get(name, name), type="message", role=role, text=text, **extra))["seq"]

    def row(role, text, name=None, session=sid, **extra):
        return db.messages.append(session, NewMessage(role=role, content=text, platform_message_id=ids.get(name), **extra))

    pear = [event("pear", "user", "Pear question"), event("pear_reply", "agent", "Pear answer", turn=ids["pear"])]
    row("user", "Pear question", "pear")
    row("assistant", "Pear answer")
    plum = [event("plum", "user", "Quince secret", audio=attached.name),
            hist.add(dict(id="tool-1", type="tool", turn=ids["plum"], label="Quince lookup"))["seq"],
            event("followup", "user", "And the quince jam?"),
            event("plum_reply", "agent", "Quince answer", turn=ids["plum"])]
    row("user", "Quince secret", "plum")
    row("assistant", "Quince partial")
    row("tool", "Quince tool output", tool_call_id="call-1")
    row("assistant", "Quince answer")
    bell = event("bell", "agent", "Bell notice", reminder=True)
    row("assistant", "Bell notice", "bell")
    fig = [event("fig", "user", "Fig question"), event("fig_reply", "agent", "Fig answer", turn=ids["fig"])]
    row("user", "Fig question", "fig")
    row("assistant", "Fig answer")
    # Hermes copies carried rows when it compacts. Both copies count.
    with sqlite3.connect(home / "state.db") as state:
        uids = [r[0] for r in state.execute(
            "SELECT message_uid FROM messages WHERE session_id=? AND active=1 ORDER BY id", (sid,))]
    texts = [("user", "Pear question", "pear"), ("assistant", "Pear answer", None), ("user", "Quince secret", "plum"),
             ("assistant", "Quince partial", None), ("tool", "Quince tool output", None),
             ("assistant", "Quince answer", None), ("assistant", "Bell notice", "bell"),
             ("user", "Fig question", "fig"), ("assistant", "Fig answer", None)]
    db.messages.compact(sid, [NewMessage(role="user", content="Earlier summary", compressed_summary=True)] + [
        NewMessage(role=role, content=text, platform_message_id=ids.get(name), message_uid=uid,
                   tool_call_id="call-1" if role == "tool" else None)
        for (role, text, name), uid in zip(texts, uids, strict=True)])
    row("user", "Work returned" + json.dumps({"owner_turn": ids["plum"]}))
    row("assistant", "Quince afterthought")
    row("user", "Quince elsewhere", session=other)
    db.sessions.patch_model_config(sid, {"codex_thread_id": "old", "other_setting": "keep"})
    hist._db.executescript("""CREATE TABLE decisions (source TEXT, body TEXT);
        CREATE TABLE IF NOT EXISTS work_jobs (turn TEXT, return_session TEXT, state TEXT, created REAL);""")
    hist._db.executemany("INSERT INTO decisions VALUES (?,?)",
                         [("chat:" + key(ids["plum"]), "Quince"), ("chat:" + key(ids["pear"]), "Pear")])

    def active():
        with sqlite3.connect(home / "state.db") as state:
            return [r[0] for r in state.execute(
                "SELECT content FROM messages WHERE session_id=? AND (active=1 OR compacted=1) ORDER BY id", (sid,))]

    ws, web = object(), object()
    team = NS(epoch=0)
    adapter = NS(_history=hist, _agent_name="Menaka", _clients={ws: {"web": None}, web: {"web": "session"}},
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

    before = active()
    assert sum("Quince" in text for text in before) >= 9
    assert send([ids["plum"]], client=web) is None
    for bad in (None, [], "x", [1], [""], ["x"] * 51):
        assert send(bad)[0] == "invalid"
    assert send(["missing"])[0] == "unsupported"
    adapter._owner_busy.return_value = True
    assert send([ids["plum"]])[0] == "busy"
    adapter._owner_busy.return_value = False
    # Any part of the exchange selects all of it, including the follow-up that joined it.
    for name in ("plum", "plum_reply", "followup"):
        assert send([ids[name]]) == ("preview", plum, 3)
    assert send([ids["bell"]]) == ("preview", [bell], 1)
    assert send([ids["plum"]], plum[:-1]) == ("changed", plum, 3)
    import time
    hist._db.execute("INSERT INTO work_jobs VALUES (?,?,?,?)", ("resume:" + ids["plum"], sid, "pending", time.time()))
    assert send([ids["plum"]], plum)[0] == "busy"
    hist._db.execute("UPDATE work_jobs SET state='done'")
    hist._db.commit()
    assert active() == before and attached.exists() and team.epoch == 0 and not hist.forgotten()

    assert send([ids["followup"]], plum) == ("ok", plum, 3)
    assert adapter._push.await_args_list[0].args == ({"type": "forgotten", "seqs": plum},)
    left = active()
    assert not any("Quince" in text or "Work returned" in text for text in left)
    assert left == [t for t in before if "Quince" not in t and "Work returned" not in t]
    loaded = [m["content"] for m in store.load_transcript(sid)]
    assert loaded == ["Earlier summary", "Pear question", "Pear answer", "Bell notice", "Fig question", "Fig answer"], loaded
    hits = db.search.search_messages("Quince")
    assert {hit.session_id for hit in hits} == {other}
    config = db.sessions.get(sid).model_config
    assert "codex_thread_id" not in config and config["other_setting"] == "keep"
    assert not attached.exists() and team.epoch == 1
    assert hist._db.execute("SELECT body FROM decisions").fetchall() == [("Pear",)]
    rest = [json.loads(r[0])["seq"] for r in hist._db.execute("SELECT data FROM events ORDER BY seq")]
    assert rest == [*pear, bell, *fig]
    assert sorted(hist.forgotten()) == plum and send([ids["plum"]])[0] == "unsupported"
    # A shared-room message belongs to other people too.
    shared = event("room", "user", "Hello all", room=["guest"])
    assert send([ids["room"]])[0] == "unsupported"
    # The newest number is never handed out again, even after a restart.
    assert send([ids["fig"]], fig)[0] == "ok"
    hist._db.execute("DELETE FROM events WHERE seq=?", (shared,))
    tail = event("tail", "user", "Last")
    assert send(["tail"], [tail]) == ("ok", [tail], 1)
    hist._db.close()
    assert _History(path).add(dict(id="next"))["seq"] == tail + 1


if __name__ == "__main__":
    main()
