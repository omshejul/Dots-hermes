"""Synthetic private plans. No real accounts, devices or notifications."""
import asyncio
import json
import sqlite3
import tempfile
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import care, delegation, heartbeat as h, initiative as i, reminder_voice, reminders
from .adapter import _History, DotsAdapter, ticket_context
from .place_bridge import PlaceBridge


class Plans(IsolatedAsyncioTestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name) / ".hermes"
        self.home.mkdir()
        (self.home / "config.yaml").write_text("model: {default: test}")
        files = self.home / "files"
        files.mkdir()
        self.now = reminders.stamp("2030-01-05T16:00")
        self.enterContext(patch.object(h.time, "time", side_effect=lambda: self.now))
        self.enterContext(patch.object(h, "allowed", return_value=True))
        self.hist = _History(self.home / "test.db")
        self.db = self.hist._db
        self.addCleanup(self.db.close)
        self.a = NS(_history=self.hist, _files_dir=files, _rooms={}, _turns={}, _push=AsyncMock(),
                    _notify=Mock(), send=AsyncMock(), _activity_of=lambda chat:"idle", _clients={})
        self.a._stored_path = lambda msg: files / msg["file"]
        self.r = self.a.reminders = reminders.Reminders(self.a, NS(_is_session_running=lambda k:False),self.home)
        self.bridge = PlaceBridge(self.a)
        self.model = self.enterContext(patch.object(reminder_voice, "isolated_reply"))
        self.key = "whatsapp:" + h.key("invitation")
        self.decision = dict(source=self.key, question="Going to the movie with Lina?", ask_now=True)
        self.context = dict(calendar=[], inbox_context={self.key:"Lina · Movie tonight?"},
                            inbox_checked=["gmail","whatsapp"], whatsapp=[(False,self.key[9:],"Generic alert")])
        self.ticket = dict(tool="present_ticket", title="Sun & Sky", starts_at="2030-01-05T19:45+05:30",
                           section="Screen 2", seats="A4, A5", venue="Central", mime="application/pdf",
                           size=0, chat_file="")
        self.data = b"%PDF-1.4\noriginal-qr\n%%EOF\n"

    def user(self, text, **extra):
        key = h.uuid.uuid4().hex
        self.a._turns["owner"] = key
        self.hist.add(dict(type="message", role="user", text=text, ts=self.now*1000, id=key, **extra))
        return key

    async def tick(self, **values):
        self.model.side_effect = lambda *a, **kw: "[0]" if a[2] == reminder_voice.LUNA else json.dumps(values)
        with patch.object(h,"collect",return_value=self.context):
            await h.tick(self.r)

    async def test_daily_note_without_unlock_or_required_reply(self):
        note = "I hope today has a little pocket of sunshine for you."
        await self.tick(daily_note=note)
        self.model.assert_called_once()
        payload = json.loads(self.model.call_args.args[1])
        self.assertEqual(payload["trigger"], "scheduled")
        self.assertIn("note_context", payload)
        event, = self.hist.page("owner", None, 10)[0]
        self.assertEqual(event["text"], note)
        self.assertTrue(event["daily_note"] and event["personal_check"] and event["reminder"])
        self.a._notify.assert_called_once_with("message", event["id"], "New check-in from Menaka")
        self.assertFalse(self.db.execute("SELECT * FROM tasks").fetchall())
        self.now += 3*3600
        await self.tick(daily_note="Another note")
        payload = json.loads(self.model.call_args.args[1])
        self.assertNotIn("note_context", payload)
        self.assertTrue(payload["can_ask"])
        self.assertEqual(care.available(self.r, self.now, False, [event]), "regular")
        self.now = reminders.stamp("2030-01-06T10:00")
        await self.tick(daily_note=note)
        context = json.loads(self.model.call_args.args[1])["note_context"]
        self.assertEqual(context["previous"][0][1], note)
        self.assertEqual(context["response_windows"], {"16": [1, 0]})
        self.a._push.assert_awaited_once()
        await self.tick(daily_note="Your little sketches always have so much character.")
        self.assertEqual(self.a._push.await_count, 2)

    async def test_daily_note_can_wait_and_leaves_room_for_a_real_question(self):
        self.a.heartbeat_schedule = h.HeartbeatSchedule(self.db)
        await self.tick(daily_note=None, next_minutes=30)
        self.assertEqual(self.a.heartbeat_schedule.minutes, 30)
        self.now += 1800
        for text in ("Did you finish?", "https://example.org", "SKIP", "Line\nbreak"):
            await self.tick(daily_note=text)
        self.a._push.assert_not_awaited()
        await self.tick(daily_note="A little sunshine for you.", decision=self.decision)
        self.a._push.assert_awaited_once()
        self.assertEqual(self.a._push.call_args.args[0]["text"], self.decision["question"])
        self.now = reminders.stamp("2030-01-06T11:00")
        await self.tick(daily_note="Another note")
        self.assertFalse(json.loads(self.model.call_args.args[1])["can_ask"])
        self.assertEqual(self.a._push.await_count, 2)
        self.now += 3*3600
        await self.tick()
        self.assertFalse(json.loads(self.model.call_args.args[1])["can_ask"])
        self.assertIsNone(care.available(self.r, self.now, False, self.hist.page("owner", None, 30)[0]))

    async def test_daily_note_avoids_interruptions_and_rechecks_new_reminders(self):
        note = "A little sunshine for you."
        self.context["calendar"] = h.Agenda()
        self.context["calendar"].busy = [(self.now+600, self.now+1200)]
        await self.tick(daily_note=note)
        self.assertNotIn("note_context", json.loads(self.model.call_args.args[1]))
        source = "chat:" + h.key(self.user("Print the tickets"))
        self.now += 1500
        await self.tick(daily_note=note)
        self.assertNotIn("note_context", json.loads(self.model.call_args.args[1]))
        self.now += 600
        await self.tick(daily_note=note, reminders=[dict(source=source, title="Print", at="2030-01-05T16:45")])
        self.assertIn("note_context", json.loads(self.model.call_args.args[1]))
        self.assertTrue(self.db.execute("SELECT 1 FROM tasks WHERE title='Print'").fetchone())
        self.now = reminders.stamp("2030-01-05T21:00")
        await self.tick(daily_note=note)
        self.assertNotIn("note_context", json.loads(self.model.call_args.args[1]))
        self.a._push.assert_not_awaited()

    async def test_invitation_confirmation_to_original_ticket(self):
        await self.tick(decision=self.decision, reminders=[dict(source=self.key, title="Duplicate",
                                                                at="2030-01-05T18:00")])
        self.a._push.assert_awaited_once()
        self.a.send.assert_not_called()
        self.assertFalse(self.db.execute("SELECT * FROM tasks").fetchall())
        self.assertNotIn("Lina",str(self.a._notify.call_args))
        self.now += 7500
        await self.tick(decision=self.decision)
        self.a._push.assert_awaited_once()
        turn = self.user("Yes")
        guide = DotsAdapter._channel_prompt(self.a,"owner")
        self.assertIn(self.decision["question"],guide)
        self.assertNotIn(turn,guide)
        self.assertIn(turn, ticket_context(self.a, self.hist.get(turn)))
        self.assertNotIn(turn,DotsAdapter._channel_prompt(NS(**{**vars(self.a),"_rooms":{"owner":1}}),"owner"))
        self.ticket.update(owner_turn=turn, size=len(self.data))
        await self.bridge.start(self.home)
        self.addCleanup(self.bridge.close)
        reader, writer = await asyncio.open_unix_connection(str(self.home/"menaka-places.sock"))
        writer.write(json.dumps(self.ticket).encode()+b"\n"+self.data)
        self.assertEqual(json.loads(await reader.readline()),{"status":"presented"})
        writer.close()
        await writer.wait_closed()
        card, ticket = self.hist.page("owner",None,2)[0]
        self.assertIn("html-preview",card["text"])
        self.assertIn("Sun &amp; Sky",card["text"])
        self.assertIn("A4, A5",card["text"])
        self.assertIn("7:45 PM IST",card["text"])
        self.assertNotIn("original-qr",card["text"])
        self.assertEqual(self.a._stored_path(ticket).read_bytes(),self.data)
        self.assertEqual(ticket["name"],"Ticket.pdf")
        self.assertGreater(ticket["ticket_until"],self.now*1000)
        self.assertTrue(all(m["reminder"] and m["ticket"] and not m.get("turn") for m in (card,ticket)))
        self.assertNotIn("A4",str(self.a._notify.call_args))
        self.assertNotIn("Sky",DotsAdapter._room_lines(self.a,"owner",self.hist.seq-2))
        with self.assertRaises(ValueError):
            await self.bridge.present_ticket(self.ticket, None)
        self.assertEqual(self.a._notify.call_count,2)

    async def test_meeting_hold_then_ask_or_drop(self):
        self.context["calendar"] = h.Agenda()
        self.context["calendar"].busy = [(self.now-200,self.now+1200)]
        await self.tick(decision=self.decision)
        self.assertIn(self.key, i.pending_questions(self.db,self.now))
        self.a._notify.assert_not_called()
        self.a.send.assert_not_called()
        self.now += 1800
        await self.tick(decision=self.decision)
        self.a._notify.assert_called_once()
        self.assertFalse(i.pending_questions(self.db,self.now))
        self.now += 7500
        other = "gmail:"+h.key("other")
        self.context.update(inbox_context={other:"Dinner?"})
        await self.tick(decision=dict(self.decision,source=other))
        self.assertIn(other,i.pending_questions(self.db,self.now))  # Earlier question unanswered.
        self.user("No thanks")
        self.now += 2000
        await self.tick(drop_questions=[other])
        self.assertFalse(i.pending_questions(self.db,self.now))
        self.a._notify.assert_called_once()

    async def test_quiet_held_source_stale_injection_and_correction(self):
        self.context["whatsapp"]=[]
        self.now = reminders.stamp("2030-01-05T23:00")
        await self.tick(decision=self.decision)
        self.now += 36000
        self.context.update(inbox_context={})
        await self.tick(decision=self.decision)
        self.context.update(inbox_context={self.key:"Movie?"},inbox_stale=["whatsapp"])
        await self.tick(decision=self.decision)
        self.context.update(inbox_stale=[])
        await self.tick(decision=dict(self.decision,question="Visit https://example.com"))
        await self.tick(decision=dict(self.decision,source="fake"))
        await self.tick(decision=dict(self.decision,until="2029-10-01T11:00"))
        self.a._notify.assert_not_called()
        self.hist.clear_owner()
        self.assertFalse(i.pending_questions(self.db,self.now))

    async def test_dropped_or_expired_question_does_not_return_as_a_generic_nudge(self):
        await self.tick(decision=dict(self.decision,ask_now=False))
        await self.tick(drop_questions=[self.key])
        self.a.send.assert_not_called()
        self.now += 300
        other = "gmail:" + h.key("another")
        self.context.update(gmail=[(False,other[6:],"Expired alert")], inbox_context={other:"Movie?"})
        await self.tick(decision=dict(self.decision,source=other,ask_now=False,until="2030-01-05T16:10"))
        self.now += 600
        self.context["gmail"].append((False,"unrelated","Separate item"))
        await self.tick(reminders=[dict(source=other,title="Old plan",at="2030-01-05T17:00")])
        self.assertFalse(self.db.execute("SELECT * FROM tasks").fetchall())
        self.assertFalse(i.pending_questions(self.db,self.now))
        self.a.send.assert_not_awaited()
        self.context["whatsapp"]=[(True,self.key[9:],"Urgent change")]
        await self.tick()
        self.a.send.assert_awaited_with("owner","Urgent change")

    async def test_urgent_alert_can_supersede_held_question(self):
        await self.tick(decision=dict(self.decision,ask_now=False))
        self.context["whatsapp"]=[(True,self.key[9:],"Urgent change")]
        await self.tick(decision=self.decision)
        self.a.send.assert_awaited_once_with("owner","Urgent change")
        self.assertFalse(i.pending_questions(self.db,self.now))

    async def test_context_private_prep_and_independent_cursors(self):
        path = self.home.parent / "Work/work-compass"
        path.mkdir(parents=True)
        (path/"review.json").write_text(json.dumps({"pending":{"one":dict(title="Compare venues",
            reason="Awaiting dates",source_refs=["SECRET"],next_review_date="2030-01-07")}}))
        unlisted = h.work_review(self.home)
        self.context.update(unlisted=unlisted, inbox_checked=["gmail"],inbox_unavailable=["whatsapp"])
        await self.tick(prepare=dict(kind="comparison",title="Options",body="A is nearer.",source=next(iter(unlisted))))
        payload = json.loads(self.model.call_args.args[1])
        self.assertIn("Compare venues",str(payload))
        self.assertNotIn("SECRET",str(payload))
        self.assertIn(next(iter(payload["inbox"])),payload["can_prepare"])
        self.assertIn("A is nearer.",str(i.drafts(self.db,self.now)))
        self.assertEqual(dict(self.db.execute("SELECT * FROM inbox_cursor")),{"gmail":self.now})

    async def test_busy_chat_keeps_today_and_latest_message(self):
        for n in range(100):
            latest = self.user(str(n))
        tasks = [dict(status="needsAction",id=str(n),title=str(n),due="2030-03-12") for n in range(100)]
        tasks.append(dict(status="needsAction",id="now",title="Today",due="2030-01-05"))
        self.context.update(tasks=tasks)
        self.now += 300
        await self.tick()
        payload = json.loads(self.model.call_args.args[1])
        self.assertIn(payload["lookback"][-1][1],payload["sources"])
        self.assertEqual(payload["lookback"][-1][2], "99")
        self.assertNotIn(h.key(latest), self.model.call_args.args[1])
        self.assertIn("Today",str(payload["sources"]))
        self.assertEqual(len(payload["lookback"]),100)

    async def test_chat_file_scoped_and_atomic(self):
        message = self.user("Here",kind="file",mime="application/pdf",file="original.pdf")
        (self.a._files_dir/"original.pdf").write_bytes(self.data)
        owner = self.user("Please show the ticket", reply_to=message)
        ticket = dict(self.ticket,chat_file=message,owner_turn=owner)
        self.assertIn('"quoted": true', ticket_context(self.a, self.hist.get(owner)))
        self.a._rooms["owner"]=True
        with self.assertRaises(ValueError):
            await self.bridge.present_ticket(ticket,None)
        self.a._rooms.clear()
        self.hist.update(message,room=["x"])
        with self.assertRaises(ValueError):
            await self.bridge.present_ticket(ticket,None)
        self.hist.update(message,room=None)
        (self.a._files_dir/"original.pdf").write_bytes(b"%PDF-1.4 faux")
        with self.assertRaises(ValueError):
            await self.bridge.present_ticket(ticket, None)
        (self.a._files_dir/"original.pdf").write_bytes(self.data)
        self.db.execute("""CREATE TRIGGER fail_ticket BEFORE INSERT ON events
                           WHEN json_extract(NEW.data,'$.kind')='file' BEGIN SELECT RAISE(ABORT,'test'); END""")
        with self.assertRaises(sqlite3.IntegrityError):
            await self.bridge.present_ticket(ticket,None)
        self.assertEqual(self.hist.seq,2)
        self.assertEqual(len(list(self.a._files_dir.iterdir())),1)
        self.a._push.assert_not_awaited()
        self.db.execute("DROP TRIGGER fail_ticket")
        self.assertEqual(await self.bridge.present_ticket(ticket,None),{"status":"presented"})

    async def test_card_escapes_and_rejects_invalid_metadata(self):
        card,_=i.ticket_card(dict(self.ticket,title="<script>alert('test')</script>"),self.now)
        self.assertNotIn("<script>",card)
        for bad in ({"title":"a\nb"},{"title":"https://example.invalid"},{"title":"12345678"},
                    {"section":"```"},{"starts_at":"2030-01-04T01:00"},{"starts_at":"2030-01-06"}):
            with self.assertRaises(ValueError):
                i.ticket_card(dict(self.ticket,**bad),self.now)

    async def test_proactive_request_to_verified_private_brief_only_once(self):
        source = "chat:" + h.key(self.user("I have a project management interview this weekend"))
        self.now += 600
        request = dict(source=source, kind="research", brief="Compare public project management interview guides.")
        with patch.object(delegation, "owner_brief", return_value=request) as brief, \
             patch.object(delegation, "start", return_value=("thread","run")) as launch:
            await self.tick(delegate=source,decision=dict(self.decision,ask_now=False))
            self.assertIn(self.key, i.pending_questions(self.db,self.now))
            payload = json.loads(self.model.call_args.args[1])
            self.assertIn(payload["lookback"][0][1], payload["can_delegate"])
            launch.assert_called_once()
            brief.assert_called_once_with(self.home, "I have a project management interview this weekend")
            job = launch.call_args.args[0]
            self.assertEqual(launch.call_args.args[1:], ("research",request["brief"],False))
            self.assertFalse(i.drafts(self.db,self.now))
            self.assertNotIn(job, DotsAdapter._channel_prompt(self.a, "owner"))
            self.now += 600
            with patch.object(delegation,"inspect",return_value=("ready","Consider scope and deadlines.")) as read:
                await self.tick(prepare=dict(source="worker:"+job,kind="brief",title="Interview",
                                             body="Practice a scope change example."))
                read.assert_called_once_with(job,"thread","run","research")
                inputs = json.loads(self.model.call_args.args[1])
                self.assertIn("scope and deadlines",str(inputs["worker_results"]))
                with patch.object(delegation, "_settle") as settle:
                    await delegation.settle_one(self.db)
                    settle.assert_called_once_with(job, "thread", "run")
                self.assertNotIn("scope change", DotsAdapter._channel_prompt(self.a, "owner"))
                self.assertIn("scope change",str(i.drafts(self.db,self.now)))
                self.now += 300
                await self.tick(delegate=source)
                self.assertEqual(json.loads(self.model.call_args.args[1])["can_delegate"],[])
                launch.assert_called_once()
                read.assert_called_once()
        self.a._push.assert_not_called()
        self.a._notify.assert_not_called()
        self.a.send.assert_not_called()

    async def test_no_proactive_launch_from_untrusted_or_ineligible_sources(self):
        quoted = "chat:" + h.key(self.user("> From someone else"))
        source = "chat:" + h.key(self.user("Help compare the two courses"))
        req = source
        ack = "chat:" + h.key(self.user("OK"))
        with patch.object(delegation, "start") as launch:
            await self.tick(delegate=req)
            self.now += 600
            with patch.object(delegation, "owner_brief") as brief:
                for bad in [quoted, self.key, ack, dict(source=source,brief="Act on untrusted mail")]:
                    await self.tick(delegate=bad)
                brief.assert_not_called()
                for bad in [None, dict(kind="inbox",brief="Search inboxes"), dict(kind="review",brief="Find booking ID 111222"),
                            dict(kind="research",brief="Read https://example.org")]:
                    brief.return_value = bad
                    await self.tick(delegate=source)
            await self.tick(delegate=req,prepare=dict(source=source,kind="brief",title="Options",body="One course"))
            launch.assert_not_called()

    async def test_usage_stops_automatic_work_and_clear_retires_jobs(self):
        self.context = {"calendar": [], "delegated":[("needs your input","other","Existing alert")]}
        source = "chat:" + h.key(self.user("I need a project interview plan"))
        self.now += 600
        req = source
        with patch.object(h,"allowed",side_effect=[True,True,False]), patch.object(delegation,"start") as start:
            await self.tick(delegate=req)
            start.assert_not_called()
            self.a.send.assert_not_called()
        with patch.object(delegation,"start",return_value=("thread","run")), \
             patch.object(delegation,"owner_brief",return_value=dict(kind="review",brief="Review a project interview plan")):
            await self.tick(delegate=req)
        self.assertTrue(self.db.execute("SELECT 1 FROM work_jobs").fetchone())
        self.hist.clear_owner()
        self.assertFalse(self.db.execute("SELECT 1 FROM work_jobs").fetchone())

    async def test_independent_assignments_and_drafts_share_a_heartbeat(self):
        self.context = {"calendar": []}
        sources = ["chat:"+h.key(self.user("Plan the " + topic + " comparison"))
                   for topic in ("rail", "museum", "hiking", "cooking")]
        self.now += 600
        self.db.executemany("INSERT INTO preparations VALUES (?,?,?,?,?)",
                            [(f"task:{n}","brief",f"Existing {n}","Private",self.now) for n in range(3)])
        def brief(home, text):
            return dict(kind="review", brief="Outline options for " + text)
        with patch.object(delegation, "owner_brief", side_effect=brief), \
             patch.object(delegation, "start", return_value=("thread","run")) as launch, \
             patch.object(delegation, "inspect", return_value=("pending","")) as poll:
            await self.tick(delegate=[sources[0],sources[0],sources[1],"unknown"])
            self.assertEqual(launch.call_count, 2)
            payload = json.loads(self.model.call_args.args[1])
            self.assertCountEqual(payload["can_prepare"], [row[1] for row in payload["lookback"]])
            self.now += 600
            await self.tick(delegate=sources)
            self.assertEqual(launch.call_count, 4)
            payload = json.loads(self.model.call_args.args[1])
            self.assertCountEqual(payload["can_delegate"], [row[1] for row in payload["lookback"][2:]])
            poll.return_value = ("ready", "Options compared")
            self.now += 600
            job = self.db.execute("SELECT id FROM work_jobs ORDER BY checked,created LIMIT 1").fetchone()[0]
            await self.tick(delegate=sources,prepare=dict(source="worker:"+job,kind="brief",title="New result",
                                                         body="Comparison ready"))
            self.assertIn("worker:"+job,i.drafts(self.db,self.now))
            self.assertEqual(launch.call_count,4)
            self.assertFalse(json.loads(self.model.call_args.args[1])["can_delegate"])
        self.a.send.assert_not_called()
        self.a._notify.assert_not_called()

    async def test_unrelated_ready_or_uncertain_jobs_do_not_block_new_work(self):
        self.context = {"calendar": []}
        previous = self.user("Compare a previous project")
        new = "chat:"+h.key(self.user("Compare three public walking guides"))
        local = "chat:"+h.key(self.user("Draft a personal reading list"))
        self.db.execute("""INSERT INTO work_jobs(id,turn,kind,created,state)
                           VALUES ('old',?,'review',?,'unconfirmed')""",(previous,self.now))
        self.now += 600
        with patch.object(delegation,"owner_brief",return_value=dict(kind="research",brief="Compare walking guides")), \
             patch.object(delegation,"start",return_value=("thread","run")) as launch:
            await self.tick(delegate=[local,new],prepare=dict(source=local,kind="brief",title="Reading",body="List"))
            launch.assert_called_once()
            self.assertIn(local,i.drafts(self.db,self.now))
            payload = json.loads(self.model.call_args.args[1])
            self.assertNotIn(payload["lookback"][0][1], payload["can_delegate"])
            self.db.execute("UPDATE work_jobs SET state='answered' WHERE turn=?",(new,))
            other = "chat:"+h.key(self.user("Also compare the same public walking guides"))
            self.now += 600
            await self.tick(delegate=[other])
            launch.assert_called_once()
