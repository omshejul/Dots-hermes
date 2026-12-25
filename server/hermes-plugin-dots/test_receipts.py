"""Delivery state must reflect processing, including when the app was offline."""
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

from .adapter import DotsAdapter, _History


class Receipts(IsolatedAsyncioTestCase):
    async def test_rejections_identify_the_failed_send_without_redirect_or_receipt(self):
        with TemporaryDirectory() as root:
            history = _History(Path(root) / "events.db")
            self.addCleanup(history._db.close)
            ws = object()
            a = SimpleNamespace(_history=history, _push=AsyncMock(),
                                _clients={ws: {}}, _files_dir=Path(root), handle_message=AsyncMock())
            a._is_duplicate = lambda *args: DotsAdapter._is_duplicate(a, *args)
            for fn, code, frame in (
                (DotsAdapter._on_user_message, "bad_message", dict(text="hello", chat="deleted")),
                (DotsAdapter._on_user_message, "bad_message", dict(text="   ")),
                (DotsAdapter._on_user_voice, "bad_voice", dict(mime="unsupported", audio="YQ==")),
                (DotsAdapter._on_user_file, "bad_file", dict(data="YQ==")),
                (DotsAdapter._on_frame, "bad_file", dict(type="album")),
            ):
                a._push.reset_mock()
                with patch("gateway.platforms.base.cache_media_bytes", side_effect=OSError):
                    await fn(a, dict(frame, client_id="one"), ws)
                a._push.assert_awaited_once_with(dict(type="error", client_id="one", code=code), ws)
            self.assertIsNone(history.receipt("one"))
            self.assertEqual(history.seq, 0)
            a.handle_message.assert_not_awaited()

    async def test_retired_targets_cannot_redirect_uploads_messages_or_controls(self):
        with TemporaryDirectory() as root:
            hist = _History(Path(root) / "events.db")
            self.addCleanup(hist._db.close)
            ws = object()
            a = SimpleNamespace(_history=hist, _push=AsyncMock(), _clients={ws: {}},
                                morning=SimpleNamespace(yield_to_chat=AsyncMock()))
            for target in (dict(chat="other"), dict(chat="guest~owner"), dict(chat=None),
                           dict(room=["gone"]), dict(rounds=2), dict(speaker="guest")):
                for kind in ("message", "file", "voice", "file_part", "album", "stop", "history_page",
                             "approval", "clarify", "forget", "clear_main"):
                    await DotsAdapter._on_frame(a, dict(type=kind, client_id="old", **target), ws)
                    error, peer = a._push.await_args.args
                    self.assertIs(peer, ws)
                    self.assertEqual((error["type"], error["client_id"]), ("error", "old"))
            for kind in ("dot_create", "dot_update", "dot_delete"):
                await DotsAdapter._on_frame(a, dict(type=kind, id="old"), ws)
                self.assertEqual(a._push.await_args.args[0]["code"], "unknown_type")
            for chat in ("other", "guest~owner"):
                self.assertFalse((await DotsAdapter.send(a, chat, "old reply")).success)
                self.assertFalse((await DotsAdapter._send_file(a, "old file", None, chat=chat)).success)
            a.morning.yield_to_chat.assert_not_awaited()
            self.assertEqual(hist.seq, 0)

    async def test_retired_history_stays_separate_and_room_attribution_survives_paging(self):
        with TemporaryDirectory() as root:
            hist = _History(Path(root) / "events.db")
            self.addCleanup(hist._db.close)
            ws = object()
            a = SimpleNamespace(_history=hist, _push=AsyncMock(), _clients={ws: {}},
                                _agent_id="fixture", _agent_name="Menaka", _public_activities=lambda: {})
            hist.add(dict(type="message", id="question", role="user", room=["guest"]))
            hist.add(dict(type="message", id="guest", role="agent", turn="question",
                          speaker="guest", speaker_name="Archivist"))
            hist.add(dict(type="message", id="host", role="agent", turn="question"))
            hist.add(dict(type="message", id="old", role="user", chat="other"))
            hist.update("old", text="not private chat")
            await DotsAdapter._on_frame(a, dict(type="hello", last_seq=1, revision=0), ws)
            welcome = a._push.await_args.args[0]
            self.assertEqual([m["id"] for m in welcome["history"]], ["guest", "host"])
            self.assertEqual(welcome["history"][0]["speaker_name"], "Archivist")
            self.assertEqual(welcome["dots"], [])
            await DotsAdapter._on_frame(a, dict(type="history_page", limit=1), ws)
            self.assertEqual(a._push.await_args.args[0]["events"][0]["room"], ["guest"])
            self.assertEqual(hist.changes(0, 4), [])
            self.assertNotIn("room", hist.get("host"))
            self.assertEqual(hist.get("old")["chat"], "other")
            for mid in ("old", "guest", "host", "question"):
                await DotsAdapter._on_frame(a, dict(type="message", text="Reply", reply_to=mid), ws)
                self.assertEqual(a._push.await_args.args[0]["code"], "bad_message")
            self.assertEqual(hist.seq, 4)

    async def test_processing_and_replay(self):
        with TemporaryDirectory() as folder:
            history = _History(Path(folder) / "events.db")
            self.addCleanup(history._db.close)
            for key in ("waiting", "started"):
                history.add(dict(type="message", role="user", id=key, chat="owner"))
            ws = object()
            adapter = SimpleNamespace(
                _history=history, _push=AsyncMock(), _clients={ws: {"web": None}},
                _turns={}, _set_activity=AsyncMock(),
                _agent_name="test", _agent_id="test", _public_activities=lambda: {},
            )
            adapter._mark_read = lambda key: DotsAdapter._mark_read(adapter, key)
            await DotsAdapter.on_processing_start(
                adapter, SimpleNamespace(source=SimpleNamespace(chat_id="owner"), message_id="started"))
            receipt = {"type": "read", "id": "started"}
            adapter._push.assert_awaited_once_with(receipt)
            self.assertEqual(history.seq, 2)
            self.assertNotIn("read", history.get("waiting"))
            self.assertTrue(history.page("owner", None, 5)[0][-1]["read"])

            adapter._push.reset_mock()
            await DotsAdapter._on_frame(adapter, dict(type="hello", last_seq=2,
                pending_reads=["waiting", "missing", None, "started"]), ws)
            self.assertEqual(adapter._push.await_count, 2)
            self.assertEqual(adapter._push.await_args_list[0].args[0]["history"], [])
            adapter._push.assert_awaited_with(receipt, ws)

    async def test_retry_after_restart_and_clear_is_receipt_only(self):
        with TemporaryDirectory() as root:
            path = Path(root)/"events.db"
            history = _History(path)
            ws = object()
            a = SimpleNamespace(_history=history, _push=AsyncMock(),
                _push_others=AsyncMock(),
                handle_message=AsyncMock(), _source=lambda *args: None, _channel_prompt=lambda _: "")
            a._ack = lambda *args: DotsAdapter._ack(a, *args)
            a._is_duplicate = lambda *args: DotsAdapter._is_duplicate(a, *args)
            frame = dict(text="test reminder", client_id="offline-1", room=[])
            await DotsAdapter._on_user_message(a, frame, ws)
            original = a._push.call_args.args[0]
            history._db.close()
            a._history = _History(path)
            self.addCleanup(a._history._db.close)
            await DotsAdapter._on_user_message(a, frame, ws)
            a._push.assert_awaited_with(original, ws)
            self.assertEqual(a._history.seq, 1)
            self.assertEqual(a._history.get(original["id"])["client_id"], "offline-1")
            a._history.delete_chat("owner")
            await DotsAdapter._on_user_message(a, frame, ws)
            self.assertTrue(a._push.call_args.args[0]["cleared"])
            a.handle_message.assert_awaited_once()
            self.assertEqual(a._history.page("owner", None, 10)[0], [])

    async def test_edit_cursor_is_incremental(self):
        with TemporaryDirectory() as root:
            history = _History(Path(root)/"events.db")
            self.addCleanup(history._db.close)
            history.add(dict(type="message", role="agent", id="m", text="partial"))
            checkpoint = history.revision
            history.update("m", text="final")
            self.assertEqual(history.changes(checkpoint, 1)[0]["text"], "final")
            self.assertEqual(history.changes(history.revision, 1), [])

    async def test_only_committed_personal_profile_edits_get_a_receipt(self):
        import time
        with TemporaryDirectory() as folder:
            history = _History(Path(folder) / "events.db")
            self.addCleanup(history._db.close)
            history.add(dict(type="message", id="u", role="user", text="Remember", ts=int(time.time()*1000)))
            history.add(dict(type="tool", id="c", name="memory", turn="u"))
            history.add(dict(type="tool", id="other", chat="other", name="memory", turn="u"))
            confirmed = AsyncMock()
            adapter = SimpleNamespace(_history=history, reminders=SimpleNamespace(confirmed=confirmed))
            payload = dict(success=True, done=True, target="user", message="Entry added.", content="sensitive")
            for override in [dict(target="memory"),dict(success=False),dict(done=False),dict(staged=True),
                             dict(message="Entry already exists (no duplicate added).")]:
                await DotsAdapter.profile_changed(adapter, "c", dict(payload, **override))
            await DotsAdapter.profile_changed(adapter, "other", payload)
            confirmed.assert_not_called()
            await DotsAdapter.profile_changed(adapter, "c", payload)
            confirmed.assert_awaited_once()
            self.assertEqual("Memory saved", confirmed.await_args.args[0])
            self.assertNotIn("sensitive", str(confirmed.await_args))
