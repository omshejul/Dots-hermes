"""Synthetic inbox rows only. No provider, usage or model requests."""
import json
import sqlite3
import tempfile
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import heartbeat as h, reminder_voice, reminders


class InboxReview(IsolatedAsyncioTestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        (self.home / "config.yaml").write_text("model: {default: planner}")
        self.now = reminders.stamp("2030-01-05T15:00")
        self.db = sqlite3.connect(":memory:", isolation_level=None)
        self.addCleanup(self.db.close)
        reminders.init(self.db)
        self.r = NS(db=self.db, home=self.home, wake=Mock(), busy=lambda: False,
                    hist=NS(seq=1, page=lambda *args: ([], False)), a=NS(send=AsyncMock()))
        self.inbox = {"gmail:noise": "Casual conversation", "whatsapp:plan": "Lunch tomorrow?"}
        self.results = dict(inbox_context=self.inbox, inbox_checked=["gmail", "whatsapp"])
        self.enterContext(patch.object(h.time, "time", return_value=self.now))
        self.guard = self.enterContext(patch.object(h, "allowed", return_value=True))
        self.collect = self.enterContext(patch.object(h, "collect", return_value=self.results))
        self.model = self.enterContext(patch.object(reminder_voice, "isolated_reply"))

    def cursors(self):
        return dict(self.db.execute("SELECT * FROM inbox_cursor"))

    async def test_review_then_plan_once_with_only_validated_original_evidence(self):
        self.results["whatsapp"] = [(False, "plan", "Duplicate summary")]
        self.model.side_effect = ["[1]", "{}"]
        with self.assertLogs(h.log, level="INFO") as logs:
            await h.tick(self.r)
        self.collect.assert_called_once()
        review, plan = self.model.call_args_list
        self.assertEqual(review.args[2:], ("gpt-6-luna", self.home / "codex/auth.json"))
        self.assertEqual(review.kwargs, dict(max_chars=1200, timeout=25, tools_off=True))
        self.assertEqual(json.loads(review.args[1])["rows"][1], [1, "whatsapp", "Lunch tomorrow?"])
        self.assertNotIn("whatsapp:plan", review.args[1])
        self.assertEqual(plan.args[2], "planner")
        self.assertEqual(json.loads(plan.args[1])["inbox"], {"whatsapp:plan": "Lunch tomorrow?"})
        self.assertNotIn("Casual conversation", plan.args[1])
        self.assertNotIn("Duplicate summary", plan.args[1])
        self.assertNotIn("Lunch tomorrow?", str(logs.output))
        self.assertEqual(self.cursors(), {"gmail": self.now, "whatsapp": self.now})
        self.assertEqual(self.guard.call_count, 3)

    async def test_held_and_changed_evidence_survives_empty_selection(self):
        self.db.execute("INSERT INTO decisions VALUES (?,?,?,0)", ("whatsapp:plan", "Lunch?", self.now+900))
        self.inbox.update({"gmail:update": "Venue changed", "whatsapp:gone": "Cancelled"})
        self.model.side_effect = ["[]", "{}"]
        await h.tick(self.r)
        inbox = json.loads(self.model.call_args.args[1])["inbox"]
        self.assertEqual(inbox, {k: v for k, v in self.inbox.items() if k != "gmail:noise"})

    async def test_bad_selection_and_timeout_use_local_rows_without_retry(self):
        for bad in ("[true]", "[-1]", "[2]", "[0,0]", '["1"]', '{"decision":"invented"}',
                    "not JSON", TimeoutError("private failure")):
            with self.subTest(bad=bad):
                self.collect.reset_mock()
                self.model.reset_mock()
                self.model.side_effect = [bad, "{}"]
                with self.assertLogs(h.log, level="INFO") as logs:
                    await h.tick(self.r)
                self.collect.assert_called_once()
                self.assertEqual(self.model.call_count, 2)
                self.assertEqual(json.loads(self.model.call_args.args[1])["inbox"], self.inbox)
                self.assertNotIn("private failure", str(logs.output))

    async def test_guard_stops_before_either_model_without_cursor_or_alert(self):
        self.results["gmail"] = [(False, "other", "Generic")]
        for steps in ([True, False], [True, True, False]):
            with self.subTest(steps=steps):
                self.guard.side_effect = steps
                self.model.reset_mock()
                self.model.return_value = "[]"
                await h.tick(self.r)
                self.assertEqual(self.model.call_count, len(steps)-2)
                self.assertFalse(self.cursors())
                self.r.a.send.assert_not_awaited()

    async def test_urgent_bypasses_both_models(self):
        self.results["gmail"] = [(True, "urgent", "Urgent alert")]
        await h.tick(self.r)
        self.model.assert_not_called()
        self.r.a.send.assert_awaited_once_with("owner", "Urgent alert")
        self.assertFalse(self.cursors())

    async def test_empty_batch_skips_luna_and_rechecks_planner_guard(self):
        self.inbox.clear()
        self.guard.side_effect = [True, False]
        await h.tick(self.r)
        self.model.assert_not_called()
        self.assertFalse(self.cursors())
        self.guard.side_effect = None
        self.model.return_value = "{}"
        await h.tick(self.r)
        self.model.assert_called_once()
        self.assertEqual(self.model.call_args.args[2], "planner")

    async def test_conversation_changed_during_review(self):
        def changed(*args, **kwargs):
            self.r.hist.seq += 1
            return "[]"
        self.model.side_effect = changed
        await h.tick(self.r)
        self.model.assert_called_once()
        self.assertFalse(self.cursors())
        self.r.a.send.assert_not_awaited()
