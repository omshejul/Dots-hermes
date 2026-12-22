import asyncio
import base64
import json
from datetime import datetime, timedelta, timezone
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

    async def test_routines_private_consent_focus_and_revocation(self):
        args = dict(tool="get_device_info", sections=["routines"], focus="places")
        with patch.object(personal_tools, "_request", return_value={}) as request:
            personal_tools.get_device_info(["routines", "usage"])
            personal_tools.get_device_info(["status"], focus="places")
            request.assert_not_called()
            personal_tools.get_device_info(["routines"], focus="places")
            request.assert_called_once_with(args)
        self.assertIn("error", await self.bridge.call(args))
        self.clients[self.phone].update(native=True, routines=object())
        self.adapter._rooms = {"owner": True}
        self.assertIn("error", await self.bridge.call(args))
        self.adapter._rooms.clear()
        self.assertIn("error", await self.bridge.call(dict(args, focus="history")))
        self.adapter._push.assert_not_awaited()
        sample = {"days": 4, "typical_time": "08:15"}
        summary = dict(window_days=30, weekday={"places": {"leave_home": dict(sample, address="private")},
                                                "phone": {"first_use": sample}}, raw=["private"])
        async def answer(frame, ws):
            self.assertIs(ws, self.phone)
            self.bridge.receive(ws, dict(ref=frame["ref"], type="device_result", result={"routines": summary}))
        self.adapter._push = answer
        self.assertEqual(await self.bridge.call(args),
                         {"routines": dict(window_days=30, weekday={"places": {"leave_home": sample}})})
        self.assertEqual(await self.bridge.call(dict(tool="get_device_info", sections=["status"])), {})
        async def revoked(frame, ws):
            await answer(frame, ws)
            self.clients[ws]["routines"] = None
        self.adapter._push = revoked
        self.assertIn("error", await self.bridge.call(args))
        self.assertFalse(self.bridge.pending)

    async def test_call_checks_require_a_number_and_a_bounded_zoned_time(self):
        now = datetime.now(timezone.utc)
        number = "+12025550101"
        since = (now-timedelta(minutes=5)).isoformat()
        with patch.object(personal_tools, "_request") as request:
            for sections, target, start in (
                (["calls"], "", since), (["calls"], "5550101", since), (["calls"], "+1*", since),
                (["calls"], number, ""), (["calls"], number, now.replace(tzinfo=None).isoformat()),
                (["calls"], number, (now-timedelta(hours=25)).isoformat()),
                (["calls"], number, (now+timedelta(minutes=5)).isoformat()),
                (["calls", "screen"], number, since), (["status"], number, since),
            ):
                reply = personal_tools.get_device_info(sections, target, start)
                self.assertEqual(reply["calls"]["status"], "unknown")
            request.assert_not_called()

    async def test_call_check_is_private_and_returns_only_a_status(self):
        since = (datetime.now(timezone.utc)-timedelta(minutes=5)).replace(microsecond=0)
        number = "+12025550101"
        args = dict(tool="get_device_info", sections=["calls"], call_number=number,
                    call_since_ms=int(since.timestamp()*1000))
        unsafe = {"calls": {"status": "positive_duration", "number": number, "seconds": 117},
                  "screenshot_jpeg": "unrequested"}
        expected = {"calls": {"status": "positive_duration"}}
        with patch.object(personal_tools, "_request", return_value=unsafe) as request:
            result = await personal_tools.app.call_tool("get_device_info", dict(
                sections=["calls"], call_number=number, call_since=since.isoformat()))
            self.assertEqual(json.loads(result[0].text), expected)
            request.assert_called_once_with(args)
            for denied in ({"error": "offline"}, {"calls": {"error": "sharing_off"}},
                           {"calls": {"status": "completed"}}, {"error": "stale", **unsafe}):
                request.return_value = denied
                result = personal_tools.get_device_info(["calls"], number, since.isoformat())
                self.assertEqual(result, {"calls": {"status": "unknown"}})
        self.adapter._rooms = {"owner": object()}
        self.assertEqual(await self.bridge.call(args), {"calls": {"status": "unknown"}})
        self.adapter._push.assert_not_awaited()
        self.adapter._rooms.clear()

        async def answer(frame, ws):
            self.assertIs(ws, self.phone)
            self.bridge.receive(ws, dict(ref=frame["ref"], type="device_result", result=unsafe))
        self.adapter._push = answer
        self.assertEqual(await self.bridge.call(args), expected)

    async def test_call_target_reaches_both_follow_up_tools(self):
        with patch.object(personal_tools, "command", return_value='{"status":"saved"}') as command:
            for action in ("follow_up", "track"):
                personal_tools.phone_reminder(action, "Call?", mode="phone_use", call_number="+12025550101")
                self.assertEqual(command.call_args.args[0]["call_number"], "+12025550101")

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

    async def test_private_hints_are_projected_and_never_return_text_or_ids(self):
        sections = ["activity", "sleep", "call_state", "notifications", "bluetooth"]
        args = dict(tool="get_device_info", sections=sections)
        self.assertIn("error", await self.bridge.call(args))
        self.clients[self.phone].update(native=True, foreground=True)
        self.adapter._rooms = {"owner": object()}
        self.assertIn("error", await self.bridge.call(args))
        self.adapter._rooms.clear()
        values = dict(activity={"state":"walking","trail":"private"},
                      sleep={"state":"asleep","last_sleep_start":"2026-12-21T18:00:00Z"},
                      call_state={"state":"busy","number":"private"},
                      notifications={"active":[dict(kind="delivery",package="org.example",age_minutes=8,text="private"),
                                               dict(kind="untrusted",package="private",age_minutes=1)]},
                      bluetooth={"enabled": True,"connected_kinds":["watch","private"],"address":"private"},
                      screenshot_jpeg="private", usage={"private": True})
        async def answer(frame, target):
            self.bridge.receive(target, dict(ref=frame["ref"], type="device_result", result=values.copy()))
        self.adapter._push = answer
        result = await self.bridge.call(args)
        self.assertEqual(set(result), set(sections))
        self.assertNotIn("private", json.dumps(result))
        self.assertEqual(result["call_state"], {"state":"busy"})
        self.assertEqual(result["bluetooth"]["connected_kinds"], ["watch"])
        self.assertEqual(result["notifications"]["active"], [dict(kind="delivery",package="org.example",age_minutes=8)])
        self.assertEqual(result["sleep"], values["sleep"])
        with patch.object(personal_tools, "_request", return_value=result) as request:
            response = await personal_tools.app.call_tool("get_device_info", {"sections":sections})
            self.assertEqual(json.loads(response[0].text), result)
            request.assert_called_once_with(args)
        response = await self.bridge.call(dict(tool="get_device_info", sections=["status"]))
        self.assertFalse(set(response) & set(sections))

    async def test_hint_request_cancelled_when_room_opens(self):
        self.clients[self.phone].update(native=True)
        async def answer(frame, target):
            self.adapter._rooms = {"owner": object()}
            self.bridge.receive(target, dict(ref=frame["ref"], type="device_result", result={"call_state":{"state":"busy"}}))
        self.adapter._push = answer
        self.assertIn("error", await self.bridge.call(dict(tool="get_device_info", sections=["call_state"])))
