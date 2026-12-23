"""Offline reviews with a synthetic planner packet and a disposable session store."""
from datetime import datetime
import json
from pathlib import Path
import sqlite3
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import Mock, patch

from . import heartbeat, initiative, reminder_voice, specialists as s


def at(hour, minute=0, day=1):
    return int(datetime(2030, 1, day, hour, minute, tzinfo=s.IST).timestamp())


def advice(source, priority="next", revisit=None):
    return json.dumps(dict(source=source, finding="Check the ticket.", priority=priority, revisit_minutes=revisit))


class Specialists(IsolatedAsyncioTestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:", isolation_level=None)
        self.addCleanup(self.db.close)
        self.schedule = heartbeat.HeartbeatSchedule(self.db, specialists=True)
        self.team = self.schedule.team
        self.r = NS(home=Path("test"), a=NS(heartbeat_schedule=self.schedule))
        self.guard = self.enterContext(patch.object(heartbeat, "allowed", return_value=True))
        self.reply = self.enterContext(patch.object(reminder_voice, "isolated_reply", return_value="SKIP"))
        self.valid = Mock(return_value=True)
        self.data = dict(sources={}, context_only={}, commitments=[], lookback=[], wake_reason=None,
                         calendar=[], inbox={}, work_review_unlisted={}, worker_results={}, busy=[],
                         existing=[], ready={}, coverage={}, can_nudge=True)

    async def review(self, now=at(10), originals=None, failures=None, requested=None):
        self.data["now"] = datetime.fromtimestamp(now, s.IST).isoformat()
        return await self.team.review(self.r, self.data, originals or {}, failures or {}, now, self.valid, requested=requested)

    def stored(self):
        return self.db.execute("SELECT * FROM specialist_sessions").fetchall()

    async def test_direct_uses_only_the_brief_and_the_assigned_model_per_role(self):
        self.reply.return_value = advice("brief")
        models = dict(personal="gpt-6.2-sol", work="gpt-6.2-sol", care="gpt-6.2-sol",
                      auditor="gpt-6.3-astra", planning="gpt-6.3-astra")
        for role, model in models.items():
            with self.subTest(role=role):
                result = await s.consult(self.r, role, "Train plan", self.valid)
                self.assertEqual(result, "Check the ticket.")
                args, options = self.reply.call_args
                packet = json.loads(args[1])
                self.assertTrue(packet["direct"])
                self.assertEqual(packet["evidence"], {"brief": "Train plan"})
                self.assertEqual(args[2], model)
                self.assertEqual(options["stage"], "specialist_" + role)
                self.assertEqual(options["effort"], "low")
                self.assertTrue(options["strict"])
                self.assertTrue(options["tools_off"])
        self.assertIsNone(await s.consult(self.r, "other", "Train plan", self.valid))
        self.r.a.heartbeat_schedule = heartbeat.HeartbeatSchedule(self.db)
        self.assertIsNone(await s.consult(self.r, "planning", "Train plan", self.valid))
        self.assertEqual(self.reply.call_count, len(models))
        self.assertEqual(self.guard.call_count, len(models))
        self.assertFalse(self.stored())

    async def test_guard_stops_between_reviews(self):
        self.team.wakes.update(dict.fromkeys(s.SPECIALISTS, at(10)))
        self.data["sources"]["task:1"] = ["Print ticket", "", ""]
        self.guard.side_effect = [True, False]
        with self.assertRaises(s.UsageSkipped):
            await self.review()
        self.reply.assert_called_once()
        self.assertFalse(self.stored())

    async def test_stale_before_and_during_inference(self):
        self.valid.return_value = False
        self.assertIsNone(await s.consult(self.r, "care", "Check", self.valid))
        self.reply.assert_not_called()
        self.valid.return_value = True
        self.data["sources"]["event:1"] = ["Trip", "2030-01-02"]

        def revoke(*args, **kwargs):
            self.valid.return_value = False
            return advice("event:1", "now")

        self.reply.side_effect = revoke
        self.assertEqual(await self.review(requested="planning"), ([], []))
        self.reply.assert_called_once()
        self.assertFalse(self.stored())

    async def test_notes_stay_private_and_now_preempts_later_reviews(self):
        self.team.wakes.update(dict.fromkeys(s.SPECIALISTS, at(10)))
        self.data["sources"]["task:1"] = ["Print ticket", "", ""]
        self.data["routines"] = {"today": "device-only", "battery_now": dict(percent=12, charging=False, unplugged=True)}
        priorities = iter(("note", "next", "now"))

        def answer(prompt, payload, *args, **kwargs):
            return advice(next(iter(json.loads(payload)["evidence"])), next(priorities))

        self.reply.side_effect = answer
        findings, receipts = await self.review(failures={"failure:1": "Trigger failed"})
        self.assertEqual([x["priority"] for x in findings], ["next", "now"])
        self.assertEqual(self.reply.call_count, 3)
        self.assertEqual(len(receipts), 3)
        self.assertFalse(self.stored())
        self.team.accept(receipts)
        self.assertEqual(len(self.stored()), 3)
        self.assertNotIn("Check the ticket.", str(self.stored()))

    async def test_invalid_source_and_private_error_do_not_block_other_roles(self):
        self.team.wakes.update(dict.fromkeys(s.SPECIALISTS, at(10)))
        self.data["sources"]["task:1"] = ["Print ticket", "", ""]
        self.reply.side_effect = [advice("invented", "now"), RuntimeError("sensitive"), advice("task:1")]
        with self.assertLogs(s.log, level="WARNING") as logs:
            findings, receipts = await self.review()
        self.assertNotIn("sensitive", str(logs.output))
        self.assertEqual([x["source"] for x in findings], ["task:1"])
        self.team.accept(receipts)
        self.assertEqual(len(self.stored()), 1)

    async def test_changed_alias_is_not_new_evidence_and_revisit_survives_restart(self):
        self.data["sources"] = {"event:1": ["Trip", "2030-01-02"]}
        self.reply.return_value = advice("event:1", "note", 10)
        findings, receipts = await self.review(originals={"event:1": "event:stable"}, requested="planning")
        self.assertFalse(findings)
        self.team.accept(receipts)
        self.schedule.record(at(10))
        self.schedule = heartbeat.HeartbeatSchedule(self.db, specialists=True)
        self.r.a.heartbeat_schedule = self.schedule
        self.team = self.schedule.team
        self.assertEqual(self.schedule.due(at(10)), at(10, 10))
        self.data["sources"]["event:9"] = self.data["sources"].pop("event:1")
        aliases = {"event:9": "event:stable"}
        self.reply.return_value = "SKIP"
        self.assertEqual(await self.review(at(10, 9), aliases), ([], []))
        _, receipts = await self.review(at(10, 10), aliases)
        self.assertEqual(self.reply.call_count, 2)
        previous = json.loads(self.reply.call_args.args[1])["previous"]
        self.assertEqual([x["source"] for x in previous], ["event:9"])
        self.team.accept(receipts)
        self.assertEqual(await self.review(at(11), aliases), ([], []))
        self.data["sources"]["event:9"][1] = "2030-01-03"
        self.assertEqual(await self.review(at(11), aliases), ([], []))
        self.assertEqual(self.reply.call_count, 2)

    async def test_mail_only_reaches_the_selected_role_and_keeps_its_mailbox_on_revisit(self):
        ref = "gmail-012345abcdef:" + heartbeat.key("message")
        self.data["inbox"] = {"gmail:1": "Meeting tomorrow"}
        self.assertEqual(await self.review(), ([], []))
        self.reply.assert_not_called()
        self.reply.return_value = advice("gmail:1", "note", 10)
        _, receipts = await self.review(originals={"gmail:1":ref}, requested="work")
        self.reply.assert_called_once()
        self.assertEqual(self.reply.call_args.kwargs["stage"], "specialist_work")
        self.team.accept(receipts)
        self.assertEqual(self.team.rechecks(at(10, 10)), {ref})

    async def mail_review(self, now, ref, reply, *, role=None, alias="gmail:1"):
        self.data["inbox"] = {alias: "Private meeting update"}
        self.reply.reset_mock()
        self.reply.return_value = reply
        _, receipts = await self.review(now, {alias: ref}, requested=role)
        self.reply.assert_called_once()
        self.team.accept(receipts)
        return json.loads(self.reply.call_args.args[1])["previous"]

    async def test_independent_inbox_revisits_survive_other_reviews_restart_and_skip(self):
        first = "gmail-main:" + heartbeat.key("first")
        later = "gmail-012345abcdef:" + heartbeat.key("later")
        await self.mail_review(at(10), first, advice("gmail:1", "note", 10), role="work")
        # A new turn can reuse the same local alias for a different mailbox.
        previous = await self.mail_review(at(10, 1), later, advice("gmail:1", "note", 60), role="work")
        self.assertEqual(previous, [])
        self.data["inbox"] = {}
        self.reply.return_value = advice("task:1", "note")
        self.data["sources"] = {"task:1": ["Check draft", "", ""]}
        for minute in range(2, 6):
            aliases = {"task:1": "task:" + heartbeat.key(minute)}
            _, receipts = await self.review(at(10, minute), aliases, requested="work")
            self.team.accept(receipts)
        self.data["sources"] = {}
        self.schedule.record(at(10, 5))
        self.r.a.heartbeat_schedule = heartbeat.HeartbeatSchedule(self.db, specialists=True)
        self.team = self.r.a.heartbeat_schedule.team
        self.assertEqual(self.r.a.heartbeat_schedule.due(at(10, 5)), at(10, 10))
        self.assertFalse(self.team.rechecks(at(10, 9)))
        self.assertEqual(self.team.rechecks(at(10, 10)), {first})
        previous = await self.mail_review(at(10, 10), first, "SKIP", alias="gmail:7")
        self.assertEqual([row["source"] for row in previous], ["gmail:7"])
        self.assertTrue(previous[0]["review_due"])
        self.assertEqual(self.team.due(at(10, 10)), at(11, 1))
        self.assertFalse(self.team.rechecks(at(11)))
        self.assertEqual(self.team.rechecks(at(11, 1)), {later})
        await self.mail_review(at(11, 1), later, "SKIP")
        self.assertFalse(self.team.rechecks(at(11, 2)))
        self.assertNotIn("Private meeting update", str(self.stored()))

    async def test_missing_mail_waits_for_fresh_evidence_without_hiding_the_next_wake(self):
        first = "gmail-main:" + heartbeat.key("missing")
        later = "gmail-main:" + heartbeat.key("pending")
        await self.mail_review(at(10), first, advice("gmail:1", "note", 10), role="work")
        await self.mail_review(at(10, 1), later, advice("gmail:1", "note", 60), role="work")
        self.reply.reset_mock()
        self.assertEqual(await self.review(at(10, 10), {"gmail:1": later}), ([], []))
        self.reply.assert_not_called()
        self.assertEqual(self.team.due(at(10, 10)), at(11, 1))
        self.assertEqual(self.team.rechecks(at(10, 30)), {first})
        self.assertEqual(self.team.rechecks(at(11, 1)), {first, later})
        await self.mail_review(at(11, 1), later, "SKIP")
        self.assertEqual(self.team.rechecks(at(11, 2)), {first})
        await self.mail_review(at(11, 2), first, "SKIP")
        self.assertFalse(self.team.rechecks(at(11, 3)))

    async def test_one_finding_keeps_other_due_mail_for_the_next_ordinary_check(self):
        first = "gmail-main:" + heartbeat.key("quote")
        second = "gmail-main:" + heartbeat.key("visit")
        await self.mail_review(at(10), first, advice("gmail:1", "note", 15), role="work")
        await self.mail_review(at(10, 5), second, advice("gmail:1", "note", 10), role="work")
        self.data["inbox"] = {"gmail:1": "Quote", "gmail:2": "Visit"}
        self.reply.return_value = advice("gmail:2")
        findings, receipts = await self.review(at(10, 15), {"gmail:1": first, "gmail:2": second})
        self.team.accept(receipts)
        self.assertEqual([item["source"] for item in findings], ["gmail:2"])
        self.assertEqual(self.team.rechecks(at(10, 30)), {first})
        await self.mail_review(at(10, 30), first, "SKIP")
        self.assertFalse(self.team.rechecks(at(10, 31)))

    async def test_mail_review_cannot_schedule_a_wake_at_its_expiry(self):
        ref = "gmail-main:" + heartbeat.key("expires")
        await self.mail_review(at(10), ref, advice("gmail:1", "note", 1440), role="work")
        self.assertEqual(self.team.due(at(10)), float("inf"))

    async def test_legacy_mail_watch_honors_its_role_deadline_once(self):
        ref = "gmail-main:" + heartbeat.key("legacy")
        old = dict(at=at(10), ref=s.digest(ref), priority="note", watch=ref)
        self.db.execute("INSERT INTO specialist_sessions VALUES (?,?,?,?,?)",
                        ("work", at(10), "", at(10, 10), json.dumps([old])))
        self.assertFalse(self.team.rechecks(at(10, 9)))
        self.assertEqual(self.team.rechecks(at(10, 10)), {ref})
        await self.mail_review(at(10, 10), ref, "SKIP")
        self.assertFalse(self.team.rechecks(at(10, 11)))

    async def test_same_mail_has_separate_role_history_and_cannot_be_refetched_after_a_day(self):
        ref = "gmail-main:" + heartbeat.key("meeting")
        await self.mail_review(at(10), ref, advice("gmail:1", "note", 10), role="personal")
        previous = await self.mail_review(at(10, 1), ref, advice("gmail:1", "next", 60), role="work")
        self.assertEqual(previous, [])
        previous = await self.mail_review(at(10, 10), ref, "SKIP")
        self.assertEqual(self.reply.call_args.kwargs["stage"], "specialist_personal")
        self.assertEqual([row["priority"] for row in previous], ["note"])
        self.assertFalse(self.team.rechecks(at(10, 11)))
        self.assertEqual(self.team.rechecks(at(11, 1)), {ref})
        self.assertFalse(self.team.rechecks(at(10, 1, day=2)))

    def test_wake_shortens_planned_interval_without_postponing_an_existing_wake(self):
        self.schedule.decide(120)
        self.schedule.record(at(10))
        self.assertEqual(self.schedule.due(at(10)), at(12))
        with patch.object(s.time, "time", return_value=at(10)):
            self.team.wake("work", delay=60)
            self.team.wake("work", delay=120)
        self.assertTrue(self.schedule.changed.is_set())
        self.assertEqual(self.schedule.due(at(10)), at(10, 1))

    def test_findings_must_cite_an_exact_local_source(self):
        evidence = {"task:1": "Print ticket"}
        row = json.loads(advice("task:1"))
        for invalid in (dict(source="task:2"), dict(source=["task:1"]), dict(priority="urgent"),
                        dict(finding=" "), dict(finding="line\nbreak"), dict(finding="https://example.invalid"),
                        dict(finding="x" * 361)):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                s.parse(json.dumps(dict(row, **invalid)), evidence)
        for delay in (9, 1441, True, "30"):
            self.assertIsNone(s.parse(advice("task:1", revisit=delay), evidence)["revisit_minutes"])
        self.assertIsNone(s.parse("SKIP", evidence))

    async def test_only_confirmed_low_unplugged_battery_brings_care_forward(self):
        battery = dict(percent=15, charging=False, unplugged=True)
        self.data["routines"] = {"battery_now": battery}
        for invalid in (battery, dict(battery, percent=True), dict(battery, percent=-1),
                        dict(battery, percent=14, charging=True), dict(battery, percent=14, unplugged=False),
                        dict(percent=14, charging=False)):
            self.team.wakes["care"] = at(11)
            self.data["routines"]["battery_now"] = invalid
            self.assertEqual(await self.review(at(11)), ([], []))
        self.data["routines"]["battery_now"] = dict(battery, percent=14)
        self.team.wakes["care"] = at(11)
        _, receipts = await self.review(at(11))
        self.team.accept(receipts)
        self.assertEqual(await self.review(at(11, 30)), ([], []))
        self.reply.assert_called_once()

    async def test_private_evidence_stays_scoped_and_owner_clear_erases_receipts(self):
        self.team.wakes.update(dict.fromkeys(s.SPECIALISTS, at(10)))
        self.data.update(routines={"today": "device-only", "battery_now": dict(percent=12, charging=False, unplugged=True)}, ready={"task:1": "draft-only"},
                         lookback=[["10:00", "chat:1", "owner-only"]],
                         work_review_unlisted={"work:1": "work-only"},
                         calendar=[[at(11), "hidden-calendar-id", "Train"]])
        self.reply.return_value = "SKIP"
        _, receipts = await self.review(failures={"failure:1": "audit-only"})
        calls = {call.kwargs["stage"]: call.args[1] for call in self.reply.call_args_list}
        self.assertEqual(len(calls), 5)
        for stage, payload in calls.items():
            self.assertEqual("device-only" in payload, stage == "specialist_care")
            self.assertEqual("work-only" in payload, stage == "specialist_work")
            self.assertEqual("audit-only" in payload, stage == "specialist_auditor")
            self.assertNotIn("draft-only", payload)
            self.assertNotIn("hidden-calendar-id", payload)
        self.team.accept(receipts)
        self.assertEqual(len(self.stored()), 5)
        self.assertFalse(self.team.session("care", at(10))[1])
        for marker in ("owner-only", "work-only", "device-only", "audit-only", "Train"):
            self.assertNotIn(marker, str(self.stored()))
        initiative.clear(self.db)
        self.assertFalse(self.stored())
