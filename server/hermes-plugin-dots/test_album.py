import base64
import io
import sqlite3
import tempfile
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

from .album import album


class Albums(IsolatedAsyncioTestCase):
    async def test_reject_oversized_caption_before_saving_photos(self):
        with self.assertRaisesRegex(ValueError, "caption"):
            await album(None, {"photos": ["", ""], "caption": "x" * 16000 + " Do not publish"})

    async def test_album(self):
        from gateway.config import Platform
        from gateway.session import SessionSource
        from PIL import Image

        files = []
        for color in ("blue", "green"):
            buf = io.BytesIO()
            Image.new("RGB", (60, 60), color).save(buf, format="JPEG")
            files.append(base64.b64encode(buf.getvalue()).decode())
        with tempfile.TemporaryDirectory() as root:
            src = SessionSource(
                platform=Platform._add_pseudo_member("dots"),
                chat_id="owner",
                user_id="owner",
            )
            adapter = NS(
                _history=NS(add=lambda x: x, unquoted=lambda frame, text: text),
                _files_dir=Path(root),
                _source=lambda *a: src,
                _channel_prompt=lambda _: None,
                _push=AsyncMock(),
                handle_message=AsyncMock(),
            )
            await album(adapter, {"photos": files, "caption": "Compare"})
            self.assertEqual(adapter._push.await_count, 2)
            adapter.handle_message.assert_awaited_once()
            event = adapter.handle_message.call_args.args[0]
            self.assertEqual(event.text, "Compare")
            self.assertEqual(len(event.media_urls), 2)
            self.assertTrue(all(Path(p).exists() for p in event.media_urls))

            # A queued album gets a single receipt and stays one turn on retry.
            from .adapter import DotsAdapter, _History
            ws = object()
            adapter._clients = {ws: {"web": None, "foreground": True}}
            adapter.reminders = NS()
            adapter._history = _History(Path(root) / "history.db")
            self.addCleanup(adapter._history._db.close)
            adapter._ack = lambda *args: DotsAdapter._ack(adapter, *args)
            adapter._is_duplicate = lambda *args: DotsAdapter._is_duplicate(adapter, *args)
            adapter._push_others = AsyncMock()
            adapter.handle_message.reset_mock()
            adapter._push.reset_mock()
            frame = dict(type="album", photos=files, caption="Compare", client_id="album-1")
            await DotsAdapter._on_frame(adapter, frame, ws)
            receipt = adapter._history.receipt("album-1")
            self.assertEqual(receipt["seq"], 1)
            self.assertEqual(adapter._push.await_args_list[0].args, (receipt, ws))
            await DotsAdapter._on_frame(adapter, frame, ws)
            adapter._push.assert_awaited_with(receipt, ws)
            self.assertEqual(adapter._history.seq, 2)
            self.assertTrue(adapter._clients[ws]["foreground"])
            adapter.handle_message.assert_awaited_once()

            # What an upload quotes may be forgotten while its files are being saved.
            adapter._chat_of = lambda frame: "owner"
            quoted = "a" * 32
            write = Path.write_bytes

            def forget(path, data):
                with sqlite3.connect(adapter._history.path) as other:  # Files are written on another thread.
                    other.execute("INSERT OR IGNORE INTO forgotten VALUES (99,?)", (quoted,))
                return write(path, data)

            for kind, extra in (("album", {"photos": files}), ("file", {"data": files[0], "name": "a.jpg", "mime": "image/jpeg"})):
                adapter._history._db.execute("DELETE FROM forgotten")
                adapter.handle_message.reset_mock()
                frame = dict(type=kind, chat="owner", client_id="late-" + kind, caption="> Secret\n\n", reply_to=quoted, **extra)
                with patch.object(Path, "write_bytes", forget):
                    await (album(adapter, frame, ws) if kind == "album" else DotsAdapter._on_user_file(adapter, frame, ws))
                self.assertEqual(adapter.handle_message.await_args.args[0].text, "")
            self.assertFalse(adapter._history._db.execute("SELECT 1 FROM events WHERE data LIKE '%Secret%'").fetchall())

    async def test_parts(self):
        from .adapter import DotsAdapter

        ws = object()
        stub = NS(
            _clients={ws: {"web": None}}, _push=AsyncMock(), _on_user_file=AsyncMock()
        )
        part = {
            "client_id": "file",
            "type": "file_part",
            "count": 2,
            "part": 0,
            "data": "YWJj",
        }
        await DotsAdapter._on_frame(stub, part, ws)
        stub._on_user_file.assert_not_awaited()
        await DotsAdapter._on_frame(stub, {**part, "part": 1, "data": "ZA=="}, ws)
        self.assertEqual(
            base64.b64decode(stub._on_user_file.call_args.args[0]["data"]), b"abcd"
        )
        await DotsAdapter._on_frame(stub, {**part, "part": 1}, ws)
        stub._on_user_file.assert_awaited_once()
        self.assertEqual(stub._push.call_args.args[0]["code"], "bad_file")

    async def test_browser_cannot_use_phone_tools(self):
        from .adapter import DotsAdapter

        ws = object()
        stub = NS(_clients={ws: {"web": "browser"}}, _push=AsyncMock())
        for kind in ("dictate", "reminder_action", "reminder_check", "album"):
            await DotsAdapter._on_frame(stub, {"type": kind}, ws)
        stub._push.assert_not_awaited()
