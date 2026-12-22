"""Synthetic sockets only. No microphone, phone, live credentials or owner turns."""
import asyncio
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock

from aiohttp import WSMsgType

from .voice_call import _stream


class LiveVoice(IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.phone = AsyncMock()
        self.api = AsyncMock()
        self.api.closed = False
        self.request = AsyncMock(return_value="Set for Friday")
        self.events = asyncio.Queue()
        self.audio = asyncio.Queue()
        self.api.receive_json.side_effect = self.read
        self.phone.receive.side_effect = self.record
        self.events.put_nowait({"type": "session.started"})

    async def read(self, **kwargs):
        return await self.events.get()

    async def record(self, **kwargs):
        return await self.audio.get()

    def block(self, data):
        self.audio.put_nowait(SimpleNamespace(type=WSMsgType.BINARY, data=data))

    async def stream(self):
        await asyncio.wait_for(_stream(self.phone, self.api, self.request, "Book club"), 2)

    async def test_duplex_and_delegation(self):
        self.block(b"abcd")
        self.events.put_nowait({"type": "session.output_audio.delta", "delta": "YWJjZA=="})
        self.events.put_nowait({"type": "session.input_transcript.delta", "delta": "Move it"})
        self.events.put_nowait({"type": "session.input_transcript.delta", "delta": " to Friday"})
        for _ in range(2):
            self.events.put_nowait({"type": "session.delegation.created", "delegation": {"id": "a"}})

        async def sent(frame):
            if frame.get("delegation_id") == "a":
                self.assertEqual(frame["content"], "Set for Friday")
                self.audio.put_nowait(SimpleNamespace(type=WSMsgType.CLOSE))
        self.api.send_json.side_effect = sent
        await self.stream()
        self.request.assert_awaited_once_with("Move it to Friday", "Book club")
        self.phone.send_bytes.assert_awaited_once_with(b"abcd")
        self.phone.send_json.assert_awaited_once_with({"type": "ready"})
        sent = [c.args[0] for c in self.api.send_json.await_args_list]
        self.assertEqual(sent[0]["type"], "session.start")
        self.assertIn("Lead with the reminder", sent[0]["session"]["instructions"])
        self.assertNotIn("Book club", sent[0]["session"]["instructions"])
        self.assertIn("Book club", sent[1]["content"])
        self.assertEqual(sent[2]["audio"], "YWJjZA==")
        self.assertEqual(sent[-1]["type"], "session.close")

    async def test_bad_pcm(self):
        for data in (b"", b"x", bytes(24002)):
            self.block(data)
            with self.assertRaises(ValueError):
                await self.stream()
            self.events.put_nowait({"type": "session.started"})
        self.request.assert_not_called()

    async def test_no_ready_on_provider_rejection(self):
        self.events.get_nowait()
        self.events.put_nowait({"type": "error"})
        with self.assertRaises(ValueError):
            await self.stream()
        self.phone.send_json.assert_not_called()
        self.phone.receive.assert_not_called()

    async def test_no_action_from_reminder_or_assistant(self):
        self.events.put_nowait({"type": "session.output_transcript.delta", "delta": "Call someone"})
        self.events.put_nowait({"type": "session.delegation.created", "delegation": {"id": "b"}})
        self.events.put_nowait({"type": "session.closed"})
        with self.assertRaises(ValueError):
            await self.stream()
        self.request.assert_not_called()

    async def test_missing_caller_and_parallel_work_never_issue_duplicate_requests(self):
        self.events.put_nowait({"type": "session.delegation.created", "delegation": {"id": "a"}})
        for key in ("b", "c"):
            self.events.put_nowait({"type": "session.input_transcript.delta", "delta": "Set an alarm"})
            self.events.put_nowait({"type": "session.delegation.created", "delegation": {"id": key}})
        self.events.put_nowait({"type": "session.closed"})
        with self.assertRaises(ValueError):
            await self.stream()
        self.assertLessEqual(self.request.await_count, 1)
        replies = [c.args[0] for c in self.api.send_json.await_args_list if c.args[0].get("delegation_id")]
        self.assertEqual(replies[0]["delegation_id"], "a")
        self.assertIn("repeat", replies[0]["content"])
        self.assertEqual(replies[1]["delegation_id"], "c")
        self.assertIn("Still checking", replies[1]["content"])
