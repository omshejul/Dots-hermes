import json
import sqlite3
import tempfile
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import care, followups as f, heartbeat as h, reminder_voice, reminders
from .adapter import _History


class FollowUps(IsolatedAsyncioTestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        home = Path(tmp.name)
        (home / "config.yaml").write_text("model: {default: test}")
        self.now = reminders.stamp("2030-01-01T11:30")
        self.enterContext(patch.object(f.time, "time", side_effect=lambda: self.now))
        self.calendar = self.enterContext(patch.object(care, "calendar_context", return_value=[]))
        self.guard = self.enterContext(patch.object(h, "allowed", return_value=True))
        self.model = self.enterContext(patch.object(reminder_voice, "isolated_reply", return_value="SKIP"))
        self.hist = _History(home / "history.db")
        self.db = self.hist._db
        self.addCleanup(self.db.close)
        self.a = NS(_history=self.hist, _activity_of=Mock(return_value="idle"), _clients={},
                    _push=AsyncMock(), _notify=Mock(), followup_hint=Mock())
        self.r = reminders.Reminders(self.a, NS(_is_session_running=lambda key: False), home)
        self.add("Did you finish?", role="agent")
        self.owner = self.add("> Did you finish?\n\nNot yet")
        self.key = "chat:" + h.key(self.owner["id"])

    def add(self, text, **kw):
        msg = dict(id=str(self.hist.seq+1), role="user", type="message", text=text, ts=self.now*1000)
        return self.hist.add({**msg, **kw})

    def save(self, mode="both", **kw):
        args = dict(action="follow_up", mode=mode, title="All sorted?", question="How did it go?",
                    at=f.iso(self.now+2400) if mode != "phone_use" else "")
        return reminders.manage(self.db, {**args, **kw})

    async def test_both_use_one_ticket_and_one_later_question(self):
        self.save()
        self.save()
        self.assertEqual(len(f.plans(self.db, self.now)), 1)
        await self.r.sync()
        self.a.followup_hint.assert_called_once_with((self.now+1500)*1000)
        self.assertFalse(await f.prepare(self.r, True))
        self.now += 100
        ticket = await f.prepare(self.r, True)
        self.assertTrue(await f.confirm(self.r, ticket))
        self.assertFalse(await f.confirm(self.r, ticket))
        self.assertEqual(f.phone_until(self.db), 0)
        self.assertEqual(self.hist.page("owner", None, 1)[0][0]["text"], "All sorted?")
        self.now += 2300
        await f.prepare(self.r, False)
        await f.prepare(self.r, False)
        self.assertEqual(self.hist.page("owner", None, 1)[0][0]["text"], "How did it go?")
        self.assertEqual(self.a._notify.call_count, 2)
        self.assertNotIn("sorted", str(self.a._notify.call_args_list))
        self.assertEqual(f.plans(self.db, self.now), [])

    def test_call_check_migration_retains_existing_followups(self):
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.execute("""CREATE TABLE followups(id TEXT PRIMARY KEY,source INTEGER UNIQUE,message TEXT,
            second TEXT,phone_until INTEGER,due INTEGER,created INTEGER,revision TEXT,commitment TEXT,since_seq INTEGER)""")
        db.execute("INSERT INTO followups(id,message,due,phone_until) VALUES('old','Sorted?',?,0)", (self.now+60,))
        f.init(db)
        f.init(db)
        self.assertEqual(f.plans(db, self.now)[0]["id"], "old")
        self.assertIsNone(db.execute("SELECT call_number FROM followups").fetchone()[0])

    async def test_attempt_skips_pair_without_completing_commitment(self):
        number = "+12025550101"
        self.a.places = NS(call=AsyncMock(return_value={"calls": {"status": "attempted"}}))
        reminders.manage(self.db, dict(action="track", title="Call", state="pending", mode="both",
            at=f.iso(self.now+2400), question="Called?", second="Did you call?", call_number=number))
        self.assertNotIn(number, str(reminders.manage(self.db, {"action": "list"})))
        self.now += 120
        self.assertFalse(await f.prepare(self.r, True))
        self.now += 2280
        await f.prepare(self.r, False)
        self.a.places.call.assert_awaited_once()
        self.a._notify.assert_not_called()
        self.assertEqual(f.plans(self.db, self.now), [])
        self.assertEqual(reminders.manage(self.db, {"action": "list"})["commitments"][0]["state"], "pending")

    async def test_timed_recheck_uses_same_start_after_first_no_match(self):
        start, number = self.now, "+12025550101"
        self.save(call_number=number)
        self.a.places = NS(call=AsyncMock(side_effect=[
            {"calls": {"status": "no_match"}}, {"calls": {"status": "positive_duration"}}]))
        self.now += 120
        self.assertTrue(await f.confirm(self.r, await f.prepare(self.r, True)))
        self.now += 2280
        await f.prepare(self.r, False)
        self.a._notify.assert_called_once()
        self.assertEqual(f.plans(self.db, self.now), [])
        self.assertEqual(self.a.places.call.await_count, 2)
        for request in self.a.places.call.await_args_list:
            self.assertEqual(request.args[0], dict(tool="get_device_info", sections=["calls"],
                                                   call_number=number, call_since_ms=start*1000))

    async def test_unavailable_call_log_never_blocks_a_check_or_leaks_the_number(self):
        number = "+12025550101"
        self.a.places = NS(call=AsyncMock(side_effect=[
            {"calls": {"status": "unknown", "error": "android_permission_required"}}, TimeoutError()]))
        self.save(call_number=number)
        self.now += 120
        self.assertTrue(await f.confirm(self.r, await f.prepare(self.r, True)))
        self.now += 2280
        await f.prepare(self.r, False)
        self.assertEqual(self.a.places.call.await_count, 2)
        self.assertEqual(self.a._notify.call_count, 2)
        self.assertNotIn(number, str(self.a._push.call_args_list))
        self.assertNotIn(number, str(self.a._notify.call_args_list))

    async def test_replacing_call_with_another_plan_forgets_the_target(self):
        with self.assertRaises(ValueError):
            self.save(call_number="5550101")
        self.a.places = NS(call=AsyncMock())
        plan = self.save(call_number="+12025550101")
        self.save("time", id=plan["id"], title="Another question?")
        self.now += 2400
        await f.prepare(self.r, False)
        self.a.places.call.assert_not_awaited()
        self.a._notify.assert_called_once()

    async def test_resolved_after_phone_check_cancels_later_one(self):
        self.save()
        self.now += 120
        self.assertTrue(await f.confirm(self.r, await f.prepare(self.r, True)))
        self.add("Done")
        self.now += 2280
        await f.prepare(self.r, False)
        self.assertIn("Done", self.model.call_args.args[1])
        self.assertEqual(self.model.call_args.args[2], "gpt-6-luna")
        self.assertEqual(self.model.call_args.kwargs["effort"], "low")
        self.a._notify.assert_called_once()
        self.assertEqual(f.plans(self.db, self.now), [])

    async def test_fallback_and_expiry(self):
        self.save()
        self.now += 1500
        self.assertFalse(await f.prepare(self.r, True))
        self.now += 900
        await f.prepare(self.r, False)
        self.assertEqual(self.hist.page("owner", None, 1)[0][0]["text"], "All sorted?")
        self.add("Later")
        self.save("phone_use")
        self.now += 14401
        self.assertFalse(await f.prepare(self.r, True))
        await f.prepare(self.r, False)
        self.a._notify.assert_called_once()

    async def test_timed_followup_waits_through_sleep_without_expiring(self):
        self.save("both")
        until = self.now + 3 * 3600
        reminders.manage(self.db, dict(action="add", title="End nap", at=f.iso(until),
                                       urgent=True, wake_up=True, sleep_from="now"))
        self.now += 120
        self.assertFalse(await f.prepare(self.r, True))
        self.now += 2280
        await f.prepare(self.r, False)
        self.a._notify.assert_not_called()
        self.assertEqual(f.plans(self.db, self.now)[0]["at"], f.iso(until+300))
        self.now = until+299
        await f.prepare(self.r, False)
        self.a._notify.assert_not_called()
        self.now += 1
        await f.prepare(self.r, False)
        await f.prepare(self.r, False)
        self.a._notify.assert_called_once()

    async def test_waking_early_releases_due_followup_only(self):
        self.save("time")
        reminders.manage(self.db, dict(action="add", title="End nap", at=f.iso(self.now+7200),
                                       urgent=True, wake_up=True, sleep_from="now"))
        self.now += 2400
        await f.prepare(self.r, False)
        self.a._notify.assert_not_called()
        self.now += 1800
        reminders.manage(self.db, dict(action="awake"))
        self.now += 299
        await f.prepare(self.r, False)
        self.a._notify.assert_not_called()
        self.now += 1
        await f.prepare(self.r, False)
        self.a._notify.assert_called_once()

    async def test_followup_and_reminders_share_spacing_without_expiry(self):
        self.save("time")
        for i in range(4):
            reminders.manage(self.db, dict(action="add", title=f"Task {i}", at=f.iso(self.now+2400), explicit=True))
        self.now += 2400
        for i in range(4):
            await self.r.tick(False)
            await f.prepare(self.r, False)
            self.assertEqual(self.a._notify.call_count, i+1)
            self.now += 300
        await f.prepare(self.r, False)
        self.assertEqual(self.a._notify.call_count, 5)
        self.assertEqual(self.a._notify.call_args.args[0], "message")
        reminders.manage(self.db, dict(action="add", title="Next", at=f.iso(self.now), explicit=True))
        await self.r.tick(True)
        self.assertEqual(self.r.hint(), (self.now+300)*1000)
        self.assertEqual(self.a._notify.call_count, 5)

    async def test_cancel_does_not_touch_daily_alarm_or_replay_ticket(self):
        reminders.manage(self.db, dict(action="add", title="Ring", at=f.iso(self.now+3600),
                                       urgent=True, repeat="daily"))
        before = list(self.db.execute("SELECT * FROM tasks"))
        plan = self.save("phone_use")
        self.now += 120
        ticket = await f.prepare(self.r, True)
        self.assertTrue(ticket)
        self.assertEqual(reminders.manage(self.db, dict(action="cancel", id=plan["id"])), {"updated": 1})
        with self.assertRaises(ValueError):
            self.save("phone_use")
        self.assertFalse(await f.confirm(self.r, ticket))
        self.assertEqual(list(self.db.execute("SELECT * FROM tasks")), before)
        self.a._notify.assert_not_called()

    async def test_meeting_stale_ticket_and_clear(self):
        plan = self.save("phone_use")
        self.now += 120
        self.calendar.return_value = None
        self.assertFalse(await f.prepare(self.r, True))
        self.calendar.return_value = []
        ticket = await f.prepare(self.r, True)
        self.assertTrue(ticket)
        self.add("Wait until later")
        self.save("time", id=plan["id"])
        self.assertFalse(await f.confirm(self.r, ticket))
        self.assertFalse(await f.prepare(self.r, True))
        self.hist.clear_owner()
        self.assertEqual(f.plans(self.db, self.now), [])
        self.assertEqual(list(self.db.execute("SELECT * FROM followup_seen")), [])

    async def test_busy_and_guard_leave_plan_pending(self):
        self.save("time")
        for i in range(25):
            self.add(f"Different topic {i}")
        self.add("Room only", room=["other"])
        self.now += 2400
        self.a._activity_of.return_value = "busy"
        await f.prepare(self.r, False)
        self.guard.assert_not_called()
        self.a._activity_of.return_value = "idle"
        self.guard.return_value = False
        await f.prepare(self.r, False)
        self.model.assert_not_called()
        self.guard.return_value = True
        self.model.return_value = "KEEP"
        await f.prepare(self.r, False)
        payload = json.loads(self.model.call_args.args[1])
        self.assertIn("Not yet", payload["topic"])
        self.assertEqual(payload["recent_conversation"][-1], ["user", "Different topic 24"])
        self.assertNotIn("Room only", str(payload))
        self.a._notify.assert_called_once()

    def test_reject_unsafe_or_unrelated_sources(self):
        for kwargs in (dict(urgent=True), dict(repeat="daily"), dict(title="https://test"),
                       dict(at=f.iso(self.now+100)), dict(at=f.iso(self.now+99999)), dict(id="alarm-id")):
            with self.assertRaises(ValueError):
                self.save(**kwargs)
        self.now += 3600
        self.add("Room", chat="other")
        with self.assertRaises(ValueError):
            self.save("phone_use")

    async def review(self, **kwargs):
        item = dict(source=self.key, mode="now", title="Is this sorted?")
        self.model.return_value = json.dumps(dict(catch_up={**item, **kwargs}, reminders=[dict(
            source=self.key, title="Duplicate", at=f.iso(self.now+600))]))
        return await h.plan(self.r, {}, self.hist.page("owner", None, 40)[0], self.now)

    async def test_heartbeat_catches_old_reply_once_even_after_restart(self):
        self.now += 3600
        self.add("Okay", role="agent", ts=(self.now-3500)*1000)
        self.assertTrue(await self.review())
        seen = json.loads(self.model.call_args.args[1])
        self.assertIn("Not yet", str(seen["lookback"]))
        self.assertNotIn(seen["lookback"][0][1], seen["sources"])
        self.assertEqual(list(self.db.execute("SELECT * FROM tasks")), [])
        restarted = reminders.Reminders(self.a, self.r.runner, self.r.home)
        self.now += 15
        await f.prepare(restarted, False)
        self.a._notify.assert_called_once()
        self.now += 7500
        self.assertFalse(await self.review())
        self.assertEqual(f.plans(self.db, self.now), [])

    async def test_heartbeat_rejects_stale_or_unknown_and_cancelled(self):
        self.assertFalse(await self.review())
        self.now += 600
        self.assertFalse(await self.review(source="task:bogus"))
        plan = self.save()
        reminders.manage(self.db, dict(action="cancel", id=plan["id"]))
        self.assertFalse(await self.review())
        self.now += 86400
        self.assertFalse(await self.review())

    async def test_heartbeat_respects_casual_limits(self):
        self.now += 600
        self.db.execute("INSERT INTO nudges VALUES('previous',?,1)", (self.now-15,))
        self.assertFalse(await self.review())
        self.now += 7300
        self.db.executemany("INSERT INTO nudges VALUES(?,?,1)", [(x,self.now-7300) for x in ("a","b")])
        self.assertFalse(await self.review())
