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
