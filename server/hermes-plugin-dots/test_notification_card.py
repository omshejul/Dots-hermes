"""Only the paired phone can fetch a complete card from a plain-text push."""
import asyncio
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock

from .adapter import DotsAdapter, _History


CARD = ('```html-preview\n<!DOCTYPE html><html lang="en">\n<head>'
        '<title>Trips &amp; dates</title></head>\n<body>' + '日' * 4000 + '</body></html>\n```')


class NotificationCard(IsolatedAsyncioTestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.history = _History(Path(tmp.name) / "events.db")
        self.addCleanup(self.history._db.close)
        self.phone, self.web = object(), object()
        self.a = SimpleNamespace(
            _clients={self.phone: dict(native=True, web=None), self.web: dict(native=False, web="browser")},
            _history=self.history, _push=AsyncMock(), _foreground=False, _lang="en",
            _dots={"other": {"name": "Other"}}, _agent_id="fixture",
            _push_sender=SimpleNamespace(enabled=True, tokens=["synthetic"], send=AsyncMock()))
        for method in ("_known", "_room_parts", "_chat_name", "_t"):
            setattr(self.a, method, getattr(DotsAdapter, method).__get__(self.a))

    def add(self, **fields):
        return self.history.add(dict(dict(type="message", id="event", role="agent", chat="owner",
                                          ts=123, final=True, text=CARD), **fields))

    async def push(self, event, preview=None):
        send = self.a._push_sender.send
        send.reset_mock()
        DotsAdapter._notify(self.a, "message", event["id"], preview or event["text"], event["chat"])
        await asyncio.sleep(0)
        send.assert_awaited_once()
        return send.await_args.args[0]

    async def request(self, event, ws=None, **fields):
        socket = ws or self.phone
        frame = dict(type="notification_card", id=event["id"], seq=event["seq"], chat=event["chat"], ref="req")
        self.a._push.reset_mock()
        await DotsAdapter._on_frame(self.a, {**frame, **fields}, socket)
        self.a._push.assert_awaited_once()
        reply, target = self.a._push.await_args.args
        self.assertIs(socket, target)
        return reply

    async def test_long_card_only_reaches_requester_without_mutating_history(self):
        for text, caption in [(CARD, "Trips & dates"), ("**Your options**\n" + CARD, "Your options"),
                              ("~~~HTML\n<p>Travel</p>\n~~~~", "View card in chat")]:
            event = self.add(text=text)
            writes = self.history._db.total_changes
            push = await self.push(event)
            self.assertEqual((push["body"], push["html_card"], push["seq"]), (caption, "true", str(event["seq"])))
            self.assertEqual(await self.request(event), dict(type="mobile_result", ref="req", ok=True, text=text))
            self.assertEqual(self.history._db.total_changes, writes)
            self.assertFalse(self.a._clients[self.phone]["foreground"])

    async def test_unfinished_raw_or_example_markup_does_not_leak(self):
        for text in (CARD[:-2], CARD[3:500], CARD[16:], "> " + CARD.replace("\n", "\n> "),
                     "````text\n" + CARD + "\n````", CARD.replace("html-preview", "html example"),
                     "<html><title>&lt;b&gt;Markup&lt;/b&gt;</title>", "```html\n\n```", "<style…",
                     "<strong>Unfenced</strong>", "html-preview\n<!doctype html>\n<meta charset="):
            event = self.add(text=text)
            push = await self.push(event)
            self.assertIn(push["body"], ("Trips & dates", "View card in chat"))
            self.assertNotIn("html_card", push)
            self.assertFalse((await self.request(event))["ok"])

    async def test_generic_previews_stay_private_and_ordinary_messages_stay_plain(self):
        event = self.add(reminder=True, personal_check=True)
        push = await self.push(event, "New check-in from Menaka")
        self.assertEqual((push["body"], push["personal_check"], push["ts"]), ("New check-in from Menaka", "true", "123"))
        self.assertNotIn("html_card", push)
        body = "See you at 4 <3\nList<String>\n3 < 4\n<https://example.com>\n" + "🍇" * 1100
        push = await self.push(self.add(text=body))
        self.assertNotIn("html_card", push)
        self.assertEqual(push["body"], body.encode()[:2997].decode("utf-8", "ignore") + "…")

    async def test_wrong_socket_identity_mismatch_and_cleared_history_are_rejected(self):
        event = self.add()
        rejected = dict(type="mobile_result", ref="req", ok=False)
        for changes in (dict(ws=self.web), dict(ws=object()), dict(seq=True), dict(seq=1.0), dict(seq=2),
                        dict(id=[]), dict(id="missing"), dict(chat="other"), dict(chat="missing"), dict(chat=None)):
            self.assertEqual(await self.request(event, **changes), rejected)
        self.history.clear_owner()
        self.assertEqual(await self.request(event), rejected)
        other = self.add(chat="other")
        self.assertEqual(await self.request(other, chat="owner"), rejected)
        self.assertTrue((await self.request(other))["ok"])
        self.a._dots.clear()
        self.assertEqual(await self.request(other), rejected)

    async def test_only_final_ordinary_agent_cards_can_be_fetched(self):
        for change in (dict(role="user"), dict(type="tool"), dict(kind="file"), dict(text="Hello"),
                       dict(final=False), dict(reminder=True), dict(personal_check=True), dict(ticket=True),
                       dict(control=True), dict(speaker="dot"), dict(hidden=True), dict(work_result=True)):
            event = self.add(**change)
            self.assertNotIn("html_card", await self.push(event))
            self.assertEqual(await self.request(event), dict(type="mobile_result", ref="req", ok=False))
