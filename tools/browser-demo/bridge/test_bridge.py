"""Exercise the browser-only endpoint with a disposable Mac socket and fictional install."""
import asyncio
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import uuid

from aiohttp import web, WSServerHandshakeError
from aiohttp.test_utils import TestClient, TestServer

import bridge


class BridgeTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        home = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.object(Path, "home", return_value=home))
        token = home / "token"
        token.write_text("a" * 64)
        token.chmod(0o600)
        self.headers = {"Authorization": "Bearer " + "a" * 64, "X-Menaka-Test-Device": str(uuid.uuid4())}
        self.binding = home / "token.device"
        self.binding.write_text(self.headers["X-Menaka-Test-Device"])
        self.tab = {}
        self.calls = []
        self.closed = asyncio.Event()
        mac = web.Application()
        mac.router.add_route("*", "/{tail:.*}", self.relay)
        runner = web.AppRunner(mac)
        await runner.setup()
        self.addAsyncCleanup(runner.cleanup)
        path = home / ".config/menaka-work/browser.sock"
        path.parent.mkdir(parents=True)
        await web.UnixSite(runner, str(path)).start()
        self.client = await self.enterAsyncContext(TestClient(TestServer(bridge.application(token))))

    async def relay(self, request):
        if request.path == "/live":
            return web.json_response({"tabs": [self.tab] if self.tab else []})
        data = await request.json()
        if request.path == "/navigate":
            self.assertIs(data["newTab"], True)
            self.tab = dict(job=data["job"], id=str(uuid.uuid4()), work=True, epoch=1,
                            host="example.org", desktop=False, owner=None)
            return web.json_response({"tabId": self.tab["id"]})
        if request.path == f"/tabs/{self.tab['id']}/close" and self.tab["owner"] is None:
            self.closed.set()
            return web.json_response({})
        self.assertEqual(request.path, f"/tabs/{self.tab['id']}/live")
        action = data["action"]
        self.calls.append(action)
        if action in ("take", "stop"):
            self.tab["epoch"] += 1
            self.tab["owner"] = data["owner"] if action == "take" else None
        if action == "watch" and data.get("lastFrame") != self.tab["epoch"]:
            return web.json_response(dict(self.tab, data="/9j/2Q==", frame=self.tab["epoch"], width=400, height=800))
        return web.json_response(self.tab)

    async def denied(self, status, **headers):
        with self.assertRaises(WSServerHandshakeError) as failure:
            await self.client.ws_connect("/dots/test-browser", headers={**self.headers, **headers})
        self.assertEqual(failure.exception.status, status)

    async def test_missing_pairing_cannot_be_claimed(self):
        self.binding.unlink()
        await self.denied(401)
        self.assertFalse(self.binding.exists())

    async def test_only_new_work_tab_is_visible(self):
        tab = bridge.WorkTab(object())
        tab.ident = str(uuid.uuid4())
        expected = dict(job=tab.job, id=tab.ident, work=True)
        for other in (dict(expected, work=False), dict(expected, id=str(uuid.uuid4())),
                      dict(expected, job=uuid.uuid4().hex)):
            self.tab = other
            self.assertEqual(await tab._find(tab._jobs()), (None, {}))
        self.tab = expected
        self.assertEqual([row async for _, row in tab._tabs(tab._jobs())], [expected])

    async def test_work_control_and_disconnect(self):
        await self.denied(401, Authorization="Bearer wrong")
        await self.denied(401, Origin="https://example.org")
        ws = await self.client.ws_connect("/dots/test-browser", headers=self.headers)
        await ws.send_json(dict(type="open", url="https://example.org"))
        first = await ws.receive_json(timeout=2)
        await self.denied(409)
        await self.denied(401, **{"X-Menaka-Test-Device": str(uuid.uuid4())})
        session = first["session"]
        self.assertEqual(first["type"], "browser_active")
        watch = dict(type="browser_watch", on=True, session=session, epoch=1)
        await ws.send_json(dict(watch, takeover=False))
        self.assertFalse((await ws.receive_json(timeout=2))["control"])
        tap = dict(type="browser_input", session=session, seq=1, action="click", x=.4, y=.2)
        await ws.send_json(dict(tap, epoch=1))
        await ws.send_json(dict(watch, takeover=True))
        self.assertTrue((await ws.receive_json(timeout=2))["control"])
        self.assertEqual((await ws.receive_json(timeout=2))["type"], "browser_frame")
        await ws.send_json(dict(tap, epoch=2))
        await ws.close()
        await asyncio.wait_for(self.closed.wait(), 2)
        self.assertEqual(self.calls.count("click"), 1)
        self.assertLess(self.calls.index("take"), self.calls.index("click"))
        self.assertEqual(self.calls[-1], "stop")

    async def test_reject_non_browser_or_busy(self):
        for data, code in [(dict(type="message", text="hello"), 1008),
                           (dict(type="open", url="http://example.org"), 1008),
                           (dict(type="open", url="https://example.org"), 1013)]:
            self.tab = {"job": "other"}
            ws = await self.client.ws_connect("/dots/test-browser", headers=self.headers)
            await ws.send_json(data)
            await ws.receive(timeout=2)
            self.assertEqual(ws.close_code, code)
            self.assertEqual(self.tab, {"job": "other"})
