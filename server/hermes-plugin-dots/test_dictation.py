"""A preview must never become a final draft after a disconnect or partial upload."""
import asyncio
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock

from aiohttp import WSMsgType

from .adapter import DotsAdapter
from .dictation import _stream, transcribe_pcm


def message(data):
    kind = WSMsgType.BINARY if isinstance(data, bytes) else WSMsgType.TEXT
    return SimpleNamespace(type=kind, data=data)


class Dictation(IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.phone, self.api = AsyncMock(), AsyncMock()
        self.phone.receive.side_effect = [message(b"abcd"), message("finish:4")]
        self.commit = asyncio.Event()
        self.api.send_json.side_effect = self.sent
        self.api.receive_json.side_effect = self.receive
        self.events = iter([
            {"type": "input_audio_buffer.committed", "item_id": "one"},
            self.completed("one", "Final text."),
        ])

    async def sent(self, event):
        if event["type"] == "input_audio_buffer.append":
            self.assertEqual(event["audio"], "YWJjZA==")
        if event["type"] == "input_audio_buffer.commit":
            self.commit.set()

    async def receive(self):
        if self.api.receive_json.await_count == 1:
            return {"type": "conversation.item.input_audio_transcription.delta", "delta": "Preview"}
        await self.commit.wait()
        return next(self.events)

    @staticmethod
    def completed(item, text):
        return {"type": "conversation.item.input_audio_transcription.completed",
                "item_id": item, "transcript": text}

    async def test_matching_final(self):
        await asyncio.wait_for(_stream(self.phone, self.api), 2)
        self.assertEqual([c.args[0] for c in self.phone.send_json.await_args_list],
                         [{"delta": "Preview"}, {"final": "Final text.", "bytes": 4}])

    async def test_corrupt_or_incomplete_upload(self):
        for frames in [(b"abcd", "finish:6"), (b"abc", "finish:3"), (b"", "finish:0"),
                       (b"abcd", "cancel"), (b"a" * 24002, "finish:24002")]:
            self.phone.receive.side_effect = list(map(message, frames))
            with self.assertRaises(ValueError):
                await asyncio.wait_for(_stream(self.phone, self.api), 2)
        self.assertFalse(self.commit.is_set())
        self.assertFalse(any("final" in c.args[0] for c in self.phone.send_json.await_args_list))

    async def test_no_partial_or_wrong_turn(self):
        committed = {"type": "input_audio_buffer.committed", "item_id": "one"}
        for events in [[committed, self.completed("two", "Wrong")], [committed, self.completed("one", " ")],
                       [self.completed("one", "Uncommitted")], [committed, committed], [{"type": "error"}]]:
            self.api.receive_json.reset_mock()
            self.phone.receive.side_effect = [message(b"abcd"), message("finish:4")]
            self.commit.clear()
            self.events = iter(events)
            with self.assertRaises(ValueError):
                await asyncio.wait_for(_stream(self.phone, self.api), 2)
        self.assertFalse(any("final" in c.args[0] for c in self.phone.send_json.await_args_list))

    async def test_reject_invalid_saved_audio_before_network(self):
        for encoded in [None, "", "AA==", "a" * (8 * 1024 * 1024 + 1)]:
            with self.assertRaises(ValueError):
                await transcribe_pcm(encoded)

    async def test_only_native_owner_can_stream(self):
        adapter = SimpleNamespace(_agent_id="one", reminders=True, _token="test", _web_origins=set(),
                                  _offered_web_token=DotsAdapter._offered_web_token,
                                  _web_tokens=SimpleNamespace(check=lambda token: "valid"))
        adapter._authorized = lambda request: DotsAdapter._authorized(adapter, request)
        headers = {"X-Menaka-Dictation": "pcm24", "X-Menaka-Agent": "one"}
        for extra, status in [({}, 401), ({"Authorization": "Bearer test", "X-Menaka-Agent": "other"}, 403),
                              ({"Sec-WebSocket-Protocol": "dots.token.valid"}, 403)]:
            reply = await DotsAdapter._handle_ws(adapter, SimpleNamespace(headers=headers | extra))
            self.assertEqual(reply.status, status)
