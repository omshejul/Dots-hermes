"""Delivery state must reflect processing, including when the app was offline."""
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock

from .adapter import DotsAdapter, _History


class Receipts(IsolatedAsyncioTestCase):
    async def test_processing_and_replay(self):
        with TemporaryDirectory() as folder:
            history = _History(Path(folder) / "events.db")
            self.addCleanup(history._db.close)
            for key in ("waiting", "started"):
                history.add(dict(type="message", role="user", id=key, chat="owner"))
            ws = object()
            adapter = SimpleNamespace(
                _history=history, _push=AsyncMock(), _clients={ws: {"web": None}},
                _known=lambda chat: chat, _turns={}, _room_waiters={}, _set_activity=AsyncMock(),
                _agent_name="test", _agent_id="test", _public_activities=lambda: ({}, {}),
                _dots_payload=lambda: [],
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
            a = SimpleNamespace(_history=history, _push=AsyncMock(), _chat_of=lambda f: "owner",
                _room_speakers=lambda *args: [], _push_others=AsyncMock(), _cancel_room=AsyncMock(),
                handle_message=AsyncMock(), _source=lambda *args: None, _channel_prompt=lambda _: "")
            a._ack = lambda *args: DotsAdapter._ack(a, *args)
            a._is_duplicate = lambda *args: DotsAdapter._is_duplicate(a, *args)
            frame = dict(text="test reminder", client_id="offline-1")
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
