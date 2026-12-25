import asyncio
import hashlib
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
                result = await asyncio.to_thread(tools.prepare_message, "sms", "Sample", delivery="draft")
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

    async def test_old_phone_cannot_fall_back_to_blocked_dialog(self):
        request = dict(self.request, channel="whatsapp", delivery="arrive", place="home", replace_id="old")
        for one_time in (False, True):
            self.adapter._clients[self.phone]["one_time"] = one_time
            self.bridge.owner_turn(self.phone, "turn1")
            self.assertIn("error", await self.bridge.call(request))
        self.adapter._push.assert_not_awaited()

    async def test_channel_switch_tool_needs_no_guessed_text(self):
        with patch.object(tools, "_request") as call:
            self.assertIn("error", tools.prepare_message("email", delivery="switch"))
            call.assert_not_called()
            tools.prepare_message("whatsapp", delivery="switch")
            self.assertEqual("switch", call.call_args.args[0]["delivery"])
            tools.prepare_message("sms", replace_id="old")
            self.assertEqual("switch", call.call_args.args[0]["delivery"])
            self.assertEqual("old", call.call_args.args[0]["replace_id"])
            tools.prepare_message("whatsapp", delivery="arrive", place="home", replace_id="old")
            self.assertEqual("switch", call.call_args.args[0]["delivery"])

    async def test_protocol_diagnostics_send_only_fixed_codes(self):
        self.adapter._clients[self.phone].update(one_time=True, chat_consent=True)
        request = dict(self.request, channel="whatsapp", delivery="arrive", place="home", replace_id="old", proof="bad")
        for result, expected in [
            ({"error":"switch_protocol_mismatch", "data":"test"}, "switch_protocol_mismatch"),
            ({"status":"scheduled"}, "review_protocol_mismatch"), ({"status":"opened"}, "review_protocol_mismatch"),
            *[({"error": issue}, None) for issue in ("expired","closed","unavailable","location_permission",
                                                   "cancelled","missing_place","stale","unconfirmed")],
        ]:
            def push(frame, target):
                self.assertIs(target, self.phone)
                self.assertEqual("old", frame["args"]["replace_id"])
                self.assertNotIn("proof", frame["args"])
                self.bridge.receive(target, dict(ref=frame["ref"], type="draft_result", result=result))
            self.adapter._push.side_effect = push
            self.bridge.owner_turn(self.phone, "turn1")
            with patch("messaging_diagnostics.report") as report:
                outcome = await self.bridge.call(request)
                self.assertEqual("not_confirmed", outcome["status"])
                if expected:
                    report.assert_called_once_with(expected)
                else:
                    report.assert_not_called()

    async def test_messaging_tool_rejects_missing_or_conflicting_conditions(self):
        with patch.object(tools, "_request") as call:
            for delivery, place in (("arrive", ""), ("now", "home"), ("daily", "home"), ("draft", "home")):
                self.assertIn("error", tools.prepare_message("whatsapp", "Reached", delivery=delivery, place=place))
            call.assert_not_called()
            tools.prepare_message("whatsapp", "Reached", delivery="arrive", place="home")
            self.assertEqual("home", call.call_args.args[0]["place"])

    def answer(self, result):
        self.frames = []

        def push(frame, target):
            self.frames.append(frame["args"])
            self.bridge.receive(target, dict(ref=frame["ref"], type="draft_result", result=result))
        self.adapter._push.side_effect = push
        self.adapter._clients[self.phone].update(one_time=True, draft_files=True)
        self.bridge.owner_turn(self.phone, "turn1")

    async def test_file_is_shown_in_chat_and_bound_to_the_approval(self):
        folder = Path(self.enterContext(TemporaryDirectory()))
        path = folder / "ID.pdf"
        path.write_bytes(b"%PDF")
        event = dict(id="b"*32, name="ID.pdf", mime="application/pdf", size=4)
        self.adapter._send_file = AsyncMock(return_value=SimpleNamespace(success=True, message_id=event["id"]))
        self.adapter._history = SimpleNamespace(get=lambda i: event if i == event["id"] else None)
        self.adapter._stored_path = lambda _: path
        request = dict(self.request, channel="whatsapp", body="", delivery="now", file=str(path))
        self.answer({"status": "submitted"})
        self.adapter._clients[self.phone]["draft_files"] = False
        self.assertIn("latest Menaka app", (await self.bridge.call(request))["error"])
        self.adapter._clients[self.phone]["draft_files"] = True
        # A wrong path never reaches the phone and can be corrected in the same request.
        for bad in ("ID.pdf", str(folder), str(folder / "missing.pdf")):
            self.assertIn("error", await self.bridge.call(dict(request, file=bad)))
        with patch("place_bridge.MAX_SEND_BYTES", 3):
            self.assertIn("20 MB", (await self.bridge.call(request))["error"])
        self.adapter._send_file.assert_not_awaited()
        # The same request may send to a second person, each with its own approval.
        for _ in range(2):
            self.assertEqual("submitted", (await self.bridge.call(request))["status"])
        self.assertEqual(2, len(self.frames))
        self.assertEqual(hashlib.sha256(b"%PDF").hexdigest(), self.frames[0]["file"]["sha256"])
        self.assertEqual("b"*32, self.frames[0]["file"]["id"])

    async def test_next_step_depends_on_whether_anything_could_have_been_sent(self):
        for result, words in (({"error": "cancelled"}, "Stop and respect"), ({"error": "expired"}, "another way"),
                              ({"status": "failed"}, "another way"), ({"status": "rejected"}, "another way"),
                              ({"status": "unknown"}, "Never send it again"), ({"error": "unconfirmed"}, "Never send it again"),
                              ({"error": "Phone disconnected."}, "Never send it again")):
            self.answer(result)
            answer = await self.bridge.call(dict(self.request, delivery="now"))
            self.assertEqual("not_confirmed", answer["status"])
            self.assertIn(words, answer["instruction"])
            self.assertIn("error", await self.bridge.call(self.request))

    async def test_file_and_drive_tool_arguments(self):
        with patch.object(tools, "_request", return_value={"status": "submitted"}) as call, \
                patch.object(tools.subprocess, "run") as run:
            self.assertIn("error", tools.prepare_message("sms", file="/tmp/a.pdf"))
            self.assertIn("error", tools.prepare_message("whatsapp", file="/tmp/a.pdf", delivery="arrive", place="home"))
            self.assertIn("error", tools.prepare_message("drive", "Hi", recipient="anyone", file="drive_file-123"))
            run.return_value = SimpleNamespace(stdout=b'{"error":{"class":"not_found"}}')
            self.assertIn("error", tools.prepare_message("drive", recipient="anyone", file="drive_file-123"))
            call.assert_not_called()
            tools.prepare_message("whatsapp", file="/tmp/a.pdf")
            self.assertEqual("/tmp/a.pdf", call.call_args.args[0]["file"])
            run.return_value = SimpleNamespace(stdout=b'{"file":{"name":"Plan","webViewLink":"https://drive.example/1"}}')
            result = tools.prepare_message("drive", recipient="anyone", file="drive_file-123", account="a@example.org")
            self.assertEqual("https://drive.example/1", result["link"])
            self.assertEqual(dict(id="drive_file-123", name="Plan", role="reader", account="a@example.org"),
                             call.call_args.args[0]["file"])
