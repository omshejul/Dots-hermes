"""Prove the phone wake, specialist, and single planner agree on a disposable profile."""
import json
from pathlib import Path
import sqlite3
import tempfile
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import adapter, delegation, heartbeat as h, place_bridge, reminders, reminder_voice, specialists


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

    async def review_packet(self, results, *, role="work", now=None):
        """Have the planner consult one adviser, which notes the first item without taking action."""
        self.phone["routines"] = None

        def answer(prompt, payload, *args, stage=None, **kwargs):
            if stage == "heartbeat":
                return json.dumps({"consult": role} if role else {})
            source = next(iter(json.loads(payload)["evidence"]))
            return json.dumps(dict(source=source, priority="note", finding="Check the deadline."))

        self.reply.reset_mock()
        self.reply.side_effect = answer
        await h.plan(self.r, results, [], now or self.now)
        calls = [c for c in self.reply.call_args_list if c.kwargs["stage"] != "heartbeat"]
        self.assertEqual([c.kwargs["stage"] for c in calls], ["specialist_" + role] if role else [])
        if calls:
            return json.loads(calls[0].args[1])

    async def test_open_task_survives_a_week_and_repeated_reviews_under_new_aliases(self):
        estimate = dict(id="a", title="Estimate", status="needsAction", due="2030-01-20")
        first = await self.review_packet({"tasks": [estimate]})
        earlier = dict(id="b", title="Drawings", status="needsAction", due="2030-01-12")
        results = {"tasks": [earlier, estimate]}
        shifted = await self.review_packet(results, now=self.now + 3600)
        estimate_ref = next(k for k, v in shifted["evidence"].items() if v[0] == "Estimate")
        self.assertNotIn(estimate_ref, first["evidence"])
        self.assertEqual([item["source"] for item in shifted["previous"]], [estimate_ref])
        for hour in range(2, 6):
            await self.review_packet(results, now=self.now + hour*3600)
        later = await self.review_packet(results, now=self.now + 8*86400)
        self.assertCountEqual([item["source"] for item in later["previous"]], later["evidence"])

    async def test_task_read_failure_preserves_history_but_closure_and_edits_retire_it(self):
        estimate = dict(id="a", title="Estimate", status="needsAction")
        results = {"tasks": [estimate]}
        await self.review_packet(results)
        await self.review_packet({}, role=None)
        # A task can also be absent from a shortened prompt while still open in the full list.
        backlog = [dict(id=str(i), title="Other", status="needsAction") for i in range(65)]
        await self.review_packet({"tasks": backlog + [estimate]}, role=None)
        self.assertTrue((await self.review_packet(results))["previous"])
        await self.review_packet({"tasks": []}, role=None)
        self.assertFalse((await self.review_packet(results))["previous"])
        edited = {"tasks": [dict(estimate, due="2030-01-10")]}
        self.assertFalse((await self.review_packet(edited))["previous"])

    def legacy_task(self, ident, title, at, revisit=0):
        ref = specialists.digest("task:" + h.key(ident, None, title, None))
        reviews = json.dumps([dict(at=at, ref=ref, priority="note")])
        self.db.execute("INSERT INTO specialist_sessions VALUES('work',?,'',?,?)", (at, revisit, reviews))
        return {"tasks": [dict(id=ident, title=title, status="needsAction")]}

    async def test_first_consultation_recognizes_an_older_legacy_task(self):
        results = self.legacy_task("a", "Estimate", self.now - 2*86400)
        packet = await self.review_packet(results)
        previous, = packet["previous"]
        self.assertEqual(packet["evidence"][previous["source"]][0], "Estimate")

    async def test_first_quiet_check_preserves_a_legacy_revisit(self):
        due = self.now + 600
        results = self.legacy_task("b", "Drawings", self.now - 600, due)
        await self.review_packet(results, role=None)
        self.assertEqual(self.team.due(self.now), due)

    async def test_failed_first_sync_does_not_discard_legacy_task_before_matching(self):
        results = self.legacy_task("a", "Estimate", self.now - 2*86400)
        await self.review_packet({}, role=None)
        packet = await self.review_packet(results, now=self.now + 3600)
        self.assertEqual(len(packet["previous"]), 1)
        self.assertFalse(packet["previous"][0]["review_due"])

    async def test_due_commitment_keeps_its_review_despite_newer_closed_and_waiting_topics(self):
        self.db.execute("""INSERT INTO commitments(id,title,state,changed,review_at,version)
            VALUES('old','Estimate','pending',?,?,'v1')""", (self.now, self.now + 600))
        first = await self.review_packet({}, role="auditor")
        self.assertFalse(next(iter(first["evidence"].values()))["ready"])
        self.db.executemany("""INSERT INTO commitments(id,title,state,changed,review_at,version)
            VALUES(?,'Other',?,?,?,'v1')""", [
                (f"{state}-{i}", state, self.now + i + 1, review_at)
                for state, review_at in (("completed", None), ("waiting", self.now + 3600)) for i in range(12)])
        later = await self.review_packet({}, role="auditor", now=self.now + 600)
        self.assertNotIn("completed", [t["state"] for t in later["evidence"].values()])
        previous, = later["previous"]
        topic = later["evidence"][previous["source"]]
        self.assertEqual(topic["id"], "old")
        self.assertTrue(topic["ready"])

    async def test_work_review_deadline_change_is_new_evidence(self):
        def results(deadline):
            return {"unlisted": {"review:" + h.key("same"): ["Drawings", deadline, "On hold", ""]}}

        await self.review_packet(results("2030-01-12"))
        self.assertTrue((await self.review_packet(results("2030-01-12")))["previous"])
        self.assertFalse((await self.review_packet(results("2030-01-15")))["previous"])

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

    async def test_chat_interrupts_unlock(self):
        from . import unlock
        unlock.decide(self.db, {"reason": "Review drawings"}, self.now)
        self.assertTrue(unlock.confirm(self.r, unlock.offer(self.r)))
        self.team.wakes["planning"] = self.now
        self.phone["routines"] = None

        def interrupt(*args, **kwargs):
            self.r.hist.seq += 1
            return "{}"

        self.reply.side_effect = interrupt
        with patch.object(h, "collect", return_value={}):
            await h.tick(self.r)
            self.assertIsNotNone(unlock.triggered(self.db, self.now))
            self.assertGreater(self.team.wakes["planning"], self.now)
            self.reply.side_effect = None
            self.reply.return_value = "{}"
            await h.tick(self.r)
            self.assertEqual(json.loads(self.reply.call_args.args[1])["wake_reason"], "Review drawings")
            self.assertIsNone(unlock.triggered(self.db, self.now))
            await h.tick(self.r)
            self.assertIsNone(json.loads(self.reply.call_args.args[1])["wake_reason"])
