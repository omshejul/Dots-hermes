"""Synthetic inbox rows only. No provider, usage or model requests."""
import json
import sqlite3
import tempfile
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

import httpx

from . import dictation, heartbeat as h, reminder_voice, reminders


class InboxReview(IsolatedAsyncioTestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        (self.home / "config.yaml").write_text("model: {default: gpt-6.3-astra}")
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
        self.model.return_value = "{}"
        self.headers = self.enterContext(patch.object(
            dictation, "_headers", return_value={"Authorization": "Bearer fake"}))
        self.post = self.enterContext(patch.object(httpx, "post", side_effect=self.skip_all))

    def cursors(self):
        return dict(self.db.execute("SELECT * FROM inbox_cursor"))

    async def test_small_batch_goes_straight_to_planner_and_silence_is_final(self):
        self.results["whatsapp"] = [(False, "plan", "Duplicate summary")]
        self.model.return_value = "{}"
        with self.assertLogs(h.log, level="INFO") as logs:
            await h.tick(self.r)
        self.collect.assert_called_once()
        self.model.assert_called_once()
        plan = self.model.call_args
        self.assertEqual(plan.args[2], "gpt-6.2-sol")
        self.assertEqual((plan.kwargs["effort"], plan.kwargs["stage"]), ("high", "heartbeat"))
        self.assertTrue(plan.kwargs["tools_off"])
        self.assertEqual(json.loads(plan.args[1])["inbox"], self.inbox)
        self.assertNotIn("Duplicate summary", plan.args[1])
        self.assertNotIn("Lunch tomorrow?", str(logs.output))
        self.assertEqual(self.cursors(), {"gmail": self.now, "whatsapp": self.now})
        self.assertEqual(self.guard.call_count, 2)
        # The handoff can outlive the messages returned by the direct read.
        self.results["inbox_context"] = {}
        await h.tick(self.r)
        self.assertNotIn("Duplicate summary", self.model.call_args.args[1])
        self.r.a.send.assert_not_awaited()

    @patch.object(h, "google")
    async def test_planner_sees_next_day_availability_without_private_titles(self, google):
        day = h.datetime.fromtimestamp(self.now, h.IST)
        google.return_value = dict(events=[dict(status="confirmed", id="x", summary="Private meeting",
            start=dict(dateTime="2030-01-06T09:00+05:30"), end=dict(dateTime="2030-01-06T10:00+05:30"))])
        self.results["calendar"] = h.calendar(self.home, day)
        self.inbox["gmail:invite"] = "Tomorrow at 9:30 am?"
        self.model.return_value = "{}"
        await h.tick(self.r)
        plan = json.loads(self.model.call_args.args[1])
        self.assertEqual(plan["busy"], [["2030-01-06T09:00:00+05:30", "2030-01-06T10:00:00+05:30"]])
        self.assertNotIn("Private meeting", str(plan))
        self.assertIn("gmail:invite", plan["inbox"])
        self.r.a.send.assert_not_awaited()

    def large_batch(self, size=230):
        self.inbox.update({f"gmail:bulk{i}": "General news " + "x" * 275 for i in range(size)})

    @staticmethod
    def skip_all(url, *, json, **kwargs):
        answers = [dict(name=q["name"], type="choice", choice="SKIP", confidence=1)
                   for q in json["questions"]]
        return httpx.Response(200, json={"answers": answers}, request=httpx.Request("POST", url))

    async def test_unfiltered_batches_keep_both_question_and_later_answer(self):
        self.inbox["whatsapp:plan"] = "Gold or white lettering? Please decide by 4."
        self.inbox.update({f"gmail:bulk{i}": "Weekend news" for i in range(62)})
        self.inbox["whatsapp:reply"] = "Thanks for calling, gold lettering it is."
        await h.tick(self.r)
        self.model.assert_called_once()
        self.assertEqual(self.model.call_args.args[2], "gpt-6.2-sol")
        self.assertEqual(list(json.loads(self.model.call_args.args[1])["inbox"].items()), list(self.inbox.items()))
        self.headers.assert_not_called()
        self.post.assert_not_called()

    async def test_budget_counts_multibyte_excerpts_not_just_message_count(self):
        self.inbox.clear()
        self.inbox.update({f"gmail:bulk{i}": "x"*285 for i in range(100)})
        await h.tick(self.r)
        self.post.assert_not_called()
        self.inbox.update({k: "क"*285 for k in self.inbox})
        await h.tick(self.r)
        self.post.assert_called_once()

    async def test_held_and_changed_evidence_survives_empty_selection(self):
        self.large_batch()
        self.db.execute("INSERT INTO decisions VALUES (?,?,?,0)", ("whatsapp:plan", "Lunch?", self.now+900))
        mailbox = "gmail-" + h.key("second@example.test")[:12]
        self.inbox.update({mailbox + ":" + h.key(mailbox, "update"): "Venue changed", "whatsapp:gone": "Cancelled"})
        await h.tick(self.r)
        self.model.assert_called_once()
        self.post.assert_called_once()
        plan = self.model.call_args
        request = self.post.call_args
        self.assertEqual(request.args[0], "https://api.openai.com/v1/decisions")
        self.assertEqual(request.kwargs["headers"]["Authorization"], "Bearer fake")
        data = request.kwargs["json"]
        self.assertEqual(data["model"], "gpt-6-luna")
        self.assertEqual(len(json.loads(data["input"])["rows"]), len(self.inbox))
        self.assertNotIn("whatsapp:plan", str(data))
        self.assertNotIn(mailbox, str(data))
        self.assertNotIn(mailbox, plan.args[1])
        self.assertEqual(set(json.loads(plan.args[1])["inbox"]), {"whatsapp:plan","gmail:1","whatsapp:gone"})

    async def test_out_of_order_choices_keep_uncertainty_in_original_order(self):
        self.large_batch()

        def classify(url, **kwargs):
            answers = self.skip_all(url, **kwargs).json()["answers"]
            answers[0]["confidence"] = .90
            answers[1]["confidence"] = .89
            answers[2]["choice"] = "KEEP"
            answers[3].pop("confidence")
            answers[4]["confidence"] = None
            return Mock(json=lambda: {"answers": answers[::-1]})

        self.post.side_effect = classify
        await h.tick(self.r)
        self.model.assert_called_once()
        self.assertEqual(list(json.loads(self.model.call_args.args[1])["inbox"]),
                         ["whatsapp:plan", "gmail:bulk0", "gmail:bulk1", "gmail:bulk2"])

    async def test_invalid_selection_or_timeout_retains_everything_without_retry(self):
        self.large_batch()
        for bad in ("missing", "duplicate", "wrong name", "refusal", "unknown choice", "timeout", "http",
                    True, "1", 1.01, -1):
            def broken(url, **kwargs):
                answers = self.skip_all(url, **kwargs).json()["answers"]
                if bad == "timeout":
                    raise httpx.ReadTimeout("private failure")
                if bad == "http":
                    return httpx.Response(403, json={"answers": answers}, request=httpx.Request("POST", url))
                if bad == "missing":
                    answers.pop()
                elif bad == "duplicate":
                    answers[0] = answers[1]
                elif bad == "wrong name":
                    answers[0]["name"] = "r999"
                elif bad == "refusal":
                    answers[0]["type"] = "refusal"
                elif bad == "unknown choice":
                    answers[0]["choice"] = "DROP"
                else:
                    answers[0]["confidence"] = bad
                return Mock(json=lambda: {"answers": answers})

            with self.subTest(bad=bad):
                self.collect.reset_mock()
                self.model.reset_mock()
                self.post.reset_mock()
                self.post.side_effect = broken
                with self.assertLogs(h.log, level="INFO") as logs:
                    await h.tick(self.r)
                self.collect.assert_called_once()
                self.post.assert_called_once()
                self.model.assert_called_once()
                self.assertEqual(json.loads(self.model.call_args.args[1])["inbox"], self.inbox)
                self.assertNotIn("private failure", str(logs.output))
                self.assertNotIn("Lunch tomorrow?", str(logs.output))

    async def test_second_request_failure_restores_even_first_group(self):
        self.large_batch(399)
        self.post.side_effect = [self.skip_all("https://example.test", json={
            "questions": [{"name": f"r{i}"} for i in range(400)]}), TimeoutError()]
        await h.tick(self.r)
        requests = [c.kwargs["json"] for c in self.post.call_args_list]
        self.assertEqual([len(q["questions"]) for q in requests], [400, 1])
        self.assertEqual(json.loads(requests[1]["input"])["rows"][0][0], 0)
        self.model.assert_called_once()
        self.assertEqual(json.loads(self.model.call_args.args[1])["inbox"], self.inbox)

    async def test_review_caps_requests_and_keeps_unseen_tail(self):
        self.large_batch(1200)
        await h.tick(self.r)
        self.assertEqual(self.post.call_count, 3)
        self.assertEqual(list(json.loads(self.model.call_args.args[1])["inbox"]),
                         ["gmail:bulk1198", "gmail:bulk1199"])

    async def test_missing_credentials_goes_straight_to_full_evidence(self):
        self.large_batch()
        self.headers.side_effect = FileNotFoundError()
        await h.tick(self.r)
        self.post.assert_not_called()
        self.assertEqual(json.loads(self.model.call_args.args[1])["inbox"], self.inbox)

    async def test_guard_stops_before_either_model_without_cursor_or_alert(self):
        self.large_batch()
        self.results["gmail"] = [(False, "other", "Generic")]
        for steps in ([True, False], [True, True, False]):
            with self.subTest(steps=steps):
                self.guard.side_effect = steps
                self.model.reset_mock()
                self.post.reset_mock()
                await h.tick(self.r)
                self.assertEqual(self.post.call_count, len(steps)-2)
                self.model.assert_not_called()
                self.assertFalse(self.cursors())
                self.r.a.send.assert_not_awaited()

    async def test_urgent_bypasses_both_models(self):
        self.large_batch()
        self.results["gmail"] = [(True, "urgent", "Urgent alert")]
        await h.tick(self.r)
        self.model.assert_not_called()
        self.post.assert_not_called()
        self.r.a.send.assert_awaited_once_with("owner", "Urgent alert")
        self.assertFalse(self.cursors())

    async def test_unavailable_planner_keeps_fallback_without_advancing_cursor(self):
        self.results["gmail"] = [(False, "other", "Email")]
        self.model.side_effect = TimeoutError()
        with self.assertLogs(h.log, level="WARNING"):
            await h.tick(self.r)
        self.r.a.send.assert_awaited_once_with("owner", "Email")
        self.assertFalse(self.cursors())

    async def test_empty_batch_skips_review_and_rechecks_planner_guard(self):
        self.inbox.clear()
        self.guard.side_effect = [True, False]
        await h.tick(self.r)
        self.model.assert_not_called()
        self.assertFalse(self.cursors())
        self.guard.side_effect = None
        self.model.return_value = "{}"
        await h.tick(self.r)
        self.model.assert_called_once()
        self.assertEqual(self.model.call_args.args[2], "gpt-6.2-sol")

    async def test_conversation_changed_during_review(self):
        self.large_batch()

        def changed(*args, **kwargs):
            self.r.hist.seq += 1
            return self.skip_all(*args, **kwargs)
        self.post.side_effect = changed
        await h.tick(self.r)
        self.post.assert_called_once()
        self.model.assert_not_called()
        self.assertFalse(self.cursors())
        self.r.a.send.assert_not_awaited()
