"""Alarm Stop and location crossings are delivery events, never proof of completion."""
import tempfile
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import commitments, followups, reminders as r
from .adapter import _History
from .place_bridge import PlaceBridge


class AlarmFollowthrough(IsolatedAsyncioTestCase):
    def setUp(self):
        self.now = r.stamp("2030-02-01T09:00")
        self.enterContext(patch.object(r.time, "time", side_effect=lambda: self.now))
        home = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.hist = _History(home / "history.db")
        self.db = self.hist._db
        self.addCleanup(self.db.close)
        self.a = NS(_history=self.hist, _clients={}, _push=AsyncMock(), _notify=Mock(),
                    _activity_of=Mock(return_value="idle"))
        self.s = self.a.reminders = r.Reminders(self.a, NS(_is_session_running=lambda k: False), home)
        self.bridge = PlaceBridge(self.a)

    def add(self, title="Collect the parcel", minutes=10, **kwargs):
        return r.manage(self.db, dict(action="add", title=title, urgent=True,
                                      at=followups.iso(self.now + minutes * 60), **kwargs))["id"]

    def plans(self):
        return followups.plans(self.db, self.now)

    def plan(self, batch):
        plan, = self.plans()
        self.assertEqual(plan["commitment"], r.occurrence_key(batch))
        self.assertGreater(r.stamp(plan["at"]), self.now)
        return plan

    async def ring(self, **kwargs):
        key = self.add(**kwargs)
        self.now += 600
        await self.s.tick(False)
        return key, f"alarm-{key}-{self.now}"

    async def test_unanswered_stop_and_duplicate_share_a_single_future_check(self):
        _, batch = await self.ring()
        initial = self.plan(batch)
        self.now += 540  # a local snooze doesn't change the occurrence ID
        for _ in range(2):
            self.assertTrue(r.respond(self.db, batch, "done", self.now))
        self.assertEqual(self.plan(batch), initial)
        self.assertEqual(self.s.profile()["items"], [])
        self.assertEqual(self.a._notify.call_count, 1)
        self.assertEqual(r.manage(self.db, dict(action="done", id=initial["commitment"])), {"updated": 1})
        self.assertFalse(self.plans())

    async def test_phone_stops_before_first_server_tick(self):
        key = self.add()
        self.now += 600
        batch = f"alarm-{key}-{self.now}"
        self.assertTrue(r.respond(self.db, batch, "done", self.now))
        await self.s.tick(False)
        self.plan(batch)
        self.a._notify.assert_not_called()

    async def test_completion_before_stop_does_not_reopen(self):
        _, batch = await self.ring()
        plan = self.plan(batch)
        r.manage(self.db, dict(action="done", id=plan["commitment"]))
        self.assertTrue(r.respond(self.db, batch, "done", self.now))
        self.assertFalse(self.plans())

    async def test_moving_alarm_and_cancelling_series_replace_the_check(self):
        key, batch = await self.ring(repeat="daily")
        self.plan(batch)
        r.manage(self.db, dict(action="later", id=key, at=followups.iso(self.now + 600)))
        self.assertFalse(self.plans())
        self.now += 600
        await self.s.tick(False)
        latest = f"alarm-{key}-{self.now}"
        self.assertTrue(r.respond(self.db, latest, "done", self.now))
        self.assertEqual(self.s.profile()["items"][0]["next_ms"], (self.now + 86400) * 1000)
        self.plan(latest)
        self.assertTrue(r.respond(self.db, batch, "done", self.now))
        self.plan(latest)
        r.manage(self.db, dict(action="cancel", id=key))
        self.assertFalse(self.plans())

    async def test_edit_from_phone_drops_obsolete_plan(self):
        _, batch = await self.ring()
        self.plan(batch)
        old, = self.s.profile()["items"]
        self.assertTrue(self.s.edit(dict(original=old, title="Parcel", time_ms=(self.now + 3600) * 1000)))
        self.assertFalse(self.plans())

    async def test_no_wake_or_plain_clock_alarm_checks(self):
        for args in (dict(title="Morning", wake_up=True), dict(title="Wake up"), dict(title="Alarm")):
            _, batch = await self.ring(**args)
            self.assertTrue(r.respond(self.db, batch, "done", self.now))
        self.assertFalse(self.plans())

    async def test_medication_question_neutral_once_before_next_matching_alarm(self):
        next_due = self.now + 12 * 3600
        self.add(title="Take your tablets", repeat="daily", minutes=720)
        with patch.object(commitments, "arm", wraps=commitments.arm) as arm:
            _, batch = await self.ring(title="Take your tablets", repeat="daily")
            self.assertEqual(arm.call_args.kwargs["expires"], next_due)
        r.respond(self.db, batch, "done", self.now)
        plan = self.plan(batch)
        self.assertEqual(plan["title"], commitments.NEUTRAL_CHECK)
        self.now = r.stamp(plan["at"])
        with patch.object(followups, "still_needed", return_value=True):
            await followups.prepare(self.s, phone=False)
        self.assertFalse(self.plans())
        self.assertEqual(self.a._push.await_args.args[0]["text"], commitments.NEUTRAL_CHECK)
        self.assertEqual(len(self.s.profile()["items"]), 2)

    async def test_multiline_place_text_keeps_status_prompt_out_of_task_title(self):
        frame = dict(id="c"*32, text="  Pick up milk\nfrom shop  ", reminder=True,
                     checkin=r.checkin("Got it?", ["Yes", "Later"]))
        await self.bridge.message(frame, None)
        plan = self.plan("place-" + frame["id"])
        title, = self.db.execute("SELECT title FROM commitments WHERE id=?", (plan["commitment"],)).fetchone()
        self.assertEqual(title, "Pick up milk from shop")

    async def test_place_delivery_retry_and_explicit_snooze(self):
        frame = dict(id="a"*32, text="Pick up milk", reminder=True)
        batch = "place-" + frame["id"]
        for _ in range(2):
            await self.bridge.message(frame, None)
        self.plan(batch)
        due = self.now + 1800
        result = await self.s.snooze(dict(batch=batch, until=due*1000, label="In half an hour"))
        self.assertTrue(result["ok"])
        await self.bridge.message(frame, None)
        self.assertFalse(self.plans())
        self.assertEqual(self.db.execute("SELECT title,next,urgent FROM tasks").fetchall(),
                         [("Pick up milk", due, 0)])

    async def test_location_status_is_not_a_task_and_urgent_crossing_rolls_back_cleanly(self):
        await self.bridge.message(dict(id="a"*32, text="Message delivered"), None)
        self.assertFalse(self.plans())
        frame = dict(id="b"*32, text="Return borrowed keys", reminder=True, urgent=True)
        batch = "place-" + frame["id"]
        with patch.object(commitments, "arm", side_effect=RuntimeError), self.assertRaises(RuntimeError):
            await self.bridge.message(frame, None)
        self.assertIsNone(self.hist.get(batch))
        self.assertEqual(self.hist.seq, 1)
        await self.bridge.message(frame, None)
        self.plan(batch)

    def test_common_medication_phrases(self):
        for text in ("Take tablets", "Did you take your meds?", "दवा ली?", "गोळी घेतली?", "dawai li?"):
            self.assertTrue(commitments.medicine_check("", text))
        self.assertFalse(commitments.medicine_check("Collect the parcel", "Bring keys"))
