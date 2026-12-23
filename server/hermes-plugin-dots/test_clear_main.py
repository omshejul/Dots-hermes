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
    print("Passed history, fresh, isolation, stale, busy, symlink and restart checks")


if __name__ == "__main__":
    main()
