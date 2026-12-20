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
