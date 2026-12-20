import asyncio
import base64
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

import personal_tools
from place_bridge import PlaceBridge


class Phone:
    closed = False


class DeviceInfo(IsolatedAsyncioTestCase):
    def setUp(self):
        self.phone, self.other = Phone(), Phone()
        self.clients = {self.phone: dict(device_info=True, foreground=False),
                        self.other: dict(device_info=True, web="browser", foreground=True)}
        self.adapter = SimpleNamespace(_clients=self.clients, _push=AsyncMock())
        self.bridge = PlaceBridge(self.adapter)

    async def test_private_mcp_round_trip_and_partial_consent(self):
        result = {"status": {"battery": {"percent": 65}}, "usage": {"error": "sharing_off"}}

        async def push(frame, target):
            self.assertIs(target, self.phone)
            self.assertEqual(frame["type"], "device_request")
            self.assertEqual(frame["args"]["sections"], ["status", "usage"])
            answer = dict(ref=frame["ref"], type="device_result", result=result)
            self.bridge.receive(self.other, {**answer, "result": {"wrong": "browser"}})
            self.bridge.receive(self.phone, {**answer, "type": "place_result", "result": {"wrong": "places"}})
            self.bridge.receive(self.phone, {**answer, "ref": "expired"})
            self.bridge.receive(self.phone, answer)

        self.adapter._push = push
        with TemporaryDirectory(dir="/tmp") as root, patch.object(personal_tools, "HOME", Path(root)):
            home = Path(root) / ".hermes"
            home.mkdir()
            await self.bridge.start(home)
            try:
                data = await asyncio.to_thread(personal_tools.get_device_info, ["status", "usage", "usage"])
                self.assertEqual(result, data)
                self.assertFalse(self.bridge.pending)
            finally:
                self.bridge.close()

    async def test_never_uses_web_old_or_ambiguous_clients(self):
        for first, second in [
            (dict(places=True, foreground=True), dict(device_info=True, web="browser")),
            (dict(device_info=True), dict(device_info=True)),
        ]:
            self.clients.update({self.phone: first, self.other: second})
            self.assertIn("error", await self.bridge.call(dict(tool="get_device_info", sections=["status"])))
        self.adapter._push.assert_not_awaited()

    async def test_disconnected_client_does_not_leave_a_waiter(self):
        self.adapter._push.side_effect = lambda frame, ws: self.bridge.disconnected(ws)
        data = await self.bridge.call(dict(tool="get_device_info", sections=["status"]))
        self.assertIn("disconnected", data["error"])
        self.assertFalse(self.bridge.pending)

    async def test_default_is_status_and_images_are_request_bound(self):
        raw = base64.b64encode(b"\xff\xd8\xff" + bytes(90000) + b"\xff\xd9").decode()
        with patch.object(personal_tools, "_request", return_value=dict(screenshot_jpeg=raw)) as request:
            self.assertEqual(personal_tools.get_device_info(), {})
            request.assert_called_once_with(dict(tool="get_device_info", sections=["status"]))
            request.return_value = dict(screenshot_jpeg=raw, screen={"source": "user_selected_image"})
            output = await personal_tools.app.call_tool("get_device_info", {"sections": ["screen"]})
            self.assertEqual(output[1].type, "image")
            self.assertEqual(output[1].data, raw)
            self.assertEqual(json.loads(output[0].text)["screen"]["source"], "user_selected_image")
            request.return_value = dict(screenshot_jpeg="wrong")
            self.assertIn("error", personal_tools.get_device_info(["screen"])["screen"])
            request.return_value = dict(status={"error": "sharing_off"})
            denied = await personal_tools.app.call_tool("get_device_info", {})
            self.assertIn("sharing_off", denied[0].text)
