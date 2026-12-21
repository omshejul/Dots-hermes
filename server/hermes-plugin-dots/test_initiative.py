import json
import sqlite3
import tempfile
from datetime import datetime
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import care, heartbeat as h, initiative as i, reminder_voice, reminders


class Initiative(IsolatedAsyncioTestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        home = Path(tmp.name)
        (home/"config.yaml").write_text("model: {default: test}")
        self.db = sqlite3.connect(":memory:", isolation_level=None)
        self.addCleanup(self.db.close)
        reminders.init(self.db)
        self.db.execute("CREATE TABLE events(seq INTEGER PRIMARY KEY, chat TEXT, data TEXT)")
        self.now = reminders.stamp("2030-01-05T17:00")
        self.day = datetime.fromtimestamp(self.now, h.IST)
        self.r = NS(db=self.db, home=home, wake=Mock(), busy=lambda:False, a=NS(send=AsyncMock()),
                    hist=NS(seq=1, page=lambda *a:([], False)))
        self.rows = [dict(role="user", id="u", text="Compare A and B", ts=self.now*1000)]
        self.source = "chat:"+h.key("u")
        self.item = dict(kind="comparison", source=self.source, title="Two options", body="A is closer. B is cheaper.")

    def add(self, days, chat="owner", **kw):
        data = dict(role="user", type="message", text="Painted today", ts=(self.now-days*i.DAY)*1000)
        data.update(kw)
        return self.db.execute("INSERT INTO events(chat,data) VALUES (?,?)", (chat,json.dumps(data))).lastrowid

    def test_opt_in_boundary_and_reset(self):
        seq = self.add(4)
        self.assertEqual(i.habit_samples(self.db,self.now), {})
        self.assertIsNone(i.command(self.db,"please run /habits on",seq))
        i.command(self.db,"/habits on",seq)
        self.add(2)
        self.add(1)
        self.add(3, chat="other")
        self.add(3, room=["other"])
        self.add(3, role="agent")
        self.add(29)
        self.assertEqual(i.habit_samples(self.db,self.now), {})
        self.add(0, text="", transcript="Painted again")
        i.command(self.db,"/habits on",8)
        samples = i.habit_samples(self.db,self.now)
        self.assertEqual(len(samples),3)
        self.assertIn("Painted again",str(samples))
        i.command(self.db,"/habits off",9)
        self.assertEqual(i.habit_samples(self.db,self.now), {})
        i.command(self.db,"/habits on",10)
        i.clear(self.db)
        self.assertIn("is off",i.command(self.db,"/habits",11))

    def test_pattern_requires_dates_and_passed_window(self):
        dates = ["2030-01-02","2030-01-03","2030-01-04"]
        data = dict(now=self.day.isoformat(), choices=["pattern"], samples=dict.fromkeys(dates))
        result = dict(kind="pattern", days=dates, end="16:30", text="Did you get to paint?")
        self.assertTrue(care.parse(json.dumps(result),data))
        for change in [dict(days=dates[:2]), dict(days=dates[:2]+["fake"]), dict(days=dates[:1]*3),
                       dict(end="17:01"), dict(end="bogus"), dict(kind="interest"),dict(text="a\nb")]:
            self.assertIsNone(care.parse(json.dumps({**result,**change}),data))
        self.assertIsNone(care.parse(json.dumps(result),dict(data,choices=["routine"])))

    async def test_back_off_and_expire(self):
        rows = [dict(ts=(self.now-d*i.DAY)*1000,role="agent",personal_check=True) for d in (6,3)]
        self.r.hist.page=lambda *a:(rows,False)
        with patch.object(care.time,"time",return_value=self.now), patch.object(care,"allowed") as allowed:
            self.assertFalse(await care.prepare(self.r,False))
            allowed.assert_not_called()
        rows.append(dict(ts=rows[-1]["ts"]+90000,role="user"))
        self.assertEqual(i.response_windows(rows,self.now), {16:[2,1]})
        self.assertEqual(i.response_windows(rows,self.now+30*i.DAY), {})

    @patch.object(care, "allowed", return_value=True)
    @patch.object(care, "calendar_context", return_value=[["16:00","Exhibit"]])
    @patch.object(care, "isolated_reply",return_value='{"kind":"interest","text":"Try a tiny sketch?"}')
    async def test_interest_weekly_and_calendar(self,reply,*_):
        with patch.object(care.time,"time",return_value=self.now):
            ticket = await care.prepare(self.r,False)
            data = json.loads(reply.call_args.args[1])
            self.assertEqual(data["finished"],[["16:00","Exhibit"]])
            self.assertEqual(data["samples"],{})
            self.assertTrue(await care.deliver(self.r,ticket))
        self.r.hist.page=lambda *a:([dict(role="user",ts=(self.now+60)*1000)],False)
        with patch.object(care.time,"time",return_value=self.now+2*i.DAY):
            self.assertFalse(await care.prepare(self.r,False))
            self.assertNotIn("interest",json.loads(reply.call_args.args[1])["choices"])
        self.r.a.send.assert_awaited_once()

    @patch.object(care,"google")
    def test_recent_event_filters(self,google):
        def row(at,**kw):
            return dict(start=dict(dateTime="2030-01-05T15:00+05:30"),status="confirmed",summary="Trip",
                        end=dict(dateTime="2030-01-05T"+at+"+05:30"),**kw)
        google.return_value = dict(events=[row("16:00"),row("16:55"),row("15:45",visibility="private"),
            row("17:30",attendees=[dict(self=True,responseStatus="declined")])])
        self.assertEqual(len(care.calendar_context(None,self.day)),1)
        google.return_value["events"].append(row("17:30"))
        self.assertIsNone(care.calendar_context(None,self.day))

    @patch.object(reminder_voice,"isolated_reply")
    async def test_prepare_without_reminder_in_private_chat(self,reply):
        self.db.executemany("INSERT INTO planned VALUES (?, ?, ?)",[(str(x),"task",self.now) for x in range(3)])
        (self.r.home/"memories").mkdir()
        (self.r.home/"memories/CONTINUITY.md").write_text("Waiting for quote\n")
        reply.return_value=json.dumps(dict(prepare=self.item,reminders=[]))
        for _ in range(2):
            await h.plan(self.r,{},self.rows+[dict(self.rows[0],room=["a"],text="Room only")],self.now)
        payload = json.loads(reply.call_args.args[1])
        self.assertNotIn("Room only", str(payload))
        self.assertIn("Waiting for quote",payload["context_only"].values())
        self.assertEqual(payload["reminder_limit"],0)
        self.assertNotIn(self.source,payload["can_prepare"])
        self.assertEqual(len(i.drafts(self.db,self.now)),1)
        with patch.object(i.time,"time",return_value=self.now):
            self.assertIn(self.item["body"],i.command(self.db,"/drafts",1))
            self.assertIn(self.item["body"],i.chat_context(self.db))
            i.command(self.db,"/drafts clear",1)
            self.assertEqual(i.chat_context(self.db),"")
        self.assertNotIn(self.source,i.planning(self.db,[self.source],None,self.now)["can_prepare"])
        self.r.a.send.assert_not_called()
        self.r.wake.set.assert_not_called()

    def test_bounded_work_and_completed_tasks(self):
        keys = ["task:a","open:b","chat:c","whatsapp:d"]
        def state(active=None):
            return i.planning(self.db,keys,active,self.now)
        for bad in [dict(source="whatsapp:d"),dict(kind="send"),dict(body="https://x"),dict(body="x"*1201)]:
            i.record(self.db,dict(prepare={**self.item,**bad}),state(),self.now)
        self.assertFalse(i.drafts(self.db,self.now))
        for source in keys[:3]:
            item = dict(self.item,source=source,title=source)
            i.record(self.db,dict(prepare=item),state(),self.now)
        self.assertEqual(len(state()["ready"]),2)
        self.assertEqual(state()["can_prepare"],[])
        self.assertNotIn("task:a",state({})["ready"])
        self.assertFalse(i.drafts(self.db,self.now+2*i.DAY))

    @patch.object(reminder_voice,"isolated_reply")
    async def test_stale_work_discarded(self,reply):
        def change(*args,**kwargs):
            self.r.hist.seq += 1
            return json.dumps(dict(prepare=self.item))
        reply.side_effect=change
        await h.plan(self.r,{},self.rows,self.now)
        self.assertFalse(i.drafts(self.db,self.now))

    async def test_command_and_private_preview(self):
        from .adapter import DotsAdapter, _History
        hist = _History(self.r.home/"test.db")
        self.addCleanup(hist._db.close)
        a = NS(_history=hist, _agent_name="Menaka", _turns={},
               _is_duplicate=AsyncMock(return_value=False), _chat_of=lambda f:"owner",
               _room_speakers=lambda *a:[], _ack=AsyncMock(), _push_others=AsyncMock(),
               _push=AsyncMock(), _mark_read=AsyncMock(), handle_message=AsyncMock(), _known=lambda c:c,
               _attach_transcript=AsyncMock(return_value=False), _notify=Mock(),
               _room_parts=lambda c:None, _activity_of=lambda c:"idle")
        a.reminders = reminders.Reminders(a, None, self.r.home)
        await DotsAdapter._on_user_message(a,dict(text="/habits on"),object())
        a.handle_message.assert_not_called()
        a._mark_read.assert_awaited_once_with(a._ack.call_args.args[0]["id"])
        self.assertTrue(a._push.call_args.args[0]["control"])
        self.assertTrue(a._push.call_args.args[0]["reminder"])
        a._notify.assert_not_called()
        await DotsAdapter.send(a,"owner","Private question",metadata={"personal_check":True})
        self.assertEqual(a._notify.call_args.args[2],"New check-in from Menaka")
        self.assertTrue(a._push.call_args.args[0]["reminder"])
        self.assertNotIn("Private question",DotsAdapter._room_lines(a,"owner",1))

    def test_ambiguous_dates(self):
        sent = "2030-01-05T23:00:00Z"
        def extract(text,kind="direct"):
            return h.proposed_time("WhatsApp",[sent,kind,text])
        self.assertEqual(extract("Today 12:30 pm?"),reminders.stamp("2030-01-06T12:30"))
        self.assertEqual(extract("Tomorrow 17:30"),reminders.stamp("2030-01-07T17:30"))
        self.assertIsNone(extract("Today 12:30 pm?","group"))
        for text in ("2 pm", "tomorrow 4", "Today 3 pm or 5 pm?", "Today 3 pm PST", "cancel tomorrow 3 pm"):
            self.assertIsNone(extract(text))

    @patch.object(h,"read",return_value=dict(thread=dict(status="completed", latestRunId="run"),
                                           messages=[dict(role="assistant",runId="run")]))
    @patch.object(h,"gmail",return_value=[])
    @patch.object(h,"whatsapp")
    @patch.object(h,"google")
    def test_reviewed_whatsapp_conflict(self,google,wa,*_):
        wa.return_value = [("id","Name",[self.day.isoformat(),"direct","Secret tomorrow 9:30 am?"])]
        db = h.handoff(self.r.home)
        self.addCleanup(db.close)
        token = h.prepare(self.r.home,db,self.day)["token"]
        self.assertNotIn("Secret",str(db.execute("SELECT * FROM batch").fetchall()))
        h.publish(db,token,"0:change",self.now)
        rows = h.check_inbox_thread(self.r.home,self.day)
        google.return_value = dict(events=[dict(status="confirmed",id="x",summary="Private meeting",
            start=dict(dateTime="2030-01-06T09:00+05:30"),end=dict(dateTime="2030-01-06T10:00+05:30"))])
        rows["calendar"]=h.calendar(None,self.day)
        self.assertEqual(rows["calendar"],[])
        h.flag_conflicts(rows)
        body = h.choose(rows,self.day,set(),True)[1]
        self.assertIn("busy",body)
        self.assertNotIn("Secret",body)
        self.assertNotIn("Private meeting",body)
        self.assertIsNone(h.choose(rows,self.day,{"id"},True))
