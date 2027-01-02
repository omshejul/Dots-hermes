import asyncio
import tempfile
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, patch
import personal_tools
from place_bridge import PlaceBridge


class Phone:
    closed = False


class BridgeTest(unittest.IsolatedAsyncioTestCase):
    async def test_private_tool_round_trip(self):
        phone, web = Phone(), Phone()
        attrs = dict(places=True, foreground=True)
        adapter = SimpleNamespace(_clients={web: dict(attrs, web="browser"), phone: attrs})
        bridge = PlaceBridge(adapter)

        async def push(frame, target):
            self.assertIs(target, phone)
            bridge.receive(web, dict(ref=frame["ref"], result={"wrong": True}))
            bridge.receive(phone, dict(ref=frame["ref"], result={"places": ["home"]}))

        adapter._push = push
        with tempfile.TemporaryDirectory(dir="/tmp") as root, patch.object(personal_tools, "HOME", Path(root)):
            home = Path(root) / ".hermes"
            home.mkdir()
            await bridge.start(home)
            try:
                self.assertEqual((home / "menaka-places.sock").stat().st_mode & 0o777, 0o600)
                result = await asyncio.to_thread(personal_tools.location_reminder, "list")
                self.assertEqual(result, {"places": ["home"]})
                self.assertFalse(bridge.pending)
                attrs["foreground"] = False
                self.assertIn("error", await bridge.call({"action": "list"}))
            finally:
                bridge.close()

    async def test_clock_from_private_phone_only_and_no_replay(self):
        phone, other = Phone(), Phone()
        client = dict(native=True, drafts=True, phone_clock=True, foreground=True)
        event = dict(id="turn", seq=1, role="user", type="message", chat="owner", text="Timer")
        history = SimpleNamespace(get=lambda key: event, reset_seq=0, after=lambda *args: [])
        adapter = SimpleNamespace(_clients={phone: client, other: client.copy()}, _history=history,
                                  _turns={"owner": "turn"}, _rooms={})
        bridge = PlaceBridge(adapter)
        bridge.owner_turn(phone, "turn")
        sent = []

        async def push(frame, ws):
            self.assertIs(ws, phone)
            self.assertEqual(frame["type"], "clock_request")
            self.assertEqual(frame["turn"], "turn")
            self.assertNotIn("owner_turn", frame["args"])
            sent.append(frame["args"])
            result = dict(type="clock_result", ref=frame["ref"], result={"status": "dispatched"})
            bridge.receive(other, result)
            bridge.receive(ws, dict(result, type="device_result"))
            if "seconds" in frame["args"]:
                bridge.disconnected(ws)
            else:
                if frame["args"]["action"] == "status":
                    result["result"] = dict(local_time="2030-01-01T10:00:00+05:30",
                                           time_zone="Asia/Kolkata", next_alarm=None)
                bridge.receive(ws, result)

        adapter._push = push
        args = dict(tool="phone_clock", owner_turn="turn", action="status")
        for changes in [dict(action="set_alarm", hour=24, minute=0),
                        dict(action="set_timer", seconds=True), dict(action="set_timer", seconds=86401),
                        dict(seconds=10), dict(owner_turn="stale"), dict(label="x"*101)]:
            self.assertIn("error", await bridge.call(dict(args, **changes)))
        for flag in ("native", "foreground", "phone_clock"):
            client[flag] = False
            self.assertIn("error", await bridge.call(args))
            client[flag] = True
        adapter._rooms["owner"] = "room"
        self.assertIn("error", await bridge.call(args))
        adapter._rooms.clear()
        self.assertFalse(sent)
        with tempfile.TemporaryDirectory(dir="/tmp") as root, patch.object(personal_tools, "HOME", Path(root)):
            home = Path(root) / ".hermes"
            home.mkdir()
            await bridge.start(home)
            try:
                invoke = personal_tools.phone_clock
                status = await asyncio.to_thread(invoke, "turn")
                self.assertIsNone(status["next_alarm"])
                alarm = await asyncio.to_thread(invoke, "turn", "set_alarm", hour=0, minute=0, label=" Test ")
                self.assertEqual(alarm["status"], "dispatched")
                self.assertEqual(sent[-1], dict(tool="phone_clock", action="set_alarm", hour=0, minute=0, label="Test"))
                duplicate = await asyncio.to_thread(invoke, "turn", "set_alarm", hour=0, minute=0)
                self.assertEqual(duplicate["status"], "unconfirmed")
                timer = await asyncio.to_thread(invoke, "turn", "set_timer", seconds=600)
                self.assertEqual(timer["status"], "unconfirmed")
                self.assertEqual(len(sent), 3)
                self.assertFalse(bridge.pending)
            finally:
                bridge.close()

    async def test_reconnect_before_dispatch_only(self):
        phone = Phone()
        adapter = SimpleNamespace(_clients={}, _turns={"owner": "turn"})
        bridge = PlaceBridge(adapter)

        async def push(frame, target):
            self.assertIs(target, phone)
            bridge.receive(phone, dict(ref=frame["ref"], result={"status": "saved"}))

        adapter._push = AsyncMock(side_effect=push)
        asyncio.get_running_loop().call_soon(adapter._clients.update, {phone: dict(places=True, foreground=True)})
        result = await bridge.call({"action": "add", "place": "test", "task": "test"})
        self.assertEqual(result, {"status": "saved"})
        adapter._push.assert_awaited_once()
        adapter._clients[Phone()] = dict(places=True, foreground=True)
        self.assertIn("Multiple", (await bridge.call({"action": "list"}))["error"])
        adapter._push.assert_awaited_once()

    async def test_offline_retry_adds_one_chat_message(self):
        events = {}
        def add(event):
            events[event["id"]] = event
            return event
        adapter = SimpleNamespace(_history=SimpleNamespace(add=add, get=events.get), _push=AsyncMock())
        bridge = PlaceBridge(adapter)
        frame = dict(id="a" * 32, ref="mobile", text="You’ve left work.")
        for _ in range(2):
            await bridge.message(frame, Phone())
        self.assertEqual(len(events), 1)
        self.assertEqual(adapter._push.await_count, 3)
        self.assertEqual(next(iter(events.values()))["text"], frame["text"])

    def test_invalid_commands(self):
        self.assertIn("error", personal_tools.location_reminder("add", "home", "call", after="25:12"))
        self.assertIn("error", personal_tools.location_reminder("edit", "home", "call"))
        self.assertIn("error", personal_tools.location_reminder("add", "home"))

    async def test_changed_turn_cancels_wait_and_disconnect_never_replays(self):
        phone = Phone()
        adapter = SimpleNamespace(_clients={}, _turns={"owner": "turn"}, _push=AsyncMock())
        bridge = PlaceBridge(adapter)
        args = dict(action="add", place="studio", task="test")
        asyncio.get_running_loop().call_soon(adapter._turns.update, {"owner":"other"})
        self.assertIn("turn changed", (await bridge.call(args))["error"])
        adapter._push.assert_not_awaited()
        adapter._clients[phone] = dict(places=True, foreground=True)
        adapter._push.side_effect = lambda frame, ws: bridge.disconnected(ws)
        self.assertEqual((await bridge.call(args))["status"], "unconfirmed")
        adapter._push.assert_awaited_once()
