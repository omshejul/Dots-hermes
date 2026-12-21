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
        self.work.return_value = {"status": "acknowledged", "job": "b" * 32}
        self.assertEqual(await self.bridge.call(self.args), self.work.return_value)
        self.work.assert_awaited_once_with(self.adapter.reminders, self.args)
        status = dict(self.args, kind="status", brief="", job="b"*32)
        self.work.return_value = {"status": "pending"}
        self.assertEqual(await self.bridge.call(status), self.work.return_value)
        self.work.assert_awaited_with(self.adapter.reminders, status)

    async def test_update_only_acknowledges_the_current_owner_once_without_dispatch(self):
        note = "I’m checking the dates and will get back to you."
        args = dict(self.args, kind="update", brief="", update=note)

        async def acknowledge(turn, kind, text):
            self.history.add(dict(type="message", role="agent", chat="owner", id="progress",
                                  turn=turn, control=True, work_update=True, text=text))
            return True

        self.adapter._working = AsyncMock(side_effect=acknowledge)
        result = await self.bridge.call(args)
        self.assertEqual(result["status"], "acknowledged")
        self.assertIn("Continue working", result["instruction"])
        self.adapter._working.assert_awaited_once_with(self.turn, "", note)
        self.work.assert_not_awaited()
        self.history.add(dict(type="message", role="user", id="next", chat="owner"))
        self.assertEqual((await self.bridge.call(args))["status"], "stale")
        self.adapter._working.assert_awaited_once()

    async def test_updates_recheck_turn_and_worker_acknowledgments_stay_with_worker(self):
        note = "I’ll compare the options and get back to you."
        request = dict(self.args, update=note)
        self.adapter._working = AsyncMock(return_value=False)
        self.work.return_value = {"status": "acknowledged"}
        self.assertEqual(await self.bridge.call(request), self.work.return_value)
        self.work.assert_awaited_once_with(self.adapter.reminders, request)
        self.adapter._working.assert_not_awaited()
        args = dict(self.args, kind="update", brief="", update=note)
        self.assertEqual((await self.bridge.call(args))["status"], "stale")

        async def supersede(*_):
            self.adapter._turns.clear()
            return True
        self.adapter._working.side_effect = supersede
        self.assertEqual((await self.bridge.call(args))["status"], "stale")
        self.work.assert_awaited_once()

    async def test_invalid_inputs_and_non_private_or_stale_turns_never_dispatch(self):
        for change in (dict(kind="unknown"), dict(brief="x"*701), dict(job="f"*32), dict(override=True),
                       dict(kind="update", brief="", update="I’ll call a backend tool"),
                       dict(continue_here=True), dict(update=42),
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
