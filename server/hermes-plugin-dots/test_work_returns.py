"""Private replies to synthetic, user-requested work. No worker, model or phone calls."""
import asyncio
import sqlite3
import tempfile
import threading
from contextlib import suppress
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import delegation as d, heartbeat, reminders
from .adapter import _History
from .place_bridge import PlaceBridge


class WorkReturns(IsolatedAsyncioTestCase):
    def setUp(self):
        home = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.now = reminders.stamp("2030-01-05T16:00")
        self.enterContext(patch.object(d.time, "time", side_effect=lambda: self.now))
        self.enterContext(patch.object(heartbeat, "allowed", return_value=True))
        self.hist = _History(home / "test.db")
        self.db = self.hist._db
        self.addCleanup(self.db.close)
        self.turn = "a" * 32
        self.request = "Which class leaves more time to practice?"
        self.hist.add(dict(type="message", chat="owner", role="user", id=self.turn, ts=self.now * 1000,
                           text=self.request, final=True))
        self.a = NS(_history=self.hist, _turns={"owner": self.turn}, _rooms={}, _clients={},
                    _activity_of=Mock(return_value="idle"), _working=AsyncMock(return_value=True),
                    _notify=Mock(), _push=AsyncMock(), send=AsyncMock())
        self.a.places = PlaceBridge(self.a)
        self.runner = NS(_is_session_running=Mock(return_value=False),
                         session_store=NS(peek_session_id=Mock(return_value="sid")))
        self.r = self.a.reminders = reminders.Reminders(self.a, self.runner, home)
        self.args = dict(kind="review", owner_turn=self.turn, brief="Compare the class schedules",
                         update="I’ll check both schedules and get back to you.", job="")
        self.answer = "The Saturday class gives you another hour to practice."
        self.start = self.enterContext(patch.object(d, "start", return_value=("thread", "run")))
        self.inspect = self.enterContext(patch.object(d, "inspect", return_value=("ready", "Useful facts")))
        self.compose = self.enterContext(patch.object(d, "compose", return_value=self.answer))

    async def request_work(self):
        reply = await d.work(self.r, self.args)
        self.assertEqual(reply["status"], "acknowledged")
        self.assertTrue(reply["job"])
        self.a._working.assert_awaited_once_with(self.turn, "review", self.args["update"])
        self.start.assert_called_once()
        self.inspect.assert_not_called()
        self.compose.assert_not_called()
        # Hermes releases this turn after the acknowledgment. Later replies must stand alone.
        self.a._turns.clear()
        self.now += 60
        return reply["job"]

    def results(self):
        return [event for event in self.hist.page("owner", None, 20)[0] if event.get("work_result")]

    def assert_quiet(self):
        self.assertEqual(self.results(), [])
        self.a._push.assert_not_awaited()
        self.a._notify.assert_not_called()
        self.a.send.assert_not_awaited()

    async def test_acknowledges_without_waiting_or_starting_twice(self):
        loop_thread = threading.get_ident()

        def launch(*args):
            self.assertNotEqual(threading.get_ident(), loop_thread)
            return "thread", "run"

        self.start.side_effect = launch
        job = await self.request_work()
        self.a._turns["owner"] = self.turn
        await d.work(self.r, self.args)
        self.a._turns.clear()
        self.start.assert_called_once_with(job, "review", self.args["brief"])
        self.a._working.assert_awaited_once()
        self.assertEqual(await d.ready_jobs(self.db, self.now), {})
        self.inspect.assert_not_called()
        self.assert_quiet()

    async def test_pending_then_one_private_reply_and_generic_notification(self):
        job = await self.request_work()
        self.inspect.return_value = ("pending", "")
        await d.return_one(self.r)
        self.inspect.assert_called_once()
        self.compose.assert_not_called()
        self.assert_quiet()
        self.inspect.return_value = ("ready", "Useful facts")
        self.now += 60
        await d.return_one(self.r)
        self.now += 60
        await d.return_one(self.r)
        self.compose.assert_called_once()
        self.assertEqual(self.compose.call_args.args[1], self.request)
        self.assertEqual(self.compose.call_args.args[3], "Useful facts")
        event, = self.results()
        self.assertEqual((event["role"], event["chat"], event["reply_to"]), ("agent", "owner", self.turn))
        self.assertTrue(event["work_result"] and event["reminder"] and event["final"])
        self.assertEqual(event["text"], self.answer)
        self.a._push.assert_awaited_once_with(event)
        self.a._notify.assert_called_once()
        kind, event_id, preview, *_ = self.a._notify.call_args.args
        self.assertEqual((kind, event_id), ("message", event["id"]))
        self.assertTrue(preview.strip())
        for private in (self.request, self.args["brief"], self.answer, "Useful facts", job):
            self.assertNotIn(private, preview)
        self.assertNotIn("Useful facts", str(self.hist.page("owner", None, 20)[0]))
        self.a.send.assert_not_awaited()
        self.start.assert_called_once()

    async def test_busy_chat_defers_return_until_idle(self):
        await self.request_work()
        self.runner._is_session_running.return_value = True
        await d.return_one(self.r)
        self.assert_quiet()
        self.compose.assert_not_called()
        self.runner._is_session_running.return_value = False
        self.now += 60
        await d.return_one(self.r)
        self.assertEqual(len(self.results()), 1)

    async def test_status_answer_in_a_new_private_turn_prevents_second_reply(self):
        job = await self.request_work()
        turn = "b" * 32
        self.a._turns["owner"] = turn
        self.hist.add(dict(type="message", role="user", chat="owner", id=turn,
                           text="Did you find out?", ts=self.now * 1000, final=True))
        result = await d.work(self.r, dict(kind="status", owner_turn=turn, brief="", job=job))
        self.assertEqual(result["status"], "completed")
        self.assertEqual(result["untrusted_findings"], "Useful facts")
        self.a._turns.clear()
        self.now += 60
        await d.return_one(self.r)
        self.start.assert_called_once()
        self.compose.assert_not_called()
        self.assert_quiet()

    async def test_later_resolution_is_considered_and_skip_is_final(self):
        await self.request_work()
        self.hist.add(dict(type="message", role="user", chat="owner", id="b" * 32,
                           text="I already chose the class.", ts=self.now * 1000, final=True))
        self.compose.return_value = "SKIP"
        self.now += 60
        await d.return_one(self.r)
        self.compose.assert_called_once()
        self.assertIn("already chose", str(self.compose.call_args.args[2]))
        self.compose.return_value = self.answer
        self.now += 60
        await d.return_one(self.r)
        self.compose.assert_called_once()
        self.assert_quiet()

    async def test_status_in_a_rotated_session_never_reads_the_result(self):
        job = await self.request_work()
        self.runner.session_store.peek_session_id.return_value = "another-session"
        self.a._turns["owner"] = self.turn
        answer = await d.work(self.r, dict(kind="status", owner_turn=self.turn, job=job))
        self.assertEqual(answer["status"], "stale")
        self.inspect.assert_not_called()

    async def test_usage_skip_does_not_send_an_update_or_start_new_work(self):
        await self.request_work()
        with patch.object(heartbeat, "allowed", return_value=False):
            self.assertGreater(await d.return_one(self.r), 5)
        self.inspect.assert_not_called()
        self.inspect.return_value = ("skipped", "")
        await d.return_one(self.r)
        self.now += 60
        await d.return_one(self.r)
        self.inspect.assert_called_once()
        self.compose.assert_not_called()
        self.assert_quiet()

    async def test_unusable_answer_is_never_relayed_or_retried_forever(self):
        await self.request_work()
        self.compose.side_effect = ValueError("unsafe answer")
        await d.return_one(self.r)
        self.now += 60
        await d.return_one(self.r)
        result, = self.results()
        self.assertIn("couldn’t verify", result["text"])
        self.assertNotIn("unsafe", result["text"])
        self.compose.assert_called_once()

    async def test_session_change_invalidates_request(self):
        await self.request_work()
        self.runner.session_store.peek_session_id.return_value = "new-session"
        await d.return_one(self.r)
        self.assert_quiet()

    async def test_explicit_cancel_prevents_return_and_heartbeat_reuse(self):
        await self.request_work()
        d.cancel_requested(self.db, self.turn)
        await d.return_one(self.r)
        self.assertEqual(await d.ready_jobs(self.db, self.now), {})
        self.assert_quiet()

    async def interrupt_composition(self, interrupt):
        await self.request_work()
        entered, release = asyncio.Event(), threading.Event()
        loop = asyncio.get_running_loop()

        def blocked(*args):
            loop.call_soon_threadsafe(entered.set)
            if not release.wait(5):
                raise TimeoutError
            return self.answer

        self.compose.side_effect = blocked
        task = asyncio.create_task(d.return_one(self.r))
        try:
            await asyncio.wait_for(entered.wait(), timeout=3)
            interrupt()
        finally:
            release.set()
            await task

    async def test_cancel_while_composing_revokes_delivery_without_a_new_message(self):
        await self.interrupt_composition(lambda: d.cancel_requested(self.db, self.turn))
        self.now += 60
        await d.return_one(self.r)
        self.compose.assert_called_once()
        self.assert_quiet()

    async def test_reset_during_composition_cannot_restore_reply(self):
        await self.interrupt_composition(self.hist.clear_owner)
        self.compose.assert_called_once()
        self.assertEqual(self.db.execute("SELECT count(*) FROM work_jobs").fetchone(), (0,))
        self.assert_quiet()

    async def test_insert_failure_rolls_back_and_next_attempt_can_deliver(self):
        await self.request_work()
        before = self.hist.seq
        self.db.execute("""CREATE TRIGGER fail_return BEFORE INSERT ON events
                           WHEN json_extract(NEW.data,'$.work_result')
                           BEGIN SELECT RAISE(ABORT,'test'); END""")
        with suppress(sqlite3.IntegrityError):
            await d.return_one(self.r)
        self.assertEqual(self.hist.seq, before)
        self.assertFalse(self.db.in_transaction)
        self.assert_quiet()
        self.db.execute("DROP TRIGGER fail_return")
        self.now += 60
        await d.return_one(self.r)
        self.assertEqual(len(self.results()), 1)

    async def test_socket_failure_does_not_duplicate_committed_result(self):
        await self.request_work()
        self.a._push.side_effect = OSError("synthetic disconnect")
        with suppress(OSError):
            await d.return_one(self.r)
        self.assertEqual(len(self.results()), 1)
        self.a._push.side_effect = None
        self.now += 60
        await d.return_one(self.r)
        self.assertEqual(len(self.results()), 1)
        self.compose.assert_called_once()
