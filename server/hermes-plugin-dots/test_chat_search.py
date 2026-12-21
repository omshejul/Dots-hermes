"""Synthetic private message history. No profile, provider, approval or chat send."""
import json
from datetime import datetime
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

from . import reminder_voice
from .adapter import DotsAdapter, _History, _search_ranked


class ChatSearch(IsolatedAsyncioTestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.h = _History(Path(tmp.name) / "history.db")
        self.addCleanup(self.h._db.close)
        self.phone = object()
        self.a = SimpleNamespace(_history=self.h, _clients={self.phone: {"native": True}}, _push=AsyncMock())
        self.model = self.enterContext(patch.object(reminder_voice, "isolated_reply"))
        self.frame = dict(type="chat_search", ref="req", chat="owner", query="What was the cost?", zone="Asia/Kolkata")
        self.plan = json.dumps(dict(terms=["quote", "price"]))
        self.answer = json.dumps(dict(hits=[1], sources=[1], answer="The quote was ₹800."))

    def add(self, text, **fields):
        m = dict(type="message", role="agent", id="m"+str(self.h.seq+1),
                 ts=int(datetime.fromisoformat("2026-02-18T18:35:00+00:00").timestamp()*1000), text=text)
        return self.h.add(dict(m, **fields))

    async def run_search(self, **kwargs):
        await DotsAdapter._on_frame(self.a, dict(self.frame, **kwargs), self.phone)
        await self.a._search_task
        reply, recipient = self.a._push.await_args.args
        self.assertIs(recipient, self.phone)
        self.a._push.assert_awaited_once()
        return reply

    async def test_search_all_pages_visible_only_without_chat_writes(self):
        target = self.add("```html-preview\n<style>.secret {}</style><p>Quote ₹800</p>\n```")
        for i in range(170):
            self.add("Filler")
        for extra in (dict(chat="other"), dict(speaker="other"), dict(type="tool"), dict(kind="takeover"),
                      dict(type="approval"), dict(control=True), dict(final=False), dict(id="review-3"),
                      dict(hidden=True), dict(deleted=True)):
            self.add("secret quote", **extra)
        self.add("> secret quote\n\nThanks", role="user", reply_to="hidden")
        room = self.add("secret quote", role="user", room=["speaker"])
        self.add("secret quote", turn=room["id"])
        hidden = self.add("secret quote")
        self.model.side_effect = [self.plan, self.answer]
        result = await self.run_search(hidden=[hidden["seq"]])
        self.assertEqual(result["hits"][0]["id"], target["id"])
        self.assertEqual(result["hits"][0]["text"], "Quote ₹800")
        self.assertEqual(result["sources"], 1)
        self.assertEqual(result["answer"], "The quote was ₹800.")
        self.assertEqual(self.h.seq, hidden["seq"])
        self.assertEqual(self.h.revision, 0)
        for call in self.model.call_args_list:
            self.assertTrue(call.kwargs["strict"])
            self.assertNotIn("secret", call.args[1])
        self.assertNotIn("Quote ₹800", self.model.call_args_list[0].args[1])
        self.assertLessEqual(len(json.loads(self.model.call_args.args[1])["candidates"]), 36)

    async def test_hinglish_refinement_before_top_result_and_sender(self):
        self.add("", kind="file", name="old.pdf", role="user")
        self.add("", kind="file", name="ticket.pdf")
        self.add("", kind="voice", transcript="price")
        newer = self.add("", kind="file", name="return.pdf")
        self.model.side_effect = ['{"terms":["ticket"],"before":true,"from":"agent"}', '{"hits":[1]}']
        result = await self.run_search(query="Usse pehle wala", previous=["flight ticket"], anchor=newer["seq"])
        self.assertEqual(result["hits"][0]["text"], "ticket.pdf")
        self.assertFalse(result["answer"])
        self.assertIn("flight ticket", self.model.call_args.args[1])
        data = json.loads(self.model.call_args.args[1])
        self.assertEqual(data["prior_match"], "return.pdf")
        self.assertNotIn("return.pdf", str(data["candidates"]))
        self.assertNotIn("old.pdf", self.model.call_args.args[1])

    async def test_date_uses_local_midnight_and_explicit_day_wins(self):
        self.add("", kind="voice", transcript="price")
        self.add("quote", ts=1)
        self.model.side_effect = ['{"terms":["price"],"since":"2026-03-01"}', self.answer]
        result = await self.run_search(day="2026-02-19")
        self.assertEqual(result["hits"][0]["text"], "price")
        self.assertNotIn("quote", self.model.call_args.args[1])

    async def test_topic_stays_with_its_short_reply(self):
        first = self.add("What was the quote?", role="user")
        self.add("₹800", turn=first["id"])
        for i in range(70):
            self.add("unrelated")
        self.model.side_effect = [self.plan, '{"hits":[2,1],"sources":[2,1],"answer":"₹800"}']
        result = await self.run_search()
        self.assertEqual(result["hits"][0]["text"], "₹800")
        self.assertEqual(result["sources"], 2)
        self.assertNotIn("unrelated", self.model.call_args.args[1])

    async def test_hidden_anchor_fails_closed(self):
        self.add("hidden")
        result = await self.run_search(hidden=[1], previous=["last"], anchor=1)
        self.assertFalse(result["ok"])
        self.model.assert_not_called()

    async def test_empty_date_range_does_not_answer(self):
        self.add("quote")
        self.model.return_value = '{"terms":[],"until":"2026-02-18"}'
        result = await self.run_search()
        self.assertEqual(result["hits"], [])
        self.assertTrue(result["ok"])
        self.model.assert_called_once()

    def test_no_invented_results_or_answer_without_evidence(self):
        for invalid in (0, -1, 3, True, "1"):
            with self.assertRaises(ValueError):
                _search_ranked([{}], dict(hits=[invalid]))
        for sources in ([], [2]):
            result = _search_ranked([{}, {}], dict(hits=[1], answer="invention", sources=sources))
            self.assertEqual(result["answer"], "")
        result = _search_ranked(["first", "second"], dict(hits=[1, 1, 2], answer="ok", sources=[2]))
        self.assertEqual(result["hits"], ["second", "first"])

    async def test_control_frames_and_wrong_chat_cannot_query(self):
        await DotsAdapter._on_frame(self.a, self.frame, object())
        self.a._push.assert_not_awaited()
        await DotsAdapter._on_frame(self.a, dict(self.frame, chat="other"), self.phone)
        self.assertFalse(self.a._push.await_args.args[0]["ok"])
        self.model.assert_not_called()

    async def test_bad_input_and_provider_failure_return_generic_error(self):
        for kwargs in (dict(hidden=["1"]), dict(query=" "), dict(zone="../"), dict()):
            self.model.side_effect = RuntimeError("private words")
            self.a._push.reset_mock()
            self.assertEqual(await self.run_search(**kwargs), dict(type="chat_search", ref="req", ok=False))

    async def test_cancelled_query_and_cleared_history_discard_late_results(self):
        for mode in ("clear", "cancel", "disconnect"):
            self.a._clients[self.phone] = {"native": True}
            self.model.return_value = self.plan
            await DotsAdapter._on_frame(self.a, self.frame, self.phone)
            if mode == "clear":
                self.h.reset_seq += 1
            elif mode == "cancel":
                await DotsAdapter._on_frame(self.a, dict(self.frame, cancel=True), self.phone)
            else:
                self.a._clients.clear()
            await self.a._search_task
            self.a._push.assert_not_awaited()
