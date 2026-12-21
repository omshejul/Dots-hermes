"""Synthetic owner turns and a mocked worker. No T3 calls."""
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

from .adapter import _History, ticket_context
from .place_bridge import PlaceBridge


class PrivateWorker(IsolatedAsyncioTestCase):
    def setUp(self):
        root = self.enterContext(TemporaryDirectory())
        self.history = _History(Path(root) / "history.db")
        self.addCleanup(self.history._db.close)
        self.turn = "a" * 32
        self.event = self.history.add(dict(type="message", role="user", chat="owner", id=self.turn, text="Review"))
        self.adapter = SimpleNamespace(_history=self.history, _turns={"owner": self.turn}, _rooms={}, reminders=object())
        self.bridge = PlaceBridge(self.adapter)
        self.args = dict(tool="delegate_work", owner_turn=self.turn, kind="review", brief="Review the options", job="")
        self.work = self.enterContext(patch(f"{__package__}.delegation.work", new_callable=AsyncMock))

    async def test_current_turn_and_status(self):
        self.assertIn("delegate_work", ticket_context(self.adapter, self.event))
        self.history.add(dict(type="message", role="agent", chat="owner", id="preamble", turn=self.turn))
        self.work.return_value = {"status": "pending", "job": "b" * 32}
        self.assertEqual(await self.bridge.call(self.args), self.work.return_value)
        self.work.assert_awaited_once_with(self.adapter.reminders, self.args)
        status = dict(self.args, kind="status", brief="", job="b"*32)
        self.work.return_value = {"status": "completed"}
        self.assertEqual(await self.bridge.call(status), self.work.return_value)
        self.work.assert_awaited_with(self.adapter.reminders, status)

    async def test_invalid_inputs_and_non_private_or_stale_turns_never_dispatch(self):
        for change in (dict(kind="unknown"), dict(brief="x"*701), dict(job="f"*32), dict(override=True),
                       dict(kind="status", job="no", brief=""), dict(owner_turn="earlier")):
            self.assertIn((await self.bridge.call(dict(self.args, **change)))["status"], ("invalid", "stale"))
        for change in (dict(role="agent"), dict(control=True), dict(text="  /command"),
                       dict(room=["guest"]), dict(speaker="guest"), dict(chat="other")):
            self.assertIsNone(ticket_context(self.adapter, dict(self.event, **change)))
            self.history.update(self.turn, **change)
            self.assertEqual((await self.bridge.call(self.args))["status"], "stale")
            self.history.update(self.turn, **{key: self.event.get(key) for key in change})
        self.adapter._rooms["owner"] = True
        self.assertEqual((await self.bridge.call(self.args))["status"], "stale")
        self.adapter._rooms.clear()
        self.history.add(dict(type="message", role="user", id="newer", chat="owner"))
        self.assertEqual((await self.bridge.call(self.args))["status"], "stale")
        self.work.assert_not_awaited()

    async def test_superseded_worker_does_not_disclose_result(self):
        async def finish(*_):
            self.adapter._turns["owner"] = "next"
            return {"status": "completed", "result": "private"}
        self.work.side_effect = finish
        result = await self.bridge.call(self.args)
        self.assertEqual(result["status"], "unconfirmed")
        self.assertNotIn("private", str(result))
        self.work.assert_awaited_once()

    async def test_worker_error_is_private_and_never_retried(self):
        self.work.side_effect = TimeoutError("private")
        result = await self.bridge.call(self.args)
        self.assertEqual(result["status"], "unconfirmed")
        self.assertNotIn("private", str(result))
        self.work.assert_awaited_once()
