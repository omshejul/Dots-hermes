"""Explicit quote IDs are navigation metadata. Quoted text still reaches older clients and Hermes."""
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

from .adapter import DotsAdapter, _History
from .album import album


class ReplyLinks(IsolatedAsyncioTestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.history = history = _History(self.root / "events.db")
        self.addCleanup(history._db.close)
        history.add(dict(type="message", role="agent", id="original", text="What time?"))
        self.ws = object()
        self.adapter = a = SimpleNamespace(
            _history=history, _files_dir=self.root, _push=AsyncMock(), _push_others=AsyncMock(),
            _chat_of=lambda f: "owner", _room_speakers=lambda *args: [], _cancel_room=AsyncMock(),
            handle_message=AsyncMock(), _source=lambda *args: None, _channel_prompt=lambda _: "")
        a._ack = lambda *args: DotsAdapter._ack(a, *args)
        a._is_duplicate = lambda *args: DotsAdapter._is_duplicate(a, *args)

    def test_missing_malformed_deleted_other_chat_and_non_messages_do_not_link(self):
        self.history.add(dict(type="action", id="action"))
        self.history.add(dict(type="tool", id="tool"))
        self.history.add(dict(type="message", role="user", id="foreign", chat="other"))
        for target in (None, [], 3, "", "unknown", "foreign", "tool", "action", "x" * 257):
            self.assertEqual({}, self.history.reply_link(dict(reply_to=target), "owner"))
        self.history.delete_chat("owner")
        self.assertEqual({}, self.history.reply_link(dict(reply_to="original"), "owner"))

    async def test_outgoing_history_replay_and_duplicate(self):
        text = "> What time?\n\nFive"
        frame = dict(text=text, reply_to="original", client_id="local")
        for _ in range(2):
            await DotsAdapter._on_user_message(self.adapter, frame, self.ws)
        self.adapter.handle_message.assert_awaited_once()
        self.assertEqual(text, self.adapter.handle_message.await_args.args[0].text)
        event = self.history.page("owner", None, 1)[0][0]
        self.assertEqual(text, event["text"])
        self.assertEqual("original", event["reply_to"])
        self.adapter._push_others.assert_awaited_once_with(event, self.ws)
        self.assertEqual([event], self.history.since(1)[0])

    async def test_file_and_album_link_only_captioned_event(self):
        data = "YWJj"
        caption = "> What time?\n\nSee photo"
        frame = dict(caption=caption, reply_to="original")
        cached = SimpleNamespace(kind="image", path=self.root / "image", media_type="image/jpeg")
        with patch("gateway.platforms.base.cache_media_bytes", return_value=cached):
            await DotsAdapter._on_user_file(self.adapter, dict(frame, data=data, client_id="file"), self.ws)
            await album(self.adapter, dict(frame, photos=[data, data], client_id="album"), self.ws)
        events = self.history.page("owner", None, 3)[0]
        self.assertEqual(["original", "original", None], [e.get("reply_to") for e in events])
        self.assertEqual([caption, caption], [call.args[0].text for call in self.adapter.handle_message.await_args_list])
