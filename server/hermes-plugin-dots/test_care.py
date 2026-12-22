import json
import sqlite3
import tempfile
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import care, reminders


class Care(IsolatedAsyncioTestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        home = Path(tmp.name)
        (home/"config.yaml").write_text("model: {default: gpt-6.3-astra}")
        self.db = sqlite3.connect(":memory:", isolation_level=None)
        self.addCleanup(self.db.close)
        reminders.init(self.db)
        self.now = reminders.stamp("2030-01-01T01:30")
        self.rows = []
        self.r = NS(db=self.db, home=home, hist=NS(seq=1,page=lambda *a:(self.rows,False)),
                    busy=Mock(return_value=False), a=NS(send=AsyncMock()))
        for obj, name, value in [(care.time,"time",self.now),(care,"allowed",True),
                                 (care,"calendar_context",[]),(care,"isolated_reply",'{"kind":"night","text":"Up late?"}')]:
            mock = patch.object(obj,name,return_value=value)
            self.reply = mock.start()
            self.addCleanup(mock.stop)

    async def test_confirm_once_and_cooldown(self):
        ticket = await care.prepare(self.r, True)
        self.assertTrue(ticket)
        self.assertEqual(self.reply.call_args.args[2], "gpt-6.2-sol")
        self.assertEqual(self.reply.call_args.kwargs["effort"], "low")
        data = json.loads(self.reply.call_args.args[1])
        self.assertEqual(data["choices"], ["night"])
        self.assertTrue({"messages", "response_windows", "profile", "feedback"} <= data.keys())
        self.assertTrue(data.keys().isdisjoint({"commitments", "tracked", "reminders", "drafts", "samples", "finished"}))
        self.r.a.send.assert_not_called()
        self.assertFalse(await care.deliver(self.r, "wrong"))
        self.assertTrue(await care.deliver(self.r, ticket))
        self.assertFalse(await care.deliver(self.r, ticket))
        self.r.a.send.assert_awaited_once_with("owner","Up late?",metadata={"personal_check":True})
        self.assertFalse(care.available(self.r,self.now+86400,True,[dict(role="user",ts=(self.now+80)*1000)]))
        self.assertFalse(care.available(self.r,self.now+4*86400,True,[]))

    async def test_stale_or_changed(self):
        ticket = await care.prepare(self.r, True)
        self.r.hist.seq += 1
        self.assertFalse(await care.deliver(self.r, ticket))
        self.r.a.send.assert_not_called()

    async def test_skip_and_throttle(self):
        self.reply.return_value = "SKIP"
        for _ in range(2):
            self.assertFalse(await care.prepare(self.r, True))
        self.reply.assert_called_once()

    async def test_quiet_and_busy(self):
        self.assertFalse(await care.prepare(self.r, False))
        self.rows.append(dict(role="user",ts=self.now*1000))
        self.assertFalse(await care.prepare(self.r, True))
        self.rows.clear()
        with patch.object(care, "calendar_context",return_value=None):
            self.assertFalse(await care.prepare(self.r, True))
        self.reply.assert_not_called()

    async def test_wake_window_prevents_night_check_even_on_an_unlock(self):
        reminders.manage(self.db, dict(action="add", title="Morning", at="2030-01-01T08:00",
                                       urgent=True, wake_up=True))
        self.assertFalse(await care.prepare(self.r, True))
        self.reply.assert_not_called()

    def test_day_and_context(self):
        self.assertTrue(care.available(self.r,self.now+36000,False,[]))
        self.rows.extend([dict(role="agent",type="message",personal_check=True,text="How was it?"),
                          dict(role="user",type="message",text="Great")])
        self.assertIn("How was it?",reminders.Reminders.last_prompt(self.r))

    async def test_no_usage(self):
        with patch.object(care,"allowed",return_value=False):
            self.assertFalse(await care.prepare(self.r, True))
        self.reply.assert_not_called()

    def unanswered(self, kind=None, hours=25):
        self.day = reminders.stamp("2030-01-04T12:00")
        sent = self.day - hours * 3600
        self.rows[:] = [
            dict(id="u", type="message", role="user", text="I need to send a quote by Friday", ts=(sent-60)*1000),
            dict(type="message", role="agent", turn="u", text="Have you picked a price?", ts=sent*1000, final=True),
        ]
        if kind:
            self.rows[-1].update(personal_check=True, reminder=True, turn=None)
            self.db.execute("INSERT INTO nudges VALUES (?,?,1)", ("care:"+kind+":old", sent))
        self.reply.return_value = '{"kind":"followup","text":"Start with the materials cost and add your time."}'

    async def test_private_question_one_useful_followup(self):
        self.unanswered()
        with patch.object(care.time, "time", return_value=self.day):
            ticket = await care.prepare(self.r, False)
            self.assertTrue(ticket)
            data = json.loads(self.reply.call_args.args[1])
            self.assertEqual(data["choices"], ["followup"])
            self.assertEqual(data["unanswered"], self.rows[-1]["text"])
            self.assertEqual(data["samples"], {})
            self.assertTrue({"commitments", "tracked", "reminders"} <= data.keys())
            self.r.a.send.assert_not_called()
            self.assertTrue(await care.deliver(self.r, ticket))
            self.assertFalse(await care.deliver(self.r, ticket))
        self.r.a.send.assert_awaited_once_with("owner", "Start with the materials cost and add your time.",
                                               metadata={"personal_check":True})
        self.assertIsNone(care.available(self.r, self.day + 86400, False, self.rows))
        self.rows.append(dict(role="agent", type="message", personal_check=True, final=True,
                              text="Start with the materials cost and add your time.", ts=self.day*1000))
        self.assertIsNone(care.available(self.r, self.day + 86400, False, self.rows))
        self.db.execute("DELETE FROM nudges")
        self.assertIsNone(care.available(self.r, self.day + 8*86400, False, self.rows))
        self.rows.append(dict(role="user", type="message", ts=(self.day+3600)*1000, text="Done"))
        self.assertEqual(care.available(self.r, self.day + 8*86400, False, self.rows), "regular")

    async def test_unanswered_checkin_is_selective(self):
        for kind in ("day:prep", "day:waiting", "day:interest", "day:pattern", "day:feeling",
                     "night:night", "day:followup", "day:routine", "day:outcome", "day:draft"):
            with self.subTest(kind=kind):
                self.db.execute("DELETE FROM nudges")
                self.unanswered(kind)
                expected = "followup" if kind in ("day:prep", "day:waiting") else None
                self.assertEqual(care.available(self.r, self.day, False, self.rows), expected)
                self.assertIsNone(care.available(self.r, self.day + 13*3600, True, self.rows))
                self.assertIsNone(care.available(self.r, self.day + 47*3600, False, self.rows))
                self.assertIsNone(care.available(self.r, self.day - 3601, False, self.rows))
                self.assertIsNone(care.available(self.r, self.day, False, []))

    async def test_followup_ignores_rooms_reminders_and_interrupted_turns(self):
        for change in (dict(room=["other"]), dict(speaker="other"), dict(control=True),
                       dict(reminder=True), dict(kind="approval"), dict(turn=None),
                       dict(final=False), dict(text="You're all set.")):
            self.unanswered()
            self.rows[-1].update(change)
            self.assertNotEqual(care.available(self.r, self.day, False, self.rows), "followup")
        self.unanswered()
        self.rows[0]["room"] = ["other"]
        self.assertNotEqual(care.available(self.r, self.day, False, self.rows), "followup")

    async def test_followup_rechecks_for_reply(self):
        self.unanswered("day:waiting")
        with patch.object(care.time, "time", return_value=self.day):
            ticket = await care.prepare(self.r, False)
            self.assertTrue(ticket)
            self.rows.append(dict(role="user", text="Leave it", ts=self.day*1000))
            self.r.hist.seq += 1
            self.assertFalse(await care.deliver(self.r, ticket))
        self.r.a.send.assert_not_called()

    async def test_daily_note_does_not_replace_an_unanswered_check(self):
        self.unanswered("day:waiting")
        question = self.rows[-1]["text"]
        self.rows.append(dict(role="agent", type="message", ts=(self.day-10800)*1000, text="Sending sunshine.",
                              personal_check=True, daily_note=True, final=True))
        self.db.execute("INSERT INTO nudges VALUES ('daily_note:2030-01-04',?,1)", (self.day-10800,))
        with patch.object(care.time, "time", return_value=self.day):
            self.assertTrue(await care.prepare(self.r, False))
            self.assertEqual(json.loads(self.reply.call_args.args[1])["unanswered"], question)

    async def test_followup_rechecks_time_and_nearby_reminders(self):
        self.unanswered("day:prep", hours=72)
        with patch.object(care.time, "time", return_value=self.day-1):
            ticket = await care.prepare(self.r, False)
            self.assertTrue(ticket)
        with patch.object(care.time, "time", return_value=self.day):
            self.assertFalse(await care.deliver(self.r, ticket))
        self.r.care_after = 0
        with patch.object(care.time, "time", return_value=self.day-1):
            ticket = await care.prepare(self.r, False)
            self.assertTrue(ticket)
            self.db.execute("INSERT INTO tasks(id,title,due) VALUES ('t','Call',?)", (self.day+900,))
            self.assertFalse(await care.deliver(self.r, ticket))
        self.r.a.send.assert_not_called()

    async def test_followup_cannot_repeat_or_switch_topics(self):
        self.unanswered("day:prep")
        for raw in ("SKIP", '{"kind":"interest","text":"Try a sketch."}',
                    '{"kind":"followup","text":"Have YOU picked a price!"}',
                    '{"kind":"followup","text":"Did you do it?"}'):
            self.reply.return_value = raw
            self.r.care_after = 0
            with patch.object(care.time, "time", return_value=self.day):
                self.assertFalse(await care.prepare(self.r, False))
        self.r.a.send.assert_not_called()
