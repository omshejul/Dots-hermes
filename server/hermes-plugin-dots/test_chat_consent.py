"""End-to-end bridge, owner history and socket frames. No model, contact or provider."""
import asyncio
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

from .adapter import DotsAdapter, _History
from .place_bridge import PlaceBridge


class Phone:
    closed = False


class ChatConfirmation(IsolatedAsyncioTestCase):
    def setUp(self):
        root = TemporaryDirectory()
        self.addCleanup(root.cleanup)
        history = _History(Path(root.name) / "events.db")
        self.addCleanup(history._db.close)
        self.phone = Phone()
        self.adapter = a = SimpleNamespace(
            _history=history, _push=AsyncMock(), _push_others=AsyncMock(), handle_message=AsyncMock(),
            _clients={self.phone: dict(web=None, foreground=True, drafts=True, one_time=True, chat_consent=True)},
            _turns={"owner": "turn"}, _chat_of=lambda f: f["chat"], _room_speakers=lambda *_: [],
        )
        a._is_duplicate = lambda *args: DotsAdapter._is_duplicate(a, *args)
        a._ack = lambda *args: DotsAdapter._ack(a, *args)
        a._mark_read = lambda *args: DotsAdapter._mark_read(a, *args)
        a.places = PlaceBridge(a)
        history.add(dict(id="turn", type="message", text="can you WhatsApp instead?", role="user", chat="owner"))

    async def begin(self):
        a = self.adapter
        a.places.owner_turn(self.phone, "turn")
        # Deliberately wrong tool mode, channel and edited text.
        self.request = dict(tool="prepare_message", delivery="now", channel="sms", body="guess", replace_id="old")
        self.task = asyncio.create_task(a.places.call(self.request))
        await asyncio.sleep(0)
        frame, target = a._push.await_args.args
        self.assertIs(self.phone, target)
        self.assertEqual("switch", frame["args"]["delivery"])
        self.assertEqual("whatsapp", frame["args"]["channel"])
        self.assertEqual("", frame["args"]["body"])
        self.assertEqual("old", frame["args"]["replace_id"])
        self.ref = frame["ref"]
        question = dict(type="draft_question", ref=self.ref,
                        text="Send “Hello” to +12025550101 via WhatsApp instead of SMS when you arrive at Home?")
        await DotsAdapter._on_frame(a, question, Phone())
        self.assertEqual(1, a._history.seq)
        await DotsAdapter._on_frame(a, question, self.phone)
        await DotsAdapter._on_frame(a, question, self.phone)
        self.assertEqual(2, a._history.seq)
        self.marker = "review-" + self.ref
        self.assertEqual(question["text"], a._history.get(self.marker)["text"])
        self.reply = dict(type="message", text="yes", chat="owner", client_id="typed", review_id=self.marker)

    async def finish(self, **result):
        await DotsAdapter._on_frame(self.adapter, dict(type="draft_result", ref=self.ref, result=result), self.phone)
        return await asyncio.wait_for(self.task, 1)

    async def test_same_turn_preamble_allowed_only_before_the_question(self):
        a = self.adapter
        a._history.add(dict(id="preamble", type="message", role="agent", turn="turn", text="Checking"))
        self.assertTrue(a.places._latest("turn", before_review=True))
        self.assertFalse(a.places._latest("turn"))
        a._history.add(dict(id="new", type="message", role="user", text="Another request"))
        self.assertFalse(a.places._latest("turn", before_review=True))

    async def test_only_new_direct_answer_reaches_authorization_once(self):
        await self.begin()
        a = self.adapter
        for change in (dict(review_id=""), dict(review_id="review-old"), dict(chat="other"),
                       dict(reply_to=self.marker), dict(reply_to=None), dict(room=["other"]), dict(text="> yes"), dict(text="yes if she asks"),
                       dict(text="yes\nnot now"), dict(client_id=None)):
            self.assertIsNone(a.places.take_answer(self.phone, {**self.reply, **change}))
        self.assertIsNone(a.places.take_answer(Phone(), self.reply))
        for attr in (dict(web="session"), dict(foreground=False)):
            with patch.dict(a._clients[self.phone], attr):
                self.assertIsNone(a.places.take_answer(self.phone, self.reply))
        await DotsAdapter._on_user_message(a, self.reply, self.phone)
        decision, target = a._push.await_args.args
        self.assertIs(self.phone, target)
        self.assertEqual(dict(type="draft_decision", ref=self.ref, yes=True, client_id="typed"), decision)
        await DotsAdapter._on_user_message(a, self.reply, self.phone)
        self.assertEqual("ack", a._push.await_args.args[0]["type"])
        self.assertEqual(3, a._history.seq)
        a.handle_message.assert_not_called()
        self.assertEqual("scheduled", (await self.finish(status="scheduled"))["status"])
        self.assertIn("error", await a.places.call(self.request))

    async def test_decline_does_not_grant_or_repeat(self):
        await self.begin()
        await DotsAdapter._on_user_message(self.adapter, dict(self.reply, text="No"), self.phone)
        self.assertFalse(self.adapter._push.await_args.args[0]["yes"])
        # Forgetting the request takes the question and answer with it.
        turn, question, answer = self.adapter._history.after("owner", 0, 9)
        self.assertEqual([turn["id"]] * 2, [question["exchange"], answer["exchange"]])
        self.assertIsNone(self.adapter.places.take_answer(self.phone, self.reply))
        self.assertEqual("cancelled", (await self.finish(error="cancelled"))["reason"])

    async def test_support_is_never_a_chat_answer(self):
        await self.begin()
        a = self.adapter
        a._agent_name, a._agent_id, a._token, a._rooms = "Menaka", "test", "synthetic", {}
        other = Phone()
        a._clients[other] = dict(native=True, web=None, foreground=True)
        payload = dict(action="change", comment="yes", chat="owner", agent_id="test", ts=123)
        frame = dict(type="support", ref="1" * 36, proof="a" * 64, payload=json.dumps(payload))
        with patch(__package__ + ".messaging_diagnostics.technical_request", return_value=dict(status="sent")):
            await DotsAdapter._on_frame(a, frame, other)
        a._push.assert_awaited_with(dict(type="mobile_result", ref=frame["ref"], status="sent"), other)
        self.assertEqual(2, a._history.seq)
        a.handle_message.assert_not_called()
        self.assertFalse(self.task.done())
        with patch(__package__ + ".messaging_diagnostics.report"):
            self.assertEqual("not_confirmed", (await self.finish(status="scheduled"))["status"])

    async def test_expiry_edit_and_intervening_turn_fail_closed(self):
        await self.begin()
        a = self.adapter
        with patch.dict(a.places.review, until=0):
            self.assertIsNone(a.places.take_answer(self.phone, self.reply))
        original = a._history.get(self.marker)["text"]
        a._history.update(self.marker, text="Another question")
        self.assertIsNone(a.places.take_answer(self.phone, self.reply))
        a._history.update(self.marker, text=original)
        a._history.add(dict(type="message", role="agent", chat="owner", id="another"))
        self.assertIsNone(a.places.take_answer(self.phone, self.reply))
        a.places.owner_turn(self.phone, "next")
        self.assertEqual("superseded", (await self.task)["reason"])

    async def test_unissued_grants_only_report_the_protocol_code(self):
        await self.begin()
        with patch(__package__ + ".messaging_diagnostics.report") as report:
            self.assertEqual("not_confirmed", (await self.finish(status="scheduled"))["status"])
            report.assert_called_once_with("review_protocol_mismatch")

    async def test_disconnection_prevents_replay(self):
        await self.begin()
        self.adapter.places.disconnected(self.phone)
        self.assertIsNone(self.adapter.places.take_answer(self.phone, self.reply))
        self.assertEqual("not_confirmed", (await self.task)["status"])

    async def test_history_cannot_authorize_or_interrupt_a_send(self):
        from .reminders import Reminders
        import time, uuid
        await self.begin()
        a = self.adapter
        a._agent_name = "Menaka"
        a.reminders = Reminders(a, None, None)
        other = Phone()
        frame = dict(type="phone_action", ts=int(time.time()*1000), ref="test", id=str(uuid.uuid4()),
                     code="alarm_stop", item="yes")
        for client in [dict(web="web"), dict(native=True,web="web"), dict(native=False,web=None)]:
            a._clients[other] = client
            await DotsAdapter._on_frame(a, frame, other)
        self.assertEqual(2,a._history.seq)
        a._clients[other] = dict(native=True,web=None)
        for _ in range(2):
            await DotsAdapter._on_frame(a, frame, other)
        self.assertEqual(3,a._history.seq)
        a.handle_message.assert_not_called()
        self.assertFalse(self.task.done())
        await DotsAdapter._on_user_message(a, self.reply, self.phone)
        self.assertTrue(a._push.await_args.args[0]["yes"])
        self.assertEqual("scheduled", (await self.finish(status="scheduled"))["status"])
        history = a._history.after("owner", 2, 10)
        self.assertEqual(["action","message","action"], [e["type"] for e in history])
        self.assertEqual("Message switched to WhatsApp", history[-1]["label"])
        a._history.clear_owner()
        self.assertEqual([], a._history.after("owner", 0, 10))
        with patch("time.time",return_value=time.time()+1):
            await DotsAdapter._on_frame(a, frame, other)
        self.assertFalse(a._push.await_args.args[0]["ok"])
