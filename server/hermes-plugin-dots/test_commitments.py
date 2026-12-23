import json
import sqlite3
from contextlib import closing
import tempfile
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import care, commitments as c, followups as f, heartbeat as h, reminder_voice, reminders, unlock
from .adapter import _History, DotsAdapter


class Commitments(IsolatedAsyncioTestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        home = Path(folder.name)
        (home / "config.yaml").write_text("model: {default: test}")
        self.now = reminders.stamp("2030-01-02T11:00")
        self.enterContext(patch.object(f.time, "time", side_effect=lambda: self.now))
        self.enterContext(patch.object(care, "calendar_context", return_value=[]))
        self.enterContext(patch.object(care, "allowed", return_value=True))
        self.enterContext(patch.object(h, "allowed", return_value=True))
        self.model = self.enterContext(patch.object(reminder_voice, "isolated_reply"))
        self.hist = _History(home / "history.db")
        self.db = self.hist._db
        self.addCleanup(self.db.close)
        self.a = NS(_history=self.hist, _activity_of=lambda chat: "idle", _clients={},
                    _push=AsyncMock(), _notify=Mock(), followup_hint=Mock(), send=AsyncMock())
        self.r = reminders.Reminders(self.a, NS(_is_session_running=lambda key: False), home)
        self.source = self.reply("I promised to send the plans.")

    def reply(self, text, **extra):
        msg = dict(id=str(self.hist.seq+1),role="user",type="message",text=text,ts=self.now*1000)
        self.hist.add({**msg, **extra})
        return "chat:" + h.key(msg["id"])

    def track(self, **kw):
        return reminders.manage(self.db, dict(action="track", **kw))

    def listing(self):
        return reminders.manage(self.db, {"action":"list"})

    async def plan(self, updates, results=None, **more):
        self.model.return_value = json.dumps(dict(updates=updates, **more))
        return await h.plan(self.r, results or {}, self.hist.page("owner",None,40)[0], self.now)

    async def test_persist_and_move_review_before_contact(self):
        key = self.track(title="Send plans", state="pending")["id"]
        self.track(id=key, state="in_progress", description="Pricing")
        friday = self.now+3*f.DAY
        self.track(id=key, state="waiting", description="Supplier quote", mode="review", at=f.iso(friday))
        reminders.init(self.db)
        self.now = friday-30
        item, = self.listing()["commitments"]
        self.assertEqual((item["state"],item["note"],item["ready"]),("waiting","Supplier quote",False))
        check = dict(id=key,mode="now",question="Any news on pricing?")
        self.assertFalse(await self.plan([check]))
        self.now = friday
        self.assertTrue(await self.plan([check]))
        self.now += 15
        await f.prepare(self.r,False)
        self.a._notify.assert_called_once()
        self.now += f.DAY
        self.assertFalse(await self.plan([check]))
        self.assertEqual(self.listing()["commitments"][0]["checks"],1)

    async def test_new_private_commitment_excludes_duplicate_catchup_and_reminder(self):
        self.now += 600
        action = dict(source=self.source,title="Send plans",state="pending",mode="phone_use",question="Ready?")
        self.assertTrue(await self.plan([action],catch_up=dict(source=self.source,mode="now",title="Duplicate"),
            reminders=[dict(source=self.source,title="Duplicate",at=f.iso(self.now+600))]))
        self.assertEqual(len(self.listing()["commitments"]),1)
        self.assertFalse(self.listing()["tasks"])
        self.assertEqual(len(f.plans(self.db,self.now)),1)
        self.assertGreater(self.r.followup_until(),0)
        self.assertFalse(await self.plan([action]))
        self.assertEqual(len(self.listing()["commitments"]),1)

    async def test_close_needs_new_owner_evidence_and_cancels_both(self):
        key=self.track(title="Plans",mode="both",at=f.iso(self.now+3600),
                       question="Plans ready?",second="Sent them?")["id"]
        self.now += 300
        ticket = await f.prepare(self.r, True)
        self.assertTrue(ticket)
        room=self.reply("Finished",room=["other"])
        for evidence in (None,self.source,room,"unknown"):
            await self.plan([dict(id=key,state="completed",source=evidence)])
            self.assertTrue(self.r.followup_until())
        source=self.reply("Sent the plans")
        await self.plan([dict(id=key,state="completed",source=source)])
        self.assertFalse(self.r.followup_until())
        self.assertFalse(await f.confirm(self.r,ticket))
        self.assertFalse(self.listing()["commitments"])
        self.assertEqual(c.snapshot(self.db,self.now,closed=True)[key]["state"],"completed")
        self.now+=3300
        await f.prepare(self.r, False)
        self.a._notify.assert_not_called()

    async def test_both_remain_one_plan_and_stop_on_done(self):
        key=self.track(title="Plans",mode="both",at=f.iso(self.now+3000),
                       question="Ready?",second="Sent them?")["id"]
        self.now += 120
        self.assertTrue(await f.confirm(self.r,await f.prepare(self.r, True)))
        self.assertEqual(f.plans(self.db,self.now)[0]["title"],"Sent them?")
        self.reply("All done")
        self.track(id=key,state="completed")
        self.now += 2880
        await f.prepare(self.r,False)
        self.a._notify.assert_called_once()
        self.assertFalse(self.listing()["commitments"])

    async def test_wait_until_news_then_change_or_cancel(self):
        key=self.track(title="Plans",state="postponed",mode="none")["id"]
        self.now+=2*f.DAY
        self.assertFalse(await self.plan([dict(id=key,mode="phone_use",question="Ready?")]))
        source=self.reply("Got the last figures. I'll send it this afternoon.")
        self.now+=600
        result=await self.plan([dict(id=key,source=source,state="in_progress",mode="time",
                                 question="Sent?",at=f.iso(self.now+3600))])
        self.assertTrue(result)
        self.reply("Leave it")
        self.track(id=key,state="no_longer_relevant")
        self.assertFalse(self.listing()["followups"])
        self.assertFalse(self.listing()["commitments"])
        with self.assertRaises(ValueError):
            self.track(id=key,state="pending")

    async def test_handoff_preserves_notification_actions_and_alarms(self):
        reminders.manage(self.db,dict(action="add",title="Plans",at=f.iso(self.now),explicit=True))
        reminders.manage(self.db,dict(action="add",title="Ring",urgent=True,repeat="daily",at=f.iso(self.now+1800)))
        alarm=self.db.execute("SELECT * FROM tasks WHERE urgent=1").fetchone()
        self.now+=60
        with patch.object(reminder_voice,"compose",return_value="Plans"):
            await self.r.tick(False)
        batch=self.a._notify.call_args.args[1]
        item,=self.listing()["commitments"]
        self.reply("Not yet")
        self.track(id=item["id"],mode="phone_use",question="Plans ready?")
        self.assertTrue(reminders.respond(self.db,batch,"later",self.now))
        self.assertFalse(self.r.followup_until())
        self.assertEqual(self.listing()["commitments"][0]["state"],"postponed")
        self.assertFalse(reminders.respond(self.db,batch,"done",self.now))
        self.assertEqual(self.db.execute("SELECT * FROM tasks WHERE urgent=1").fetchone(),alarm)
        with self.assertRaises(ValueError):
            self.track(id=alarm[0],state="completed")

    async def test_eligible_unlock_rechecks_topic(self):
        key=self.track(title="Plans")["id"]
        self.now+=2400
        result=json.dumps(dict(kind="commitment",id=key,text="How did the plans go?"))
        with patch.object(care,"isolated_reply",return_value=result):
            ticket=await care.prepare(self.r,False)
            self.assertTrue(ticket)
            reminders.manage(self.db,dict(action="cancel",id=key))
            self.assertFalse(await care.deliver(self.r,ticket))
        self.a.send.assert_not_called()

    async def test_open_topic_at_suitable_unlock(self):
        key=self.track(title="Plans")["id"]
        self.now+=2400
        result=json.dumps(dict(kind="commitment",id=key,text="How did the plans go?"))
        with patch.object(care,"isolated_reply",return_value=result):
            ticket=await care.prepare(self.r,False)
            self.assertTrue(await care.deliver(self.r,ticket))
        self.a.send.assert_awaited_once()
        self.assertFalse(c.snapshot(self.db,self.now+86400)[key]["ready"])

    async def test_migration_preserves_done_and_ignores_stale_model_output(self):
        self.db.execute("""INSERT INTO tasks(id,title,urgent,explicit,last,next,batch,tries)
                           VALUES('t','Plans',0,0,?,?,'old',2)""",(self.now-7200,self.now+60))
        reminders.init(self.db)
        self.now += 600
        self.assertFalse(self.r.hint())
        self.assertEqual(self.listing()["commitments"][0]["id"],"t")
        def changed(*args,**kwargs):
            with closing(sqlite3.connect(self.r.home / "history.db")) as other, other:
                self.assertTrue(reminders.respond(other,"old","done",self.now))
            return json.dumps(dict(updates=[dict(id="t",mode="now",question="Ready?")]))
        self.model.side_effect=changed
        self.assertFalse(await self.plan([]))
        self.assertFalse(self.listing()["commitments"])
        self.assertFalse(self.listing()["followups"])

    async def test_malformed_plan_rolls_back_and_history_reset_forgets(self):
        key=self.track(title="Plans",mode="phone_use",question="Ready?")["id"]
        with self.assertRaises(ValueError):
            self.track(id=key,mode="both",at=f.iso(self.now+60),question="Invalid")
        self.assertTrue(self.r.followup_until())
        self.hist.clear_owner()
        self.assertFalse(self.r.followup_until())
        self.assertFalse(self.listing()["commitments"])

    async def test_unused_unlock_can_be_reviewed_but_cancelled_check_stays_quiet(self):
        key=self.track(title="Plans",mode="phone_use",question="Ready?")["id"]
        self.now+=4*3600+1
        self.assertTrue(c.snapshot(self.db,self.now)[key]["ready"])
        result=await self.plan([dict(id=key,mode="phone_use",question="Plans ready?")])
        self.assertTrue(result)
        reminders.manage(self.db,dict(action="cancel",id=result["id"]))
        self.assertFalse(c.snapshot(self.db,self.now+86400)[key]["ready"])
        self.assertFalse(await self.plan([dict(id=key,mode="now",question="Ready?")]))

    async def test_no_automatic_overdue_message(self):
        tasks=[dict(id="old",title="Quote",status="needsAction",due="2029-01-01")]
        self.assertIsNone(h.choose({"tasks":tasks},h.datetime.fromtimestamp(self.now,h.IST),set(),True))
        await self.plan([],{"tasks":tasks},reminders=[])
        self.assertIn("Quote",self.model.call_args.args[1])
        self.a._notify.assert_not_called()

    async def test_late_reply_suppresses_send_and_can_still_close_the_loop(self):
        key=self.track(title="Plans",mode="time",at=f.iso(self.now+600),question="Sent?")["id"]
        self.now += 300
        source=self.reply("Already sent")
        self.now += 300
        self.model.return_value = "STOP"
        await f.prepare(self.r,False)
        self.a._notify.assert_not_called()
        self.assertFalse(self.listing()["followups"])
        await self.plan([dict(id=key,source=source,state="completed")])
        self.assertFalse(self.listing()["commitments"])

    def with_phone(self):
        self.a.reminders = self.r
        self.a._clients = {"mobile": {}}
        self.a.heartbeat_schedule = h.HeartbeatSchedule(self.db)
        self.a.heartbeat_schedule.record(self.now)

    async def mobile(self, kind, **frame):
        await DotsAdapter._on_frame(self.a, dict(type=kind, **frame), "mobile")
        return self.a._push.await_args.args[0]

    async def test_wake_request_to_mobile_to_fresh_heartbeat(self):
        self.with_phone()
        request = dict(reason="Reassess whether the drawings are ready")
        key = self.track(title="Revised drawings")["id"]
        self.now += 3600
        await self.plan([], wake_on_unlock=request)
        payload = json.loads(self.model.call_args.args[1])
        self.assertEqual(payload["trigger"],"scheduled")
        self.assertIn("wake_on_unlock",self.model.call_args.args[0])
        await self.r.sync()
        self.a.followup_hint.assert_called_once_with((self.now+4*3600)*1000)
        self.assertNotIn("drawings",str(self.a._push.call_args_list))
        self.with_phone()  # restart before next phone use
        clock = self.a.heartbeat_schedule
        self.now += 100
        reply = await self.mobile("personal_check", followup_only=True)
        ticket = reply["ticket"]
        self.assertTrue(ticket.startswith("hb-"))
        self.assertFalse(clock.changed.is_set())
        self.assertTrue((await self.mobile("personal_send", ticket=ticket))["ok"])
        self.assertFalse((await self.mobile("personal_send", ticket=ticket))["ok"])
        self.assertTrue(clock.changed.is_set())
        self.assertEqual(clock.due(self.now),self.now)
        self.assertEqual(self.r.followup_until(),0)
        # A concurrent regular heartbeat cannot discard a confirmed wake.
        unlock.decide(self.db,None,self.now)
        self.model.return_value = json.dumps(dict(
            updates=[dict(id=key,mode="now",question="Are the drawings ready?")],
            wake_on_unlock=None))
        with patch.object(h,"collect",return_value={}) as collect:
            await h.tick(self.r)
            collect.assert_called_once()
            payload = json.loads(self.model.call_args.args[1])
            self.assertEqual(payload["trigger"],"phone_unlock")
            self.assertEqual(payload["wake_reason"],request["reason"])
        self.assertIsNone(unlock.take(self.db,self.now))
        self.assertEqual(self.r.followup_until(),0)
        self.now += 15
        await f.prepare(self.r,False)
        self.a._notify.assert_called_once()
        self.assertFalse(c.snapshot(self.db,self.now)[key]["ready"])

    async def test_quiet_wake_does_not_send_generic_nudge(self):
        self.with_phone()
        self.now += 3600
        unlock.decide(self.db,dict(reason="Review a decision"),self.now)
        self.assertTrue(unlock.confirm(self.r,unlock.offer(self.r)))
        self.model.return_value = '{"updates":[],"reminders":[],"wake_on_unlock":null}'
        with patch.object(h,"collect",return_value={"gmail":[(False,"e","Other email")]}):
            await h.tick(self.r)
        self.a.send.assert_not_called()
        self.a._notify.assert_not_called()
        self.assertIsNone(unlock.triggered(self.db,self.now))

    async def test_wake_expiry_cancellation_and_stale_ticket(self):
        self.with_phone()
        for bad in ({},dict(reason="   "),dict(reason="https://bad"),dict(reason="Check",until=f.iso(self.now+30))):
            unlock.decide(self.db,bad,self.now)
            self.assertEqual(self.r.followup_until(),0)
        req=dict(reason="Review a decision",until=f.iso(self.now+300))
        unlock.decide(self.db,req,self.now)
        ticket=unlock.offer(self.r)
        self.reply("A new message")
        self.assertFalse(unlock.confirm(self.r,ticket))
        ticket=unlock.offer(self.r)
        unlock.decide(self.db,None,self.now)
        self.assertFalse(unlock.confirm(self.r,ticket))
        unlock.decide(self.db,req,self.now)
        ticket=unlock.offer(self.r)
        self.now+=301
        self.assertFalse(unlock.confirm(self.r,ticket))
        self.assertEqual(self.r.followup_until(),0)
        unlock.decide(self.db,dict(reason="Later"),self.now)
        self.hist.clear_owner()
        self.assertFalse(unlock.offer(self.r))

    async def test_one_unlock_handles_both_an_existing_check_and_review(self):
        self.with_phone()
        self.track(title="Plans",mode="phone_use",question="Ready?")
        unlock.decide(self.db,dict(reason="Consider drafting the checklist"),self.now)
        self.now+=120
        ticket=(await self.mobile("personal_check",followup_only=True))["ticket"]
        self.assertTrue(ticket.startswith("fu-"))
        self.assertTrue((await self.mobile("personal_send",ticket=ticket))["ok"])
        self.assertTrue(unlock.take(self.db,self.now))
        self.assertFalse(self.r.followup_until())
        self.a._notify.assert_called_once()

    async def test_wake_usage_guard_and_busy_chat(self):
        self.with_phone()
        unlock.decide(self.db,dict(reason="Review a decision"),self.now)
        with patch.object(self.r, "busy", return_value=True):
            self.assertFalse(unlock.offer(self.r))
        self.assertTrue(unlock.confirm(self.r,unlock.offer(self.r)))
        with patch.object(h,"allowed",return_value=False),patch.object(h,"collect") as collect:
            await h.tick(self.r)
            collect.assert_not_called()
        self.model.assert_not_called()
        self.assertFalse(unlock.triggered(self.db,self.now))

    async def test_fresh_wake_decision_needs_another_real_unlock(self):
        self.with_phone()
        unlock.decide(self.db,dict(reason="Check quote"),self.now)
        ticket=unlock.offer(self.r)
        self.assertTrue(unlock.confirm(self.r,ticket))
        self.model.return_value=json.dumps(dict(wake_on_unlock=dict(reason="Check for bank holiday changes")))
        with patch.object(h,"collect",return_value={}):
            await h.tick(self.r)
        self.assertEqual(unlock.pending(self.db,self.now)["reason"],"Check for bank holiday changes")
        self.assertFalse(unlock.confirm(self.r,ticket))
        self.assertFalse(unlock.take(self.db,self.now))
        self.assertTrue(unlock.confirm(self.r,unlock.offer(self.r)))

    async def test_one_check_then_wait_for_news_across_restarts_without_losing_done(self):
        sent = await self.r.immediate(dict(title="File the form"))
        batch = self.a._notify.call_args.args[1]
        self.a._notify.reset_mock()
        reminders.init(self.db)
        f.maintain(self.db, self.now)
        check, = self.listing()["followups"]
        self.assertEqual((check["commitment"], check["at"]), (sent["id"], f.iso(self.now+7200)))
        self.now += 7200
        self.model.return_value = "KEEP"
        await f.prepare(self.r, False)
        await f.prepare(self.r, False)
        self.a._notify.assert_called_once()
        self.assertFalse(self.listing()["followups"])
        for _ in range(3):
            self.now += f.DAY
            reminders.init(self.db)
            f.maintain(self.db, self.now)
            await f.prepare(self.r, False)
            self.assertFalse(self.listing()["followups"])
            item, = self.listing()["commitments"]
            self.assertEqual((item["state"], item["checks"], item["ready"]), ("pending", 1, False))
            self.assertFalse(await self.plan([dict(id=sent["id"], mode="now", question="Again?")]))
        self.a._notify.assert_called_once()
        self.assertTrue(reminders.respond(self.db, batch, "done", self.now))
        f.maintain(self.db, self.now + f.DAY)
        self.assertFalse(self.listing()["followups"])

    async def test_existing_automatic_repeats_retire_but_keep_new_and_agreed_checks(self):
        for key in ("old", "initial", "agreed"):
            c.arm(self.db, key, "Pick up " + key, self.now)
        self.db.execute("UPDATE commitments SET checks=1 WHERE id IN ('old','agreed')")
        self.now += 10
        self.reply("Please ask about the last one tomorrow")
        self.track(id="agreed", mode="time", at=f.iso(self.now+f.DAY), question="Picked up?")
        for _ in range(2):
            reminders.init(self.db)
            f.maintain(self.db, self.now)
            plans = {p["commitment"]: p["title"] for p in self.listing()["followups"]}
            self.assertEqual(set(plans), {"initial", "agreed"})
            self.assertEqual(plans["agreed"], "Picked up?")
            self.assertFalse(c.snapshot(self.db,self.now)["old"]["ready"])

    async def test_waiting_on_dependency_replaces_only_fallback_with_private_review(self):
        key = (await self.r.immediate(dict(title="Send proof")))["id"]
        friday = self.now + 2*f.DAY
        change = dict(id=key, mode="review", at=f.iso(friday), description="Proof arrives Friday")
        await self.plan([change])
        self.assertFalse(self.listing()["followups"])
        self.assertEqual(c.snapshot(self.db, self.now)[key]["review_at"], f.iso(friday))
        self.a._notify.reset_mock()
        self.now += f.DAY
        reminders.init(self.db)
        f.maintain(self.db, self.now)
        self.assertFalse(c.snapshot(self.db, self.now)[key]["ready"])
        self.assertFalse(self.listing()["followups"])
        self.now = friday
        f.maintain(self.db, self.now)
        self.assertTrue(c.snapshot(self.db, self.now)[key]["ready"])
        self.assertFalse(self.listing()["followups"])
        self.a._notify.assert_not_called()
        self.reply("I have the proof. Check with me in an hour.")
        at = f.iso(self.now+3600)
        self.track(id=key, mode="time", at=at, question="Proof sent?")
        self.now += 300
        source = self.reply("Still waiting for another document. Keep the check we agreed.")
        await self.plan([{**change, "source":source, "at":f.iso(self.now+f.DAY)}])
        check, = self.listing()["followups"]
        self.assertEqual(check["at"], at)

    async def test_unlock_only_never_creates_a_timer_even_when_temporarily_blocked(self):
        key = (await self.r.immediate(dict(title="Submit entry")))["id"]
        self.now += 60
        self.reply("Just ask when I use my phone next")
        self.track(id=key, mode="phone_use", question="Ready to submit?")
        self.now += 1000
        self.model.return_value = "LATER"
        self.assertFalse(await f.prepare(self.r, True))
        self.assertIsNone(self.listing()["followups"][0]["at"])
        self.model.return_value = "KEEP"
        self.assertTrue(await f.confirm(self.r, await f.prepare(self.r, True)))
        reminders.init(self.db)
        f.maintain(self.db, self.now + f.DAY)
        self.assertFalse(self.listing()["followups"])
        self.assertFalse(c.snapshot(self.db, self.now + f.DAY)[key]["ready"])

    async def test_explicit_pair_keeps_missed_second_question_after_restart(self):
        key = (await self.r.immediate(dict(title="Submit entry")))["id"]
        self.now += 60
        self.reply("Ask about the photo when I unlock, and the entry in an hour")
        self.track(id=key, mode="both", at=f.iso(self.now+3600),
                   question="Found the photo?", second="Entry sent?")
        self.now += 1000
        self.model.return_value = "KEEP"
        self.assertTrue(await f.confirm(self.r, await f.prepare(self.r, True)))
        self.now += 5000
        reminders.init(self.db)
        f.maintain(self.db, self.now)
        check, = self.listing()["followups"]
        self.assertEqual(check["title"], "Entry sent?")
        self.now = reminders.stamp(check["at"])
        await f.prepare(self.r, False)
        f.maintain(self.db, self.now+f.DAY)
        self.assertFalse(self.listing()["followups"])
        self.assertEqual(c.snapshot(self.db, self.now)[key]["checks"], 2)

    async def test_end_private_review_without_closing_or_rearming_the_task(self):
        c.arm(self.db, "ticket", "Confirm booking", self.now, expires=self.now+2*f.DAY)
        self.track(id="ticket", mode="review", at=f.iso(self.now+3600))
        self.now += 120
        self.reply("I'll let you know. Stop checking for now.")
        self.track(id="ticket", mode="none", state="waiting")
        self.now += f.DAY
        reminders.init(self.db)
        f.maintain(self.db, self.now)
        self.assertFalse(c.snapshot(self.db, self.now)["ticket"]["ready"])
        self.assertFalse(self.listing()["followups"])
        self.assertTrue(c.overlaps_next(self.db, "ticket", self.now+f.DAY))

    async def test_review_cannot_overrun_a_series_or_replace_a_neutral_check(self):
        for key, single in (("ticket", False), ("private", True)):
            c.arm(self.db, key, key, self.now, expires=self.now+f.DAY, one_off=single)
        before = self.listing()["followups"]
        with self.assertRaisesRegex(ValueError, "before the next reminder"):
            self.track(id="ticket", mode="review", at=f.iso(self.now+f.DAY))
        with self.assertRaises(ValueError):
            self.track(id="private", mode="review", at=f.iso(self.now+7200))
        self.assertEqual(self.listing()["followups"], before)

    async def test_new_owner_evidence_after_check_reopens_only_that_topic(self):
        for key in ("receipt", "return"):
            c.arm(self.db, key, "Find " + key, self.now)
        self.model.return_value = "KEEP"
        self.now += 7200
        for _ in range(2):
            await f.prepare(self.r, False)
            self.now += 300
        self.assertFalse(self.listing()["followups"])
        self.now += 7400
        source = self.reply("I still want to return it. Please ask after work.")
        self.now += 400
        change = dict(id="return", state="in_progress", source=source, mode="time",
                      at=f.iso(self.now+3600), question="Did the return go through?")
        self.assertTrue(await self.plan([change]))
        check, = self.listing()["followups"]
        self.assertEqual(check["commitment"], "return")
        self.assertFalse(await self.plan([change]))
        self.now += 3600
        self.model.return_value = "KEEP"
        await f.prepare(self.r, False)
        f.maintain(self.db, self.now+f.DAY)
        self.assertFalse(self.listing()["followups"])
        self.assertEqual(self.a._notify.call_count, 3)

    async def test_not_yet_never_leaves_an_undated_check(self):
        key = (await self.r.immediate(dict(title="File the form")))["id"]
        self.now += 60
        self.reply("Not yet")
        with self.assertRaisesRegex(ValueError, "dated"):
            self.track(id=key, state="postponed", mode="none")
        self.assertEqual(len(self.listing()["followups"]), 1)
        at = f.iso(self.now + 3600)
        self.track(id=key, state="postponed", mode="time", at=at, question="Form sent?")
        check, = self.listing()["followups"]
        self.assertEqual(check["at"], at)
        self.now += 3600
        self.model.return_value = "LATER"
        await f.prepare(self.r, False)
        self.assertEqual(json.loads(self.model.call_args.args[1])["check_in"], "Form sent?")
        check, = self.listing()["followups"]
        self.assertGreater(reminders.stamp(check["at"]), self.now)
        self.assertEqual(self.a._notify.call_count, 1)
        reminders.manage(self.db, dict(action="cancel",id=key))
        f.maintain(self.db, self.now)
        self.assertFalse(self.listing()["followups"])

    async def test_heartbeat_can_refine_a_fallback_once_without_an_extra_alert(self):
        key = (await self.r.immediate(dict(title="File the form")))["id"]
        change = dict(id=key, mode="time", at=f.iso(self.now+3600), question="Form sent?")
        self.assertTrue(await self.plan([change]))
        self.assertFalse(await self.plan([{**change, "at":f.iso(self.now+4800)}]))
        check, = self.listing()["followups"]
        self.assertEqual(check["at"], change["at"])
        self.assertEqual(self.a._notify.call_count, 1)

    async def test_restart_after_missed_time_keeps_late_completion_in_context(self):
        self.now = reminders.stamp("2030-01-02T21:00")
        await self.r.immediate(dict(title="File the form"))
        check, = self.listing()["followups"]
        self.assertEqual(reminders.stamp(check["at"]), reminders.stamp("2030-01-03T09:30"))
        self.now += 3600
        self.reply("Form submitted")
        for i in range(50):
            self.reply(f"Different topic {i}")
        self.now = reminders.stamp("2030-01-03T10:00")
        reminders.init(self.db)
        f.maintain(self.db, self.now)
        check, = self.listing()["followups"]
        self.assertGreater(reminders.stamp(check["at"]), self.now)
        self.now = reminders.stamp(check["at"])
        self.model.return_value = "STOP"
        await f.prepare(self.r, False)
        self.assertIn("Form submitted", self.model.call_args.args[1])
        f.maintain(self.db, self.now)
        self.assertFalse(self.listing()["followups"])
        self.assertEqual(self.a._notify.call_count, 1)

    async def test_busy_call_and_sleep_each_move_the_same_check(self):
        await self.r.immediate(dict(title="File the form"))
        self.now += 7200
        self.a.places = NS(phone_consent=Mock(return_value=object()), call=AsyncMock())
        for name, state, delay in [("call_state","busy",900), ("sleep","asleep",1800)]:
            self.a.places.call.return_value = {name:dict(state=state)}
            await f.prepare(self.r, False)
            check, = self.listing()["followups"]
            self.now += delay
            self.assertEqual(check["at"], f.iso(self.now))
        self.model.assert_not_called()
        self.a.places.call.return_value = {}
        self.model.return_value = "KEEP"
        await f.prepare(self.r, False)
        self.assertEqual(self.a._notify.call_count, 2)
