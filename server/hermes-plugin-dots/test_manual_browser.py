"""Private phone browser, with a fake Chrome relay and a disposable account."""
import asyncio
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import patch
import uuid

from aiohttp import web, WSServerHandshakeError
from aiohttp.test_utils import TestClient, TestServer

from . import delegation as d
from .adapter import DotsAdapter


class ManualBrowser(IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.adapter = a = NS(_agent_id="one", _token="mock", _live_browser=True, _web_origins=set(),
                              _offered_web_token=DotsAdapter._offered_web_token, name="test",
                              _web_tokens=NS(check=lambda token: "valid"))
        a._authorized = lambda request: DotsAdapter._authorized(a, request)

        self.finished = asyncio.Event()

        async def handle(request):
            try:
                return await DotsAdapter._handle_ws(a, request)
            finally:
                self.finished.set()

        server = web.Application()
        server.router.add_get("/ws", handle)
        self.client = await self.enterAsyncContext(TestClient(TestServer(server)))
        self.headers = {"X-Menaka-Browser": "1", "Authorization": "Bearer mock", "X-Menaka-Agent": "one"}
        self.relay = self.enterContext(patch.object(d, "_browser_request", side_effect=self.request))
        self.tabs, self.actions = [], []
        self.closed = asyncio.Event()
        self.id = str(uuid.uuid4())

    async def request(self, socket, path, body=None):
        self.assertEqual(socket, "browser.sock")
        if path == "/live":
            return {"tabs": self.tabs}
        if path == "/navigate":
            self.assertEqual(body["url"], "https://example.org/")
            self.assertTrue(body["newTab"])
            self.assertRegex(body["job"], "^[a-f0-9]{32}$")
            self.tab = dict(job=body["job"], id=self.id, work=True, host="example.org", epoch=1, owner=None)
            self.tabs = [dict(self.tab, job="other"), dict(self.tab, work=False),
                         dict(self.tab, id="other"), self.tab]
            return {"tabId": self.id}
        if path == f"/tabs/{self.id}/close":
            self.assertIsNone(self.tab["owner"])
            self.closed.set()
            return {}
        self.assertEqual(path, f"/tabs/{self.id}/live")
        self.actions.append(body["action"])
        if body["action"] in ("take", "stop"):
            self.tab["epoch"] += 1
            self.tab["owner"] = body["owner"] if body["action"] == "take" else None
        if body["action"] == "watch" and body.get("lastFrame") != self.tab["epoch"]:
            return dict(self.tab, data="/9j/2Q==", frame=self.tab["epoch"], width=400, height=800)
        return self.tab

    async def connect(self):
        ws = await self.client.ws_connect("/ws", headers=self.headers)
        self.assertEqual(await ws.receive_json(timeout=2), {"type": "browser_ready"})
        return ws

    async def test_native_only_and_one_session(self):
        for extra, status in [({"Authorization": ""}, 401), ({"X-Menaka-Agent": "other"}, 403),
                              ({"Origin": "https://example.org"}, 403),
                              ({"Sec-WebSocket-Protocol": "dots.token.valid"}, 403)]:
            with self.assertRaises(WSServerHandshakeError) as error:
                await self.client.ws_connect("/ws", headers=self.headers | extra)
            self.assertEqual(error.exception.status, status)
        ws = await self.connect()
        with self.assertRaises(WSServerHandshakeError) as error:
            await self.connect()
        self.assertEqual(error.exception.status, 409)
        await ws.close()
        self.relay.assert_not_called()

    async def test_invalid_urls_and_chat_never_reach_chrome(self):
        frames = [dict(type="open", url=url) for url in ("http://example.org", "https://user@example.org",
                  "https://example.org:8443", "https://ex ample.org", "https://example.org/" + "a" * 4096)]
        frames += [dict(type="message", text="hello"), dict(type="open", url="https://example.org", job="other")]
        for frame in frames:
            self.finished.clear()
            ws = await self.connect()
            await ws.send_json(frame)
            await ws.receive(timeout=2)
            self.assertEqual(ws.close_code, 1008)
            await asyncio.wait_for(self.finished.wait(), 2)
        self.relay.assert_not_called()

    async def test_leaves_busy_browser_alone(self):
        self.tabs = [{"job": "unrelated"}]
        ws = await self.connect()
        await ws.send_json(dict(type="open", url="https://example.org/"))
        await ws.receive(timeout=2)
        self.assertEqual(ws.close_code, 1013)
        self.relay.assert_awaited_once_with("browser.sock", "/live")

    async def test_takeover_click_and_close_only_own_tab(self):
        ws = await self.connect()
        await ws.send_json(dict(type="open", url="https://example.org/"))
        first = await ws.receive_json(timeout=2)
        self.assertEqual(first["type"], "browser_active")
        watch = dict(type="browser_watch", on=True, session=first["session"], epoch=1)
        await ws.send_json(dict(watch, takeover=False))
        self.assertFalse((await ws.receive_json(timeout=2))["control"])
        tap = dict(type="browser_input", session=first["session"], seq=1, action="click", x=.3, y=.2)
        await ws.send_json(dict(tap, epoch=1))
        await ws.send_json(dict(watch, takeover=True))
        self.assertTrue((await ws.receive_json(timeout=2))["control"])
        self.assertEqual((await ws.receive_json(timeout=2))["type"], "browser_frame")
        await ws.send_json(dict(tap, epoch=2))
        await ws.close()
        await asyncio.wait_for(self.closed.wait(), 2)
        self.assertEqual(self.actions.count("click"), 1)
        self.assertEqual(self.actions[-1], "stop")
        await asyncio.wait_for(self.finished.wait(), 2)
        self.assertIsNone(self.adapter._manual_browser)
