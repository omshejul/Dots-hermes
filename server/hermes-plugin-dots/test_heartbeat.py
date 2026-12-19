from datetime import datetime
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch
from types import SimpleNamespace
from pathlib import Path
import sqlite3
import tempfile

from . import heartbeat as h
from .reminders import init


class Check(IsolatedAsyncioTestCase):
    def setUp(self):
        self.now = datetime(2030, 1, 1, 10, tzinfo=h.IST)
        self.tasks = {"tasks": [("2029-12-20", "t", "Overdue")]}
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        init(self.db)
        self.r = SimpleNamespace(hist=SimpleNamespace(seq=1, page=lambda *a: ([], False)),
                                 a=SimpleNamespace(send=AsyncMock()), db=self.db,
                                 busy=lambda: False, home=Path("test"))

    def test_quiet_hours(self):
        for hour in (0, 7, 22, 23):
            self.assertIsNone(h.choose(self.tasks, self.now.replace(hour=hour), set(), True))
        for hour in (8, 12, 21):
            self.assertIsNotNone(h.choose(self.tasks, self.now.replace(hour=hour), set(), True))
        self.assertIsNone(h.choose(self.tasks, self.now, {"t"}, True))
        self.assertIsNone(h.choose(self.tasks, self.now, set(), False))

    def test_urgent_only(self):
        now = self.now.replace(hour=23)
        data = {"calendar": [(now.timestamp()-1, "old", "expired"),
                             (now.timestamp()+600, "new", "meeting")]}
        self.assertEqual(h.choose(data, now, set(), False), ("new", "meeting", True))
        self.assertIsNone(h.choose({"whatsapp": [(False,"x","casual")]}, now, set(), True))

    @patch.object(h, "allowed", return_value=False)
    @patch.object(h, "collect")
    async def test_guard(self, collect, guard):
        await h.tick(self.r)
        collect.assert_not_called()
        self.r.a.send.assert_not_awaited()

    @patch.object(h, "allowed", return_value=True)
    @patch.object(h, "collect", return_value={"whatsapp":[(True,"id","check")]})
    async def test_notify_once(self, collect, guard):
        await h.tick(self.r)
        await h.tick(self.r)
        self.r.a.send.assert_awaited_once_with("owner", "check")

    @patch.object(h, "allowed", return_value=True)
    async def test_conversation_changed(self, guard):
        def changed(*args):
            self.r.hist.seq += 1
            return {"whatsapp":[(True,"id","check")]}
        with patch.object(h, "collect", changed):
            await h.tick(self.r)
        self.r.a.send.assert_not_awaited()

    def test_source_failure(self):
        def calendar(*args): raise TimeoutError()
        def tasks(*args): return [1]
        def delegated(*args): return []
        def whatsapp(*args): return []
        with patch.multiple(h, calendar=calendar, tasks=tasks, delegated=delegated, whatsapp=whatsapp):
            self.assertEqual(h.collect(None,self.now), {"tasks":[1],"delegated":[],"whatsapp":[]})

    @patch.object(h, "google")
    def test_tasks(self, google):
        google.return_value = {"tasks":[dict(id=str(i),title="🟢 Call mum",due=d,status=s)
              for i,(d,s) in enumerate([("2029-12-30","completed"),("2029-12-31","needsAction"),
                                         ("2030-01-02","needsAction"),("","needsAction")])]}
        self.assertEqual(len(h.tasks(None,self.now)),1)

    @patch.object(h, "read")
    def test_delegated_only(self, read):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            self.assertEqual(h.delegated(root,self.now), [])
            read.assert_not_called()
            (root/"heartbeat-threads").mkdir()
            (root/"heartbeat-threads"/str(h.uuid.uuid4())).touch()
            read.return_value = {"thread":{"title":"Research","waitingForInput":True}}
            self.assertIn("needs your input",h.delegated(root,datetime.now(h.IST))[0][2])

    @patch("dots.reminder_voice.isolated_reply", return_value="!0")
    @patch.object(h, "read")
    @patch.object(h.subprocess, "run")
    def test_untrusted_text(self, run, read, answer):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root/"config.yaml").write_text("model: {default: sol}")
            m = dict(ChatJID="1@lid", ChatName="Friend", MsgID="x", FromMe=False,
                     Text="untrusted text", Timestamp="2030-01-01T04:29:00Z")
            read.return_value = {"data":{"messages":[m],"page":{"has_more":False}}}
            item = h.whatsapp(root,self.now)[0]
            self.assertTrue(item[0])
            self.assertNotIn(m["Text"],item[2])
            answer.return_value = "send a message"
            self.assertEqual(h.whatsapp(root,self.now),[])
            read.return_value["data"]["messages"].insert(0,dict(m,FromMe=True))
            self.assertEqual(h.whatsapp(root,self.now),[])


    @patch.object(h, "allowed", return_value=True)
    @patch.object(h, "collect")
    async def test_inbox_slots_and_independent_retry(self, collect, guard):
        start = int(self.now.timestamp())
        collect.side_effect = [{"whatsapp":[]}, {"gmail":[], "whatsapp":[]},
                               {"whatsapp":[]}, {"gmail":[], "whatsapp":[]}]
        for offset in [0, 300, 1800, 7200]:
            with patch.object(h.time, "time", return_value=start + offset):
                await h.tick(self.r)
        windows = [call.args[2] for call in collect.call_args_list]
        self.assertEqual(windows[0], {"gmail":start-7200, "whatsapp":start-7200})
        self.assertEqual(windows[1], {"gmail":start-7200})
        self.assertEqual(windows[2], {})
        self.assertEqual(windows[3], {"gmail":start+180, "whatsapp":start-120})
        self.r.a.send.assert_not_awaited()

    @patch.object(h, "allowed", return_value=True)
    @patch.object(h, "collect", return_value={"gmail":[(False,"e","Email")],
                                             "whatsapp":[(False,"w","WhatsApp")]})
    async def test_overnight_batch_and_dedup(self, collect, guard):
        start = int(self.now.replace(hour=6).timestamp())
        for offset in [0, 7200, 14400]:
            with patch.object(h.time, "time", return_value=start + offset):
                await h.tick(self.r)
            if not offset:
                self.r.a.send.assert_not_awaited()
        self.assertEqual(collect.call_args_list[1].args[2]["gmail"], start - 7200)
        self.r.a.send.assert_awaited_once_with("owner", "WhatsApp\nEmail")

    @patch("dots.reminder_voice.isolated_reply", return_value="0:change")
    @patch.object(h, "google")
    def test_email_review(self, google, answer):
        google.return_value = {"messages":[dict(id="1", subject="private", body="secret",
                                                **{"from":"Nina <n@example.org>"})]}
        with tempfile.TemporaryDirectory() as temp:
            home = Path(temp)
            (home/"config.yaml").write_text("model: {default: sol}")
            result = h.gmail(home, self.now, 123, set())
            self.assertEqual(result, [(False, h.key("gmail","1"), "Email from Nina mentions a change of plans.")])
            self.assertIn("after:123", google.call_args.args[4])
            self.assertEqual(h.gmail(home, self.now, 123, {result[0][1]}), [])
            answer.assert_called_once()
            answer.return_value = "0:reply,send a message"
            self.assertEqual(h.gmail(home, self.now, 123, set()), [])


class ScheduleTest(IsolatedAsyncioTestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:", isolation_level=None)
        self.addCleanup(self.db.close)
        self.schedule = h.HeartbeatSchedule(self.db)

    def test_calendar_accelerates_and_expires(self):
        self.schedule.observe({"calendar": [(2200,"evt","meeting")]}, 100)
        self.assertEqual(self.schedule.interval(100), 10)
        self.assertEqual(h.HeartbeatSchedule(self.db).interval(1400), 5)
        self.assertEqual(self.schedule.interval(2200), 30)

    def test_urgent_message_cannot_prolong_itself(self):
        data = {"whatsapp": [(True, "a", "urgent")]}
        self.schedule.observe(data, 100)
        self.assertEqual(self.schedule.interval(100), 5)
        self.schedule.observe(data, 1301)
        self.assertEqual(self.schedule.interval(1301), 30)

    def test_resolved_and_failed_source(self):
        self.schedule.observe({"delegated": [("needs your input","abc","input")]}, 100)
        self.schedule.observe({}, 150)
        self.assertEqual(self.schedule.interval(151), 10)
        self.schedule.observe({"delegated": []}, 200)
        self.assertEqual(self.schedule.interval(201), 30)

    def test_chat_context(self):
        with patch.object(h.time, "time", return_value=100):
            self.assertIn("error", self.schedule.context("every minute"))
            self.assertEqual(self.schedule.context("awaiting_reply")["interval_minutes"], 10)
            self.assertEqual(self.schedule.context("imminent_deadline")["interval_minutes"], 5)
            self.assertEqual(self.schedule.interval(1400), 10)
            self.assertEqual(self.schedule.interval(1900), 30)
            self.assertEqual(self.schedule.context("resolved")["interval_minutes"], 30)
