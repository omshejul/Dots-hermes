"""Private specialist handoffs with synthetic owner history and no external calls."""
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import delegation as d, heartbeat
from .adapter import _History
from .place_bridge import PlaceBridge, work_request


class SpecialistDispatch(IsolatedAsyncioTestCase):
    def setUp(self):
        hist = _History(Path(self.enterContext(TemporaryDirectory())) / "test.db")
        self.db = hist._db
        self.addCleanup(self.db.close)
        d.init(self.db)
        self.turn = "a" * 32
        hist.add(dict(type="message", chat="owner", id=self.turn, role="user", text="Plan my trip"))
        self.a = a = NS(_history=hist, _rooms={}, _turns={"owner": self.turn},
                         _working=AsyncMock(return_value=True), _source=lambda chat: NS(chat_id=chat),
                         _channel_prompt=lambda chat: "Owner", handle_message=AsyncMock(),
                         _push=AsyncMock(), _notify=Mock())
        a.places = PlaceBridge(a)
        self.session = Mock(return_value="sid")
        self.r = a.reminders = NS(db=self.db, hist=hist, a=a, busy=Mock(return_value=False),
                                  runner=NS(session_store=NS(peek_session_id=self.session)))
        self.args = dict(tool="delegate_work", owner_turn=self.turn, kind="planning", brief="Check the train plan")
        self.allowed = self.enterContext(patch.object(heartbeat, "allowed", return_value=True))
        self.advice = "Check the ticket before departure."
        self.consult = self.enterContext(patch(f"{__package__}.specialists.consult",
                                               new_callable=AsyncMock, return_value=self.advice))
        for name in ("start", "inspect"):
            self.addCleanup(self.enterContext(patch.object(d, name)).assert_not_called)

    async def request(self):
        reply = await self.a.places.call(self.args)
        self.assertEqual(reply["status"], "acknowledged")
        self.assertIn("[WORKING]", reply["instruction"])
        self.consult.assert_not_awaited()
        return reply["job"]

    async def test_roles_require_one_private_brief(self):
        for kind in ("personal", "work", "care", "auditor", "planning"):
            args = dict(self.args, kind=kind)
            self.assertEqual(work_request(args), args)
            self.assertIsNone(work_request(dict(args, job="b" * 32)))
            self.assertIsNone(work_request(dict(args, brief="")))
            result = await d.dispatch(self.r, "chat:source", kind, args["brief"], sequence=1)
            self.assertEqual(result["status"], "invalid")
        self.a._rooms["owner"] = True
        self.assertEqual((await self.a.places.call(self.args))["status"], "stale")
        self.a._working.assert_not_awaited()
        self.consult.assert_not_awaited()

    async def test_one_consultation_survives_deferred_admission(self):
        job = await self.request()
        self.assertEqual((await self.a.places.call(self.args))["job"], job)
        status = await self.a.places.call(dict(self.args, kind="status", brief="", job=job))
        self.assertEqual(status, {"status": "pending", "job": job})
        self.a._working.assert_awaited_once()
        self.r.busy.return_value = True
        await d.return_one(self.r)
        self.consult.assert_not_awaited()
        self.a._turns.clear()
        self.r.busy.return_value = False
        await d.return_one(self.r)
        self.consult.assert_awaited_once()
        self.assertEqual(self.consult.await_args.args[:3], (self.r, "planning", self.args["brief"]))
        stored = str(self.db.execute("SELECT * FROM work_jobs").fetchall())
        for text in (self.args["brief"], self.advice):
            self.assertNotIn(text, stored)
        self.assertEqual(await d.ready_jobs(self.db, int(d.time.time())), {})

        async def accept(event):
            event._gateway_accepted = True
            self.a._turns["owner"] = event.message_id

        self.db.execute("UPDATE work_jobs SET checked=0")
        self.a.handle_message.side_effect = accept
        await d.return_one(self.r)
        self.consult.assert_awaited_once()
        event = self.a.handle_message.await_args.args[0]
        self.assertEqual(event.reply_anchor_override, self.turn)
        self.assertEqual(event.metadata["gateway_session_id"], "sid")
        self.assertIn(self.advice, event.text)
        self.a._push.assert_not_awaited()
        await self.a._work_return.deliver(self.r, "Find the ticket first.")
        self.a._push.assert_awaited_once()
        self.assertNotIn(self.advice, str(self.a._push.await_args))

    async def test_cancellation_during_consultation_revokes_result(self):
        async def cancel(r, role, brief, valid):
            self.assertTrue(valid())
            d.cancel_requested(self.db, self.turn)
            self.assertFalse(valid())
            return self.advice

        self.consult.side_effect = cancel
        await self.request()
        await d.return_one(self.r)
        self.consult.assert_awaited_once()
        self.a.handle_message.assert_not_awaited()
        self.assertEqual(self.db.execute("SELECT state FROM work_jobs").fetchone(), ("cancelled",))

    async def test_usage_failure_is_silent_before_or_during_work(self):
        self.allowed.return_value = False
        self.assertEqual(await self.a.places.call(self.args), {"status": "skipped"})
        self.a._working.assert_not_awaited()
        self.allowed.return_value = True
        await self.request()
        self.consult.side_effect = d.UsageSkipped
        await d.return_one(self.r)
        self.assertEqual(self.db.execute("SELECT state,return_session FROM work_jobs").fetchone(), ("skipped", None))
        self.a.handle_message.assert_not_awaited()

    async def test_session_rotation_discards_queued_work(self):
        await self.request()
        self.session.return_value = "another"
        await d.return_one(self.r)
        self.consult.assert_not_awaited()
        self.a.handle_message.assert_not_awaited()

    async def test_restart_resumes_original_request_without_a_relaunch(self):
        await self.request()
        del self.r._specialist_work
        await d.return_one(self.r)
        self.consult.assert_not_awaited()
        event = self.a.handle_message.await_args.args[0]
        self.assertIn("Plan my trip", event.text)
        self.assertIn('"status": "failed"', event.text)

    async def test_consult_error_returns_no_diagnostics_or_private_data(self):
        await self.request()
        self.consult.side_effect = RuntimeError("private error")
        await d.return_one(self.r)
        event = self.a.handle_message.await_args.args[0]
        self.assertIn('"status": "failed"', event.text)
        self.assertNotIn("private error", event.text)
