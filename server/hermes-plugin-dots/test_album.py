import base64
import io
import tempfile
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock

from .album import album


class Albums(IsolatedAsyncioTestCase):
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
                _history=NS(add=lambda x: x),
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
