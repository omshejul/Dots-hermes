import asyncio
import json
import sqlite3
import tempfile
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import heartbeat, reminder_voice
from . import reminders as r


class Tests(IsolatedAsyncioTestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        home = Path(self.tmp.name)
        (home / "config.yaml").write_text("model: {default: sol}")
        self.db = sqlite3.connect(":memory:", isolation_level=None)
        self.addCleanup(self.db.close)
        self.now = r.stamp("2030-02-01T09:00")
        clock = patch.object(r.time, "time", side_effect=lambda: self.now)
        clock.start()
        self.addCleanup(clock.stop)
        self.hist = NS(
            _db=self.db, page=Mock(return_value=([], False)), seq=13, add=lambda e: e
        )
        self.a = NS(
            _history=self.hist, _clients={},
            _activity_of=Mock(return_value="idle"),
            _push=AsyncMock(),
            _notify=Mock(),
        )
        self.s = r.Reminders(self.a, NS(_is_session_running=lambda k: False), home)
        self.allowed = self.enterContext(patch.object(heartbeat, "allowed", return_value=True))
        comp = patch.object(reminder_voice, "compose", return_value="Call mum")
        self.compose = comp.start()
        self.addCleanup(comp.stop)

    async def test_call_fallback_only_once(self):
        await self.s.immediate(dict(title="Collect tickets", voice_call=True))
        frame = self.a._push.await_args.args[0]
        self.assertEqual(frame["type"], "voice_call")
        self.now += 49
        await self.s.expire_calls()
        self.a._push.assert_awaited_once()
        self.now += 2
        await self.s.expire_calls()
        await self.s.expire_calls()
        self.assertEqual(self.a._push.await_count, 2)
        note = self.a._push.await_args.args[0]
        self.assertEqual(note["chat"], "owner")
        self.assertEqual(note["text"], "Missed audio call")
        self.assertEqual(note["audio_call"], dict(direction="incoming", duration_s=0, missed=True,
                                                  summary="I called to remind you about this: Collect tickets"))
        self.a._notify.assert_called_with("message", frame["id"], note["text"])

    async def test_answer_cancels_call_fallback(self):
        result = r.manage(self.db, dict(action="add", title="Tickets", at="2030-02-01T09:10",
                                        explicit=True, voice_call=True))
        self.assertTrue(result["voice_call"])
        self.now += 610
        await self.s.tick(True)
        event = self.a._push.await_args.args[0]
        self.assertEqual(event["type"], "voice_call")
        await self.s.call_result(dict(action="answered", batch=event["id"]))
        self.now += 90
        await self.s.expire_calls()
        self.a._push.assert_awaited_once()

    def test_profile_edit(self):
        self.add()
        old = self.s.profile()["items"][0]
        edit = dict(original=old, title="New")
        self.assertTrue(self.s.edit(edit))
        self.assertFalse(self.s.edit(edit))
        current, = self.s.profile()["items"]
        self.assertFalse(current["exact"])
        edit.update(original=current, time_ms=self.now*1000)
        self.assertFalse(self.s.edit(edit))
        edit.update(time_ms=(self.now+600)*1000)
        self.assertTrue(self.s.edit(edit))
        self.assertEqual(self.s.profile()["items"], [dict(current, exact=True, next_ms=edit["time_ms"])])

    def add(self, title="Call mum", explicit=False):
        return r.manage(
            self.db,
            {
                "action": "add",
                "title": title,
                "at": r.datetime.fromtimestamp(self.now, r.IST).isoformat(),
                "explicit": explicit,
            },
        )

    async def test_profile_changes_even_if_first_due_time_stays_the_same(self):
        self.a._clients = {"phone": {"profile_reminders": True}, "web": {"web":"session", "profile_reminders": True}, "old": {}}
        self.add(explicit=True)
        await self.s.sync()
        self.a._push.reset_mock()
        self.add("Bring keys", explicit=True)
        await self.s.sync()
        await self.s.sync()
        self.a._push.assert_awaited_once_with(self.s.profile(), "phone")
        self.assertEqual(len(self.s.profile()["items"]), 2)
        self.db.execute("DELETE FROM tasks")
        await self.s.sync()
        self.assertEqual(self.s.profile()["items"], [])

    async def test_opportunity(self):
        first = self.add()
        self.assertEqual(first["status"], "saved")
        self.assertTrue(first["scheduled"])
        self.assertEqual(self.add(explicit=True), dict(first, status="matched"))
        await self.s.tick(False)
        self.allowed.return_value = False
        await self.s.tick(True)
        self.compose.assert_not_called()
        self.allowed.return_value = True
        await self.s.tick(True)
        await self.s.tick(True)
        self.a._notify.assert_called_once()
        self.assertEqual(self.s.hint(), 0)
        topic, = r.manage(self.db, {"action":"list"})["commitments"]
        self.assertEqual(topic["state"], "pending")
        self.assertFalse(topic["ready"])
        self.assertFalse(self.add()["scheduled"])

    async def test_scheduled_fallback(self):
        self.add()
        self.now += 1801
        await self.s.tick(False)
        self.a._notify.assert_called_once()

    async def test_busy_or_recent(self):
        self.add()
        self.a._activity_of.return_value = "typing"
        await self.s.tick(True)
        self.a._activity_of.return_value = "idle"
        self.hist.page.return_value = (
            [{"type": "message", "ts": self.now * 1000}],
            False,
        )
        await self.s.tick(True)
        self.compose.assert_not_called()

    async def test_quiet(self):
        self.now = r.stamp("2030-02-01T22:01")
        self.add()
        await self.s.tick(True)
        self.compose.assert_not_called()
        self.add("alarm", True)
        await self.s.tick(False)
        self.a._notify.assert_called_once()

    async def test_composer_outage_and_skip_leave_future_times(self):
        task = self.add()
        self.compose.side_effect = [TimeoutError(), "SKIP"]
        await self.s.tick(True)
        self.assertEqual(self.db.execute("SELECT next FROM tasks").fetchone()[0], self.now+300)
        self.now += 300
        await self.s.tick(True)
        check, = r.followups.plans(self.db, self.now)
        self.assertEqual(check["commitment"], task["id"])
        self.assertGreater(r.stamp(check["at"]), self.now)
        self.a._notify.assert_not_called()

    async def test_budget(self):
        for i in range(4):
            self.add(str(i))
            await self.s.tick(True)
            self.now += 7201
        self.assertEqual(self.a._notify.call_count, 3)

    async def test_cooldown_and_silence(self):
        self.add()
        await self.s.tick(True)
        self.add("Other")
        await self.s.tick(True)
        self.compose.assert_called_once()
        self.now += 7201
        self.compose.return_value = "SKIP"
        await self.s.tick(True)
        self.a._notify.assert_called_once()
        self.assertEqual(self.compose.call_count, 2)

    async def test_same_first_word_keeps_independent_actions(self):
        self.hist.add = Mock(side_effect=lambda event: event)
        self.add(explicit=True)
        self.add("Call dad", explicit=True)
        await self.s.tick(False)
        kind, batch, body = self.a._notify.call_args.args
        self.assertEqual(kind, "reminder")
        self.assertFalse(self.a._push.await_args.args[0]["reminder_group"])
        self.assertNotIn("reminder_group", self.hist.add.call_args.args[0])
        self.assertTrue(r.respond(self.db, batch, "done", self.now))
        self.assertFalse(r.respond(self.db, batch, "done", self.now))
        other, = self.s.profile()["items"]
        self.assertNotIn(other["title"], body)
        self.now += 299
        await self.s.tick(False)
        self.a._notify.assert_called_once()
        self.now += 1
        await self.s.tick(False)
        self.assertIn(other["title"], self.a._notify.call_args.args[-1])
        self.assertTrue(r.respond(self.db, self.a._notify.call_args.args[1], "later", self.now))
        self.now += 7200
        await self.s.tick(True)
        self.assertTrue(
            r.respond(self.db, self.a._notify.call_args.args[1], "tomorrow", self.now)
        )
        self.now = r.stamp("2030-02-02T09:00")
        await self.s.tick(True)
        self.assertTrue(
            r.respond(self.db, self.a._notify.call_args.args[1], "done", self.now)
        )
        self.assertEqual(self.s.hint(), 0)

    async def test_race(self):
        self.add()

        def incoming(*args):
            self.hist.seq += 1
            return "Reminder"

        self.compose.side_effect = incoming
        await self.s.tick(True)
        self.a._notify.assert_not_called()

    async def test_edit(self):
        task = self.add()
        self.assertEqual(
            r.manage(
                self.db, {"action": "later", "id": task["id"], "at": "2030-02-02"}
            )["updated"],
            1,
        )
        self.assertEqual(self.s.hint(), r.stamp("2030-02-02") * 1000)
        r.manage(self.db, {"action": "done", "id": task["id"]})
        self.assertEqual(self.s.hint(), 0)

    async def test_exact_time_uses_stored_title(self):
        self.add(explicit=True)
        await self.s.tick(False)
        self.allowed.assert_not_called()
        self.compose.assert_not_called()
        self.assertEqual("Reminder: Call mum", self.a._notify.call_args.args[-1])

    def wake(self, **changes):
        return r.manage(self.db, dict(dict(action="add", title="Get up", at="2030-02-01T10:30",
                                           urgent=True, wake_up=True), **changes))

    async def test_explicit_wake_holds_old_and_new_reminders_but_not_alarms(self):
        first = self.add("First", explicit=True)
        wake = self.wake()
        self.assertEqual(self.wake(), dict(wake, status="matched"))
        self.assertEqual(wake["sleep_from"], "2030-01-31T23:00:00+05:30")
        second = self.add("Second", explicit=True)
        self.assertEqual(r.stamp(second["postponed_until"]), r.stamp(wake["at"]) + 600)
        tasks = {t["id"]: t for t in r.manage(self.db, {"action":"list"})["tasks"]}
        self.assertEqual(r.stamp(tasks[first["id"]]["postponed_until"]), r.stamp(wake["at"]) + 300)
        self.assertEqual(tasks[first["id"]]["at"], first["at"])
        self.assertEqual(self.s.hint(), (r.stamp(wake["at"])+300)*1000)
        alarm = self.wake(title="Urgent", wake_up=False, at="2030-02-01T09:02")
        self.now += 120
        await self.s.tick(True)
        self.a._notify.assert_called_once_with("reminder", f"alarm-{alarm['id']}-{self.now}", "Urgent")
        self.assertNotIn("wake_up", self.a._push.await_args.args[0])
        self.now = r.stamp(wake["at"])
        for seconds, count in [(0,2), (299,2), (1,3), (299,3), (1,4)]:
            self.now += seconds
            await self.s.tick(False)
            self.assertEqual(self.a._notify.call_count, count)
        events = [c.args[0] for c in self.a._push.await_args_list]
        self.assertTrue(events[1]["wake_up"])
        self.assertCountEqual([e["text"] for e in events[2:]], ["Reminder: First", "Reminder: Second"])
        self.assertEqual(self.s.hint(), 0)

    async def test_early_wake_leaves_daily_alarm_intact_and_resets_next_night(self):
        wake = self.wake(repeat="daily")
        self.add(explicit=True)
        await self.s.tick(False)
        self.a._notify.assert_not_called()
        self.assertEqual(r.manage(self.db, dict(action="awake")), {"updated":1})
        self.assertEqual(r.manage(self.db, dict(action="awake")), {"updated":0})
        self.assertIsNone(r.wake_until(self.db, self.now))
        self.now += 299
        await self.s.tick(False)
        self.a._notify.assert_not_called()
        self.now += 1
        await self.s.tick(False)
        self.a._notify.assert_called_once()
        alarm, = self.s.profile()["items"]
        self.assertTrue(alarm["wake_released"])
        self.now = r.stamp(wake["at"])
        await self.s.tick(False)
        self.assertTrue(self.a._push.await_args.args[0]["wake_up"])
        self.assertTrue(r.respond(self.db, self.a._notify.call_args.args[1], "done", self.now))
        self.assertIsNone(r.wake_until(self.db, self.now))
        alarm, = self.s.profile()["items"]
        self.assertFalse(alarm["wake_released"])
        self.assertEqual(r.wake_until(self.db, self.now+23*3600), self.now+86400)

    async def test_wake_stop_starts_grace_again_even_after_restart(self):
        alarm = self.wake()
        self.add(explicit=True)
        self.now = r.stamp(alarm["at"])
        await self.s.tick(False)
        self.now += 100
        self.assertTrue(r.respond(self.db, self.a._notify.call_args.args[1], "done", self.now))
        r.init(self.db)
        self.now += 299
        await self.s.tick(True)
        self.a._notify.assert_called_once()
        self.now += 1
        await self.s.tick(True)
        self.assertEqual(self.a._notify.call_count, 2)

    async def test_priority_then_oldest_and_real_delivery_spacing_after_late_start(self):
        for title, priority in (("Flexible",0), ("First",1), ("Second",1), ("Train",2)):
            r.manage(self.db, dict(action="add", title=title, priority=priority,
                                   at=r.followups.iso(self.now), explicit=True))
        visible = self.s.profile()["items"]
        self.assertEqual([t["title"] for t in visible], ["Train", "First", "Second", "Flexible"])
        self.assertEqual([t["next_ms"] for t in visible], [(self.now+300*i)*1000 for i in range(4)])
        self.now += 3600
        await self.s.tick(False)
        self.assertEqual(self.a._notify.call_args.args[-1], "Reminder: Train")
        self.assertTrue(r.manage(self.db, dict(action="cancel", id=visible[1]["id"]))["updated"])
        self.assertEqual(self.s.hint(), (self.now+300)*1000)
        self.now += 299
        await self.s.tick(True)
        self.a._notify.assert_called_once()
        self.now += 1
        await self.s.tick(False)
        self.assertEqual(self.a._notify.call_args.args[-1], "Reminder: Second")
        self.assertEqual(self.s.hint(), (self.now+300)*1000)

    async def test_ringing_alarm_ignores_spacing(self):
        self.add(explicit=True)
        await self.s.tick(False)
        self.wake(wake_up=False, at=r.followups.iso(self.now+60))
        self.now += 60
        await self.s.tick(False)
        self.assertTrue(self.a._push.await_args.args[0]["urgent"])
        self.assertEqual(self.a._notify.call_count, 2)

    def test_wake_recalculates_on_edit_and_cancel_and_survives_restart(self):
        item = self.wake()
        r.init(self.db)
        later = "2030-02-01T11:00"
        r.manage(self.db, dict(action="later", id=item["id"], at=later))
        self.assertEqual(r.wake_until(self.db, self.now), r.stamp(later))
        old, = self.s.profile()["items"]
        old.pop("wake_up")
        old.pop("wake_released")
        self.assertEqual(old.pop("sleep_ms"), (r.stamp(later) - r.stamp(item["sleep_from"])) * 1000)
        sooner = self.now + 600
        self.assertTrue(self.s.edit(dict(title=old["title"], original=old, time_ms=sooner*1000)))
        self.assertEqual(r.wake_until(self.db, self.now), sooner)
        r.manage(self.db, dict(action="cancel", id=item["id"]))
        self.assertIsNone(r.wake_until(self.db, self.now))

    async def test_distant_alarm_leaves_daytime_alone_and_explicit_nap_can_start_now(self):
        wake = self.wake(at="2030-02-02T09:00")
        self.add(explicit=True)
        await self.s.tick(False)
        self.a._notify.assert_called_once()
        future = r.manage(self.db, dict(action="add", title="Morning keys", at="2030-02-02T08:00", explicit=True))
        self.assertEqual(r.stamp(future["postponed_until"]), r.stamp(wake["at"])+300)
        self.assertEqual(self.s.hint(), (r.stamp(wake["at"])+300)*1000)
        self.now = r.stamp("2030-02-01T13:00")
        nap = self.wake(at="2030-02-01T15:30", sleep_from="now")
        self.assertEqual(r.stamp(nap["sleep_from"]), self.now)
        self.assertEqual(r.wake_until(self.db, self.now), r.stamp(nap["at"]))
        r.manage(self.db, dict(action="later", id=nap["id"], at="2030-02-01T16:00"))
        self.assertEqual(r.wake_until(self.db, self.now), r.stamp("2030-02-01T16:00"))
        self.assertIsNone(r.wake_until(self.db, self.now+4*3600))
        self.assertEqual(r.wake_until(self.db, self.now+17*3600), r.stamp("2030-02-02T09:00"))

    def test_wake_requires_explicit_alarm_and_bounded_sleep(self):
        self.wake(wake_up=False)
        self.assertIsNone(r.wake_until(self.db, self.now))
        for change in (dict(urgent=False), dict(wake_up=False, sleep_from="now"),
                       dict(sleep_from="2030-01-31T22:00"), dict(sleep_from="2030-02-01T10:31")):
            with self.assertRaises(ValueError):
                self.wake(**change)
        self.assertTrue(self.wake()["wake_up"])
        self.assertEqual(len(self.s.profile()["items"]), 1)

    async def test_wake_request_during_composition_holds_pending_task(self):
        self.add()
        async def simulate(fn, *args):
            if fn is self.compose:
                self.wake()
            return fn(*args)

        with patch.object(asyncio, "to_thread", simulate):
            await self.s.tick(True)
        self.compose.assert_called_once()
        self.a._notify.assert_not_called()
        self.assertEqual(self.s.hint(), r.stamp("2030-02-01T10:35")*1000)

    async def test_evening_and_morning_do_not_force_retries(self):
        self.add()
        await self.s.tick(True)
        self.assertEqual(self.s.hint(), 0)
        self.now = r.stamp("2030-02-01T18:35")
        await self.s.tick(False)
        self.now = r.stamp("2030-02-02T08:35")
        await self.s.tick(True)
        self.a._notify.assert_called_once()
        r.followups.maintain(self.db, self.now)
        listing = r.manage(self.db, {"action":"list"})
        topic, = listing["commitments"]
        plan, = listing["followups"]
        self.assertFalse(topic["ready"])
        self.assertEqual(plan["commitment"], topic["id"])
        self.assertGreater(r.stamp(plan["at"]), self.now)

    async def test_urgent_is_single_and_independent_of_busy_chat(self):
        self.add(explicit=True)
        r.manage(self.db, dict(action="add", title="Call Mum now", at="2030-02-01T09:01",
                               urgent=True, description="Bring keys", question="Called Mum?", options=["Yep", "Not yet"]))
        self.now += 61
        alarm = next(t for t in self.s.profile()["items"] if t.get("urgent"))
        self.a._activity_of.return_value = "typing"
        await self.s.tick(False)
        await self.s.tick(False)
        self.a._notify.assert_called_once()
        batch = self.a._notify.call_args.args[1]
        self.assertEqual(batch, f"alarm-{alarm['id']}-{alarm['next_ms']//1000}")
        self.assertEqual(self.a._push.call_args.args[0]["description"], "Bring keys")
        self.assertEqual(alarm["checkin"], r.checkin("Called Mum?", ["Yep", "Not yet"]))
        self.assertTrue(alarm["checkin"])
        self.assertEqual(self.a._push.call_args.args[0]["checkin"], alarm["checkin"])
        self.assertTrue(r.respond(self.db,batch,"done",self.now))
        self.assertEqual(len(self.s.profile()["items"]),1)

    async def test_planner_links_only_normal_reminders_and_reconciles(self):
        from . import heartbeat as h
        rows = [dict(id="a",list="L",etag="v1",title="Pick up keys",status="needsAction",due="2030-02-01")]
        source = "task:"+h.key("a","2030-02-01","Pick up keys",None)
        choices = dict(question="Got them?", options=["Yes", "Not yet"])
        reply = json.dumps([dict(source=source,title="Keys",at="2030-02-01T10:00",urgent=True, **choices)])
        with patch.object(reminder_voice, "isolated_reply", return_value=reply):
            for _ in range(2):
                await h.plan(self.s, {"tasks": rows}, [], self.now)
            items = r.manage(self.db,{"action":"list"})["tasks"]
            self.assertEqual(len(items),1)
            self.assertFalse(items[0]["urgent"])
            self.assertEqual(self.db.execute("SELECT checkin FROM tasks").fetchone(), (r.checkin(**choices),))
            self.assertEqual(self.db.execute("SELECT list_id,task_id,etag FROM task_links").fetchall(), [("L","a","v1")])
            rows[0]["status"]="completed"
            await h.sync_tasks(self.s, rows, self.now)
            await h.plan(self.s, {"tasks": rows}, [], self.now)
            self.assertFalse(self.s.profile()["items"])

    async def test_call_planner(self):
        rows = [dict(id="a", title="Collect keys", status="needsAction", due="2030-02-01")]
        source = "task:" + heartbeat.key("a", "2030-02-01", "Collect keys", None)
        reply = json.dumps([dict(source=source, title="Keys", at="2030-02-01T09:30", voice_call=True)])
        with patch.object(reminder_voice, "isolated_reply", return_value=reply):
            await heartbeat.plan(self.s, {"tasks": rows}, [], self.now)
        self.assertEqual(self.db.execute("SELECT voice_call FROM tasks").fetchone(), (1,))

    async def test_schedule_without_reminders(self):
        from . import heartbeat as h
        self.s.a.heartbeat_schedule = h.HeartbeatSchedule(self.db)
        with patch.object(reminder_voice, "isolated_reply", return_value='{"next_minutes":120,"reminders":[]}') as reply:
            await h.plan(self.s, {"outlook":[("2030-04-01","Trip","abc")]}, [], self.now)
            self.assertIn("event:abc",reply.call_args.args[1])
            self.assertEqual(self.s.a.heartbeat_schedule.interval(self.now),120)
            self.assertFalse(self.s.profile()["items"])

    def test_ordinary_profile_retains_reply_choices_through_legacy_edit(self):
        r.manage(self.db, dict(action="add", title="Keys", at="2030-02-01T11:30", explicit=True,
                               question="Ready?", options=["Yes", "Later"]))
        old, = self.s.profile()["items"]
        prompt = old.pop("checkin")
        self.assertEqual(json.loads(prompt)["options"], ["Yes", "Later"])
        self.assertTrue(self.s.edit(dict(original=old, title="House keys", period=0)))
        item, = self.s.profile()["items"]
        self.assertEqual(item["checkin"], prompt)
        self.assertFalse(self.s.edit(dict(original=dict(item, checkin=""), title="Stale")))

    async def test_daily_chimes_keep_both_slots_through_conversion_delivery_and_done(self):
        for clock in ("10:30", "21:30"):
            args = dict(action="add", title="Tablets", at="2030-02-01T"+clock, repeat="daily",
                        priority=2, description="Routine", question="All set?", options=["Done", "Later"])
            alarm = r.manage(self.db, dict(args, urgent=True))
            old = next(i for i in self.s.profile()["items"] if i["id"] == alarm["id"])
            self.assertTrue(self.s.edit(dict(original=old, title=old["title"], urgent=False, period=1)))
            self.assertEqual(r.manage(self.db, args), dict(alarm, status="matched", urgent=False))
        for day in ("01", "02"):
            for clock in ("10:30", "21:30"):
                self.now = r.stamp(f"2030-02-{day}T{clock}") + 80
                await self.s.tick(False)
                r.init(self.db)
                await self.s.tick(True)
                event = self.a._push.await_args.args[0]
                self.assertTrue(event["reminder"])
                self.assertFalse(event.get("urgent") or event["id"].startswith("alarm-"))
                self.assertEqual(event["text"], "Reminder: Tablets\nRoutine\nAll set?")
                self.assertEqual(json.loads(event["checkin"])["options"], ["Done", "Later"])
                plan, = r.followups.plans(self.db, self.now)
                self.assertEqual(plan["title"], r.commitments.NEUTRAL_CHECK)
                if clock == "10:30":
                    self.assertTrue(r.respond(self.db, event["id"], "done", self.now))
                    self.assertFalse(r.respond(self.db, event["id"], "done", self.now))
                else:
                    self.assertEqual(r.manage(self.db, dict(action="done", id=plan["commitment"])), {"updated": 1})
                self.assertFalse(r.followups.plans(self.db, self.now))
        self.assertEqual(self.a._notify.call_count, 4)
        self.compose.assert_not_called()
        items = self.s.profile()["items"]
        self.assertEqual([i["next_ms"] for i in items],
                         [r.stamp("2030-02-03T"+t)*1000 for t in ("10:30", "21:30")])
        self.assertTrue(all(i["exact"] and not i["urgent"] and i["period"] == 1 for i in items))

    def test_legacy_alarm_downgrade_preserves_repeat_unless_intentionally_changed(self):
        for independent in (False, True):
            task = r.manage(self.db, dict(action="add", title=f"Alarm {independent}",
                                          at="2030-02-01T10:30", urgent=True, repeat="daily"))
            old = next(i for i in self.s.profile()["items"] if i["id"] == task["id"])
            edit = dict(original=old, title=old["title"], urgent=False, period=0)
            if independent:
                edit["independent_repeat"] = True
            self.assertTrue(self.s.edit(edit))
            current = next(i for i in self.s.profile()["items"] if i["id"] == task["id"])
            self.assertFalse(current.get("urgent"))
            self.assertEqual(current.get("period", 0), 0 if independent else 1)

    async def test_sleep_spanning_two_slots_only_shows_the_latest_one(self):
        self.wake(at="2030-02-01T22:00", sleep_from="2030-02-01T10:00")
        for clock in ("10:30", "21:30"):
            r.manage(self.db, dict(action="add", title="Tablets", description=clock,
                                   at="2030-02-01T"+clock, repeat="daily"))
        for clock in ("20:30", "21:30"):
            self.now = r.stamp("2030-02-01T"+clock)
            await self.s.tick(True)
        self.a._notify.assert_not_called()
        r.manage(self.db, dict(action="awake"))
        for _ in range(2):
            self.now += r.PACE
            await self.s.tick(False)
        self.a._notify.assert_called_once()
        self.assertEqual(self.a._notify.call_args.args[-1], "Reminder: Tablets\n21:30")
        self.assertEqual([i["next_ms"] for i in self.s.profile()["items"] if not i.get("urgent")],
                         [r.stamp("2030-02-02T"+t)*1000 for t in ("10:30", "21:30")])

    async def test_weekly_chime_waits_through_sleep_without_moving_the_series(self):
        self.wake(at="2030-02-01T12:00", sleep_from="now")
        args = dict(action="add", title="Practice", at="2030-02-01T09:10", repeat="weekly")
        first = r.manage(self.db, args)
        self.assertTrue(first["explicit"])
        self.assertEqual(r.manage(self.db, dict(args, at="2030-02-08T09:10")), dict(first, status="matched"))
        self.now = r.stamp("2030-02-01T11:45")
        await self.s.tick(True)
        self.a._notify.assert_not_called()
        self.assertEqual(r.manage(self.db, dict(action="awake")), {"updated": 1})
        self.now += r.PACE
        await self.s.tick(False)
        self.a._notify.assert_called_once()
        item = next(i for i in self.s.profile()["items"] if i["id"] == first["id"])
        self.assertEqual((item["period"], item["next_ms"]), (7, r.stamp("2030-02-08T09:10")*1000))
        self.assertTrue(self.s.edit(dict(original=item, title="Weekly class", period=7)))
        self.assertFalse(r.followups.plans(self.db, self.now))
        self.now = r.stamp("2030-02-10T09:00")
        item = next(i for i in self.s.profile()["items"] if i["id"] == first["id"])
        self.assertEqual(item["next_ms"], r.stamp("2030-02-15T09:10")*1000)
        self.assertTrue(self.s.edit(dict(original=item, title=item["title"], period=0, urgent=False)))
        item = next(i for i in self.s.profile()["items"] if i["id"] == first["id"])
        self.assertNotIn("period", item)

    async def test_chime_retry_rolls_back_occurrence_and_rejects_repeating_voice_calls(self):
        args = dict(action="add", title="Practice", at="2030-02-01T09:01", repeat="daily", explicit=True)
        with self.assertRaises(ValueError):
            r.manage(self.db, dict(args, voice_call=True))
        task = r.manage(self.db, args)
        with self.assertRaises(ValueError):
            r.manage(self.db, dict(args, repeat="once", voice_call=True))
        self.now += 60
        with patch.object(self.hist, "add", side_effect=sqlite3.IntegrityError), self.assertRaises(sqlite3.IntegrityError):
            await self.s.tick(False)
        self.assertEqual(self.db.execute("SELECT id,next FROM tasks").fetchall(), [(task["id"], self.now)])
        self.assertFalse(r.followups.plans(self.db, self.now))
        await self.s.tick(False)
        self.a._notify.assert_called_once()
        r.manage(self.db, dict(action="cancel", id=task["id"]))
        self.assertFalse(r.followups.plans(self.db, self.now))
        self.assertFalse(self.s.profile()["items"])
        self.assertEqual([row[0] for row in self.db.execute("SELECT label FROM chat_actions ORDER BY rowid")],
                         ["Daily reminder set", "Recurring reminder cancelled"])

    async def test_twice_daily_dismiss_retry_and_cancel(self):
        for clock in ("10:30","21:30"):
            args = dict(action="add",title="Tablets",urgent=True,at="2030-02-01T"+clock)
            first = r.manage(self.db,args)
            daily = r.manage(self.db,dict(args,repeat="daily"))
            self.assertEqual(daily, dict(first, repeat="daily", status="saved"))
            self.assertEqual(r.manage(self.db,dict(args,repeat="daily")), dict(daily, status="matched"))
        self.assertEqual(len(self.s.profile()["items"]),2)
        self.a._activity_of.return_value="typing"
        for day in ("01","02","03"):
            for clock in ("10:30","21:30"):
                self.now = r.stamp("2030-02-"+day+"T"+clock)
                await self.s.tick(False)
                await self.s.tick(False)
                event = self.a._push.call_args.args[0]
                self.assertEqual(event["at"],self.now*1000)
                self.assertEqual(event["period"],1)
                for _ in range(2):
                    self.assertTrue(r.respond(self.db,event["id"],"done",self.now+540))
                self.assertEqual(len(self.s.profile()["items"]),2)
        self.assertEqual(self.a._notify.call_count,6)
        tasks = r.manage(self.db,{"action":"list"})["tasks"]
        self.assertTrue(all(i["repeat"]=="daily" and "2030-02-04" in i["at"] for i in tasks))
        r.manage(self.db,dict(action="cancel",id=tasks[0]["id"]))
        self.assertEqual(len(self.s.profile()["items"]),1)

    def test_retries_match_same_time_in_cycle(self):
        for repeat, retry in (("daily", "02"), ("weekly", "08")):
            args = dict(action="add", title=repeat, urgent=True, repeat=repeat, at="2030-02-01T10:30")
            first = r.manage(self.db, args)
            self.assertNotIn("tasks", first)
            again = r.manage(self.db, dict(args, title=repeat.upper(), at=f"2030-02-{retry}T10:30", description="changed"))
            self.assertEqual(again, dict(first, status="matched"))
        other = r.manage(self.db, dict(args, at="2030-02-02T10:30"))
        self.assertEqual(other["status"], "saved")
        self.assertEqual(len(r.manage(self.db, {"action":"list"})["tasks"]), 3)

    async def test_alarm_history_failure_retries(self):
        r.manage(self.db, dict(action="add", title="Keys", urgent=True, repeat="daily", at="2030-02-01T09:01"))
        self.now += 60

        def fail(event):
            self.hist.seq += 1
            raise sqlite3.IntegrityError()

        with patch.object(self.hist, "add", fail), self.assertRaises(sqlite3.IntegrityError):
            await self.s.tick(False)
        self.assertEqual(self.hist.seq, 13)
        self.assertEqual(self.db.execute("SELECT batch,last FROM tasks").fetchone(), (None, 0))
        self.a._notify.assert_not_called()
        await self.s.tick(False)
        await self.s.tick(False)
        self.a._notify.assert_called_once()

    async def test_weekly_downtime_and_edit(self):
        r.manage(self.db,dict(action="add",title="Keys",urgent=True,at="2030-02-01T10:30",repeat="weekly"))
        self.now = r.stamp("2030-02-17T08:00")
        await self.s.tick(False)
        self.a._notify.assert_not_called()
        item, = self.s.profile()["items"]
        self.assertEqual(item["next_ms"],r.stamp("2030-02-22T10:30")*1000)
        self.assertTrue(self.s.edit(dict(original=item,title="Keys",urgent=True,period=1)))
        self.assertEqual(self.s.profile()["items"][0]["period"],1)
        self.assertFalse(self.s.edit(dict(original=item,title="Keys",urgent=True,period=0)))

    async def test_history_only_records_confirmed_changes_and_replays_without_push(self):
        events = {}
        self.hist.get = events.get
        self.hist.add = lambda e: events.setdefault(e["id"], e)
        task = self.add(explicit=True)
        self.add(explicit=True)
        r.manage(self.db, dict(action="list"))
        r.manage(self.db, dict(action="later", id=task["id"], at="2030-02-02T10:30"))
        self.assertFalse(r.respond(self.db, "stale", "done", self.now))
        for _ in range(2):
            r.manage(self.db, dict(action="cancel", id=task["id"]))
        # Simulate a restart between appending and deleting one outbox row.
        await self.s.flush_actions()
        self.assertEqual(["Reminder set", "Reminder rescheduled", "Reminder cancelled"],
                         [e["label"] for e in events.values()])
        self.assertIn("10:30 AM IST", list(events.values())[1]["detail"])
        self.assertTrue(all(set(e) == {"id","type","chat","label","detail","ts"} and
                            e["type"] == "action" and e["chat"] == "owner" for e in events.values()))
        self.db.execute("INSERT INTO chat_actions VALUES(?,?,?,?)", (next(iter(events)), "duplicate", "task", 42))
        await self.s.flush_actions()
        self.assertEqual(3, self.a._push.await_count)
        self.a._notify.assert_not_called()

    def test_phone_history_rejects_commands_raw_details_and_events_before_clear(self):
        frame = dict(type="phone_action", id=str(r.uuid.uuid4()), ref="test", ts=self.now*1000,
                     code="permissions", item="+location,-sms")
        for change in [dict(code="heartbeat"), dict(code="permissions",item="send"), dict(choice="once"),
                       dict(ts=self.now*1000+61000), dict(id="test"), dict(item="")]:
            self.assertFalse(r.phone_action(self.db, dict(frame, **change)))
        for _ in range(2):
            self.assertTrue(r.phone_action(self.db, frame))
        (label, detail), = self.db.execute("SELECT label,detail FROM chat_actions")
        self.assertEqual(label, "You changed device access")
        self.assertIn("You allowed location access", detail)
        self.assertIn("You turned off SMS access", detail)
        self.db.execute("INSERT INTO action_boundary VALUES(1,?)", (frame["ts"],))
        self.assertFalse(r.phone_action(self.db, frame))

    async def test_alarm_rollover_and_retry_are_silent(self):
        args = dict(action="add",title="Keys",urgent=True,at="2030-02-01T10:30",repeat="daily")
        for _ in range(2):
            r.manage(self.db, args)
        self.now = r.stamp("2030-02-03T15:30")
        r.manage(self.db, dict(action="list"))
        self.s.profile()
        self.assertEqual([("Daily alarm set",)], self.db.execute("SELECT label FROM chat_actions").fetchall())

    def test_new_sharing_actions_accept_only_permission_names(self):
        frame = dict(type="phone_action", id=str(r.uuid.uuid4()), ref="test", ts=self.now*1000,
                     code="permissions", item="+share_call_state,+share_activity,-share_sleep,+share_notifications,-share_bluetooth")
        self.assertFalse(r.phone_action(self.db, dict(frame, item="+share_call_state,private number")))
        self.assertTrue(r.phone_action(self.db, frame))
        detail, = self.db.execute("SELECT detail FROM chat_actions").fetchone()
        for label in ("live call status", "activity sharing", "sleep estimates", "notification sharing", "Bluetooth connections"):
            self.assertIn(label, detail)

    def test_done_never_follows_a_failed_or_repeated_tap(self):
        task = self.add(explicit=True)
        self.db.execute("UPDATE tasks SET batch='a' WHERE id=?", (task['id'],))
        self.assertTrue(r.respond(self.db, "a", "done", self.now))
        self.assertFalse(r.respond(self.db, "a", "done", self.now))
        self.assertEqual([("Reminder set",),("You marked it done",)],
                         self.db.execute("SELECT label FROM chat_actions ORDER BY rowid").fetchall())

    def test_inferred_check_is_silent_but_requested_followup_is_visible(self):
        with patch.object(r.followups, "save", return_value=dict(status="saved", phone_until="later")):
            args = dict(action="follow_up", title="Did you call?")
            r.manage(self.db, args)
            self.assertFalse(self.db.execute("SELECT * FROM chat_actions").fetchall())
            r.manage(self.db, dict(args, requested_check=True))
            self.assertEqual([("Follow-up planned",)], self.db.execute("SELECT label FROM chat_actions").fetchall())


class ReminderChat(IsolatedAsyncioTestCase):
    def setUp(self):
        from .adapter import _History
        from .place_bridge import PlaceBridge
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.now = r.stamp("2030-02-01T09:00")
        self.enterContext(patch.object(r.time, "time", side_effect=lambda: self.now))
        self.hist = _History(Path(tmp.name) / "history.db")
        self.db = self.hist._db
        self.addCleanup(self.db.close)
        self.ws = object()
        self.a = NS(_history=self.hist, _clients={self.ws: {}}, _push=AsyncMock(), _notify=Mock(),
                    handle_message=AsyncMock(), _activity_of=Mock(return_value="idle"))
        self.s = self.a.reminders = r.Reminders(self.a, NS(_is_session_running=lambda key: False), Path(tmp.name))
        self.bridge = self.a.places = PlaceBridge(self.a)
        self.args = dict(title="Keys", description="Top shelf", question="Got them?", options=["Yes", "Not yet"])
        self.prompt = r.checkin(self.args["question"], self.args["options"])
        self.until = (self.now + 900) * 1000
        self.label = "Remind me in 15 minutes."

    async def snooze(self, batch, **changes):
        from .adapter import DotsAdapter
        frame = dict(type="reminder_action", ref="one", action="snooze", batch=batch, until=self.until, label=self.label)
        await DotsAdapter._on_frame(self.a, {**frame, **changes}, self.ws)
        result, target = self.a._push.await_args.args
        self.assertIs(target, self.ws)
        self.assertEqual((result["type"], result["ref"]), ("mobile_result", "one"))
        return result

    async def test_now_bypasses_busy_and_recent_message_once(self):
        self.hist.add(dict(type="message", id="u", role="user", text="Now", ts=self.now*1000))
        self.a._activity_of.return_value = "typing"
        saved = await self.bridge.call(dict(tool="remind_now", **self.args))
        self.assertEqual(saved["status"], "sent")
        self.a._activity_of.return_value = "idle"
        await self.s.tick(True)
        self.assertEqual(self.hist.seq, 2)
        event = self.hist.page("owner", None, 1)[0][0]
        self.assertEqual(event["text"], "Reminder: Keys\nTop shelf\nGot them?")
        self.assertEqual(event["checkin"], self.prompt)
        self.assertTrue(event["reminder"])
        self.assertFalse(event.get("urgent"))
        self.assertNotIn("reminder_group", event)
        self.a._push.assert_awaited_once_with(dict(event, reminder_group=False))
        self.a._notify.assert_called_once_with("reminder", event["id"], event["text"])
        self.assertEqual(self.db.execute("SELECT * FROM chat_actions").fetchall(), [])
        self.assertEqual(self.s.hint(), 0)

    async def test_snooze_moves_only_one_occurrence_of_a_daily_reminder(self):
        task = r.manage(self.db, dict(action="add", at="2030-02-01T09:01", repeat="daily", **self.args))
        self.now += 60
        await self.s.tick(False)
        batch = self.a._notify.call_args.args[1]
        for _ in range(2):
            self.assertTrue((await self.snooze(batch))["ok"])
        r.init(self.db)
        snoozed, series = self.s.profile()["items"]
        self.assertEqual(snoozed["next_ms"], self.until)
        self.assertNotIn("period", snoozed)
        self.assertEqual((series["id"], series["period"], series["next_ms"]),
                         (task["id"], 1, (self.now+86400)*1000))
        self.assertFalse(r.followups.plans(self.db, self.now))
        self.now = self.until // 1000
        await self.s.tick(False)
        await self.s.tick(False)
        self.assertEqual(self.a._notify.call_count, 2)
        self.assertEqual(self.s.profile()["items"], [series])
        self.assertTrue(r.respond(self.db, self.a._notify.call_args.args[1], "done", self.now))
        self.assertEqual(self.s.profile()["items"], [series])
        self.assertFalse(r.followups.plans(self.db, self.now))

    async def test_close_slots_keep_snooze_but_do_not_add_an_overlapping_check(self):
        for clock in ("09:01", "10:01"):
            r.manage(self.db, dict(action="add", at="2030-02-01T"+clock, repeat="daily", **self.args))
        self.now += 60
        await self.s.tick(False)
        batch = self.a._notify.call_args.args[1]
        r.followups.maintain(self.db, self.now)
        self.assertFalse(r.followups.plans(self.db, self.now))
        ident, = self.db.execute("SELECT id FROM tasks WHERE batch=?", (batch,)).fetchone()
        self.assertEqual(r.manage(self.db, dict(action="later", id=ident, at="2030-02-01T10:01")), {"updated": 0})
        for action in ("later", "tomorrow"):
            self.assertFalse(r.respond(self.db, batch, action, self.now))
        self.assertFalse((await self.snooze(batch, until=(self.now+3600)*1000))["ok"])
        self.assertTrue((await self.snooze(batch))["ok"])
        item = self.s.profile()["items"][0]
        self.assertFalse(self.s.edit(dict(original=item, title=item["title"], time_ms=(self.now+3600)*1000)))
        self.assertEqual(self.s.hint(), self.until)

    async def test_late_track_replacement_preserves_fallback(self):
        for clock in ("09:01", "13:01"):
            r.manage(self.db, dict(action="add", at="2030-02-01T"+clock, repeat="daily", **self.args))
        self.now += 60
        await self.s.tick(False)
        plan, = r.followups.plans(self.db, self.now)
        self.hist.add(dict(type="message", chat="owner", role="user", id="u", text="Later", ts=self.now*1000))
        args = dict(action="track", id=plan["commitment"], mode="time", question="Found the keys?")
        with self.assertRaisesRegex(ValueError, "before the next reminder"):
            r.manage(self.db, dict(args, at="2030-02-01T13:01"))
        self.assertEqual(r.followups.plans(self.db, self.now), [plan])
        result = r.manage(self.db, dict(args, at="2030-02-01T12:00"))
        self.assertEqual(r.stamp(result["follow_up"]["at"]), r.stamp("2030-02-01T12:00"))

    async def test_timed_snooze_retries_keep_one_linked_reply_and_one_alert(self):
        task = r.manage(self.db, dict(action="add", at="2030-02-01T09:00", explicit=True, **self.args))
        await self.s.flush_actions()
        await self.s.tick(False)
        batch = self.a._notify.call_args.args[1]
        for _ in range(2):
            self.assertTrue((await self.snooze(batch))["ok"])
        self.assertFalse((await self.snooze(batch, until=self.until+60000))["ok"])
        pill, reminder, reply = self.hist.page("owner", None, 10)[0]
        self.assertEqual(pill["label"], "Reminder set")
        self.assertEqual(reminder["checkin"], self.prompt)
        self.assertEqual((reply["role"], reply["reply_to"], reply["text"]), ("user", batch, self.label))
        self.assertTrue(reply["control"])
        self.a.handle_message.assert_not_awaited()
        with self.assertRaisesRegex(ValueError, "recent private reply"):
            r.manage(self.db, dict(action="track", title="Another"))
        item, = self.s.profile()["items"]
        self.assertEqual((item["id"], item["next_ms"], item["exact"]), (task["id"], self.until, True))
        self.assertEqual(self.db.execute("SELECT state FROM commitments").fetchone(), ("postponed",))
        r.followups.maintain(self.db, self.now)
        self.assertFalse(r.followups.plans(self.db, self.now))
        self.now += 900
        await self.s.tick(False)
        await self.s.tick(False)
        self.assertEqual(self.a._notify.call_count, 2)
        latest = self.hist.page("owner", None, 1)[0][0]
        self.assertNotEqual(latest["id"], batch)
        self.assertEqual((latest["text"], latest["checkin"]), (reminder["text"], self.prompt))
        self.assertTrue((await self.snooze(batch))["ok"])
        self.assertFalse((await self.snooze(batch, until=self.until+60000))["ok"])
        self.assertEqual(self.s.hint(), 0)

    async def test_stale_group_invalid_and_failed_insert_do_not_move_tasks(self):
        await self.s.immediate(self.args)
        batch = self.a._notify.call_args.args[1]
        for change in (dict(until=self.now*1000), dict(until="later"), dict(label=""), dict(label="two\nlines")):
            self.assertFalse((await self.snooze(batch, **change))["ok"])
        self.assertFalse((await self.snooze("alarm-a-123"))["ok"])
        self.db.execute("CREATE TRIGGER reject BEFORE INSERT ON events BEGIN SELECT RAISE(ABORT,'failed'); END")
        with self.assertRaises(sqlite3.IntegrityError):
            await self.s.snooze(dict(batch=batch, until=self.until, label=self.label))
        self.db.execute("DROP TRIGGER reject")
        self.assertEqual(self.hist.seq, 1)
        self.assertEqual(self.db.execute("SELECT batch,next FROM tasks").fetchone(), (batch, None))
        self.assertEqual(self.db.execute("SELECT state FROM commitments").fetchone(), ("pending",))
        await self.s.immediate(dict(title="Other"))
        self.db.execute("UPDATE tasks SET batch=?", (batch,))
        self.assertFalse((await self.snooze(batch))["ok"])
        self.assertTrue(r.respond(self.db, batch, "done", self.now))
        self.assertFalse((await self.snooze(batch))["ok"])
        self.assertEqual(self.hist.seq, 2)

    async def test_place_echo_order_identity_and_silent_alarm(self):
        event = dict(id="a"*32, text="Keys", reminder=True, checkin=self.prompt)
        batch = "place-" + event["id"]
        self.assertTrue((await self.snooze(batch))["retry"])
        for _ in range(2):
            await self.bridge.message(event, self.ws)
            self.assertTrue((await self.snooze(batch))["ok"])
        original, reply = self.hist.page("owner", None, 10)[0]
        self.assertEqual(original["text"], "Keys\nGot them?")
        self.assertNotIn("reminder_group", original)
        self.assertEqual(reply["reply_to"], batch)
        self.assertEqual(self.db.execute("SELECT title,next,period,checkin FROM tasks").fetchall(),
                         [("Keys", self.until//1000, 0, self.prompt)])
        for change in (dict(id="b"*32, urgent=True), dict(id="c"*32, reminder=False)):
            await self.bridge.message(dict(event, **change), self.ws)
            key = "place-" + change["id"]
            echo = self.hist.get(key)
            self.assertEqual(echo["text"], "Keys")
            self.assertEqual(bool(echo.get("reminder")), bool(change.get("urgent")))
            self.assertNotIn("reminder_group", echo)
            self.assertFalse((await self.snooze(key))["ok"])
        self.a._notify.assert_not_called()
        self.now += 900
        await self.s.tick(False)
        self.assertEqual(self.a._notify.call_args.args[-1], "Reminder: Keys\nGot them?")

    async def test_fcm_keeps_complete_choices_under_byte_limit(self):
        from .adapter import DotsAdapter
        sender = NS(enabled=True, tokens=["token"], send=AsyncMock())
        adapter = NS(_foreground=False, _agent_id="test", _push_sender=sender, _history=self.hist)
        args = dict(title="🔔"*120, description="🗝"*500, question="❓"*180, options=["ह"*60, "म"*60])
        await self.s.immediate(args)
        DotsAdapter._notify(adapter, *self.a._notify.call_args.args)
        await asyncio.sleep(0)
        data, = sender.send.await_args.args
        self.assertEqual(data["kind"], "reminder")
        self.assertEqual(json.loads(data["checkin"])["options"], args["options"])
        self.assertLess(len(data["body"]), len(self.hist.get(data["id"])["text"]))
        self.assertLess(len(json.dumps(data, ensure_ascii=False).encode()), 4096)
