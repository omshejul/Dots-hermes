import asyncio
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

import personal_tools as tools
from place_bridge import PlaceBridge


class Phone:
    closed = False


class DraftTest(IsolatedAsyncioTestCase):
    def setUp(self):
        self.phone, self.web, self.other = Phone(), Phone(), Phone()
        self.adapter = SimpleNamespace(
            _turns={"owner": "turn1"}, _push=AsyncMock(),
            _clients={self.phone: dict(drafts=True, foreground=True),
                      self.other: dict(drafts=True, foreground=True),
                      self.web: dict(drafts=True, foreground=True, web="browser")})
        self.bridge = PlaceBridge(self.adapter)
        self.request = dict(tool="prepare_message", channel="sms", body="Sample", recipient="", subject="")

    async def test_draft_is_private_and_one_time(self):
        async def push(frame, target):
            self.assertIs(self.phone, target)
            self.assertEqual("draft_request", frame["type"])
            self.assertEqual("turn1", frame["args"]["turn"])
            self.assertEqual("Sample", frame["args"]["body"])
            self.assertNotIn("approved", frame["args"])
            reply = dict(ref=frame["ref"], type="draft_result", result={"status": "opened"})
            for ws in (self.web, self.other):
                self.bridge.receive(ws, reply)
            self.bridge.receive(target, dict(reply, type="device_result"))
            self.bridge.receive(target, dict(reply, ref="old"))
            self.assertFalse(self.bridge.pending[frame["ref"]][1].done())
            self.assertIn("error", await self.bridge.call(self.request))
            self.bridge.receive(target, reply)
            self.bridge.receive(target, dict(reply, result={"status": "sent"}))

        self.adapter._push.side_effect = push
        with TemporaryDirectory(dir="/tmp") as directory, patch.object(tools, "HOME", Path(directory)):
            home = Path(directory) / ".hermes"
            home.mkdir()
            await self.bridge.start(home)
            try:
                self.bridge.owner_turn(self.phone, "turn1")
                result = await asyncio.to_thread(tools.prepare_message, "sms", "Sample")
                self.assertEqual("opened", result["status"])
                self.assertIn("error", await self.bridge.call(self.request))
                self.assertFalse(self.bridge.pending)
                self.adapter._push.assert_awaited_once()
            finally:
                self.bridge.close()

    async def test_requires_current_foreground_phone_turn(self):
        for ws, turn in [(self.web, "turn1"), (self.phone, None), (self.phone, "stale")]:
            self.bridge.owner_turn(ws, turn)
            self.assertIn("error", await self.bridge.call(self.request))
        self.bridge.owner_turn(self.phone, "turn1")
        self.adapter._clients[self.phone]["foreground"] = False
        self.assertIn("error", await self.bridge.call(self.request))
        self.adapter._clients[self.phone]["foreground"] = True
        self.bridge.disconnected(self.phone)
        self.assertIn("error", await self.bridge.call(self.request))
        self.adapter._clients[self.phone]["drafts"] = False
        self.bridge.owner_turn(self.phone, "turn1")
        self.assertIn("error", await self.bridge.call(self.request))
        self.adapter._push.assert_not_awaited()

    async def test_decline_or_fake_send_never_confirms_delivery(self):
        for answer in ({"error": "cancelled"}, {"status": "sent"}, {"approved": True}):
            self.bridge.owner_turn(self.phone, "turn1")
            self.adapter._push.side_effect = lambda frame, ws: self.bridge.receive(
                ws, dict(type="draft_result", ref=frame["ref"], result=answer))
            result = await self.bridge.call({**self.request, "approved": True})
            self.assertEqual("not_confirmed", result["status"])
            self.assertIn("error", await self.bridge.call(self.request))

    async def test_invalid_requests_never_reach_the_phone(self):
        with patch.object(tools, "_request") as call:
            for channel, body, subject in (("sms", " ", ""), ("email", "Hi", "a" * 181),
                                           ("sms", "Hi", "Test"), ("whatsapp", "✓" * 2001, ""), ("other", "Hi", "")):
                self.assertIn("error", tools.prepare_message(channel, body, subject=subject))
            call.assert_not_called()
