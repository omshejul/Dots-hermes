"""Prove the phone wake, specialist, and single planner agree on a disposable profile."""
import json
from pathlib import Path
import sqlite3
import tempfile
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import adapter, delegation, heartbeat as h, place_bridge, reminders, reminder_voice


class TeamGateway(IsolatedAsyncioTestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:", isolation_level=None)
        self.addCleanup(self.db.close)
        reminders.init(self.db)
        self.now = reminders.stamp("2030-01-01T10:00")
        self.enterContext(patch.object(h.time, "time", return_value=self.now))
        self.enterContext(patch.object(h, "allowed", return_value=True))
        self.schedule = h.HeartbeatSchedule(self.db, specialists=True)
        self.team = self.schedule.team
        self.ws = Mock(closed=False)
        self.phone = dict(device_info=True, native=True, routines=object())
        a = NS(_rooms={}, _clients={self.ws:self.phone}, heartbeat_schedule=self.schedule, send=AsyncMock())
        a.places = place_bridge.PlaceBridge(a)
        self.reading = dict(percent=9, charging=False, unplugged=True)
        a.places.call = AsyncMock(return_value={"routines":{"battery_now":self.reading}})
        home = Path(self.enterContext(tempfile.TemporaryDirectory()))
        (home/"config.yaml").write_text("model: {default: test}")
        self.r = NS(db=self.db, hist=NS(seq=0, page=lambda *args:([], False)), a=a,
                    busy=lambda:False, home=home, wake=Mock())
        self.source = "battery:2030-01-01"
        self.reply = self.enterContext(patch.object(reminder_voice, "isolated_reply", side_effect=self.answer))

    def answer(self, prompt, payload, *args, stage=None, **kw):
        data = json.loads(payload)
        if stage == "specialist_care":
            self.assertIn(self.source, data["evidence"])
            return json.dumps(dict(source=self.source, priority="now", finding="Suggest charging."))
        self.assertEqual(stage, "heartbeat")
        self.assertEqual(data["private_findings"][0]["source"], self.source)
        return json.dumps({"reminders":[dict(source=self.source,title="Plug in",at="2030-01-01T10:05")]})

    async def signal(self):
        await adapter.DotsAdapter._on_frame(self.r.a, {"type":"care_battery","percent":1}, self.ws)

    async def test_only_unique_authorized_phone_wakes_and_value_is_reread(self):
        self.phone.update(native=False)
        await self.signal()
        self.assertFalse(self.team.wakes)
        self.phone.update(native=True)
        self.r.a._clients[Mock(closed=False)] = self.phone.copy()
        await self.signal()
        self.assertFalse(self.team.wakes)
        self.r.a._clients = {self.ws:self.phone}
        self.r.a._rooms["owner"] = {}
        await self.signal()
        self.assertFalse(self.team.wakes)
        self.r.a._rooms.clear()
        await self.signal()
        self.assertEqual(self.team.wakes, {"care":self.now})
        self.db.execute("INSERT INTO tasks(id,title,next) VALUES('yesterday','Plug in',NULL)")
        await h.plan(self.r, {}, [], self.now)
        self.r.a.places.call.assert_awaited_once()
        self.assertEqual(self.reply.call_count, 2)
        self.assertEqual(self.db.execute("SELECT source FROM planned").fetchall(), [(self.source,)])
        self.assertFalse(self.team.wakes)
        self.r.a.send.assert_not_called()
        await self.signal()
        self.assertFalse(self.team.wakes)

    async def test_only_the_final_plan_is_applied_after_a_requested_opinion(self):
        self.phone["routines"] = None
        inbox = {"gmail-main:" + h.key("invite"): "Meeting tomorrow"}
        self.reply.side_effect = [json.dumps(dict(consult="work", next_minutes=5)),
                                  json.dumps(dict(source="gmail:1", priority="next", finding="Check timing.")),
                                  json.dumps(dict(consult="planning", next_minutes=120))]
        await h.plan(self.r, {"inbox_context":inbox}, [], self.now)
        self.assertEqual([c.kwargs["stage"] for c in self.reply.call_args_list],
                         ["heartbeat", "specialist_work", "heartbeat"])
        self.assertEqual(self.schedule.minutes, 120)
        final = json.loads(self.reply.call_args.args[1])
        self.assertNotIn("consult_options", final)
        self.assertEqual(final["private_findings"][0]["role"], "work")

    async def test_revoke_in_flight_leaves_no_decision(self):
        await self.signal()
        def revoke(*args, **kwargs):
            self.phone["routines"] = None
            return self.answer(*args, **kwargs)
        self.reply.side_effect = revoke
        with self.assertRaises(delegation.UsageSkipped):
            await h.plan(self.r, {}, [], self.now)
        self.assertEqual(self.reply.call_count,1)
        self.assertFalse(self.db.execute("SELECT * FROM planned").fetchall())
        self.assertFalse(self.db.execute("SELECT * FROM specialist_sessions").fetchall())

    async def test_urgent_alert_defers_the_battery_opportunity(self):
        await self.signal()
        with patch.object(h, "collect", return_value={"gmail":[(True,"id","Alert")]}):
            await h.tick(self.r)
        self.r.a.send.assert_awaited_once_with("owner","Alert")
        self.reply.assert_not_called()
        self.assertGreater(self.team.wakes["care"], self.now)

    def test_budget_renews_after_owner_reply_only(self):
        self.db.execute("CREATE TABLE events(seq INTEGER PRIMARY KEY,data TEXT)")
        for control,room in [(True,None),(False,"group")]:
            event = dict(type="message", role="user", chat="owner", room=room, control=control, ts=self.now*1000)
            self.db.execute("INSERT INTO events(data) VALUES(?)", (json.dumps(event),))
        self.assertEqual(reminders.quiet_since(self.db,1),1)
        self.db.execute("INSERT INTO events(data) VALUES(?)",(json.dumps(dict(event,room=None)),))
        self.assertEqual(reminders.quiet_since(self.db,1),self.now)

    def test_unflagged_selection_is_not_urgent(self):
        rows = [("Email","ref","Kai")]
        self.assertNotIn("urgent", h.review(rows,"0:safety")[0][-1])
        self.assertIn("urgent", h.review(rows,"!0:safety")[0][-1])
