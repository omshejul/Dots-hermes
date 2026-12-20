"""Relay Menaka tool calls to one paired Android client. Never persist locations."""
import asyncio
import json
import os
import uuid
import time


class PlaceBridge:
    def __init__(self, adapter):
        self.adapter = adapter
        self.pending = {}

    async def start(self, home):
        path = home / "menaka-places.sock"
        path.unlink(missing_ok=True)
        self.server = await asyncio.start_unix_server(self.handle, path=str(path))
        os.chmod(path, 0o600)

    def close(self):
        if hasattr(self, "server"):
            self.server.close()
        for _, future, _ in self.pending.values():
            if not future.done():
                future.set_result({"error": "Phone disconnected."})

    def disconnected(self, ws):
        for owner, future, _ in self.pending.values():
            if owner is ws and not future.done():
                future.set_result({"error": "Phone disconnected."})

    def receive(self, ws, frame):
        ref = frame.get("ref")
        pair = self.pending.get(ref) if isinstance(ref, str) else None
        if (pair and pair[0] is ws and not pair[1].done() and isinstance(frame.get("result"), dict)
                and frame.get("type", "place_result") == pair[2]):
            pair[1].set_result(frame["result"])

    async def call(self, args):
        if args.get("tool") == "alarm_notice":
            # Only the owner's private Unix socket can request a verified update.
            from .reminders import IST, datetime
            from gateway.platforms.event import MessageEvent, MessageType
            a = self.adapter
            ids = args.get("ids")
            if not isinstance(ids,list) or not 1 <= len(ids) <= 8 or not all(isinstance(i,str) for i in ids):
                return {"status":"invalid"}
            if a.reminders.busy() or not a.morning.idle.is_set():
                return {"status":"busy"}
            items = [i for i in a.reminders.profile()["items"] if i["id"] in ids and i.get("period")]
            if len(items) != len(ids):
                return {"status":"unverified"}
            times = [dict(time=datetime.fromtimestamp(i["next_ms"]/1000, IST).strftime(
                          "%H:%M" if i["period"] == 1 else "%A %H:%M"),
                          repeat="daily" if i["period"] == 1 else "weekly") for i in items]
            text = ("System update from Menaka: phone_reminder supports recurring alarms. "
                    "Confirm these verified alarm times and repeats to Shruti in one short sentence in IST. "
                    "Do not claim anything changed. No tools, writes or external sends. "
                    + json.dumps(times))
            await a.handle_message(MessageEvent(text=text, message_type=MessageType.TEXT,
                source=a._source("owner"), user_name="System", internal=True, allow_gateway_control=False,
                channel_prompt=a._channel_prompt("owner")))
            return {"status":"submitted"}
        if args.get("tool") == "heartbeat":
            return self.adapter.heartbeat_schedule.context(args["situation"])
        device = args.get("tool") == "get_device_info"
        phones = [ws for ws, c in self.adapter._clients.items()
                  if c.get("web") is None and not ws.closed and
                  (c.get("device_info") if device else c.get("places") and c.get("foreground"))]
        if len(phones) != 1:
            return {"error": "Open the updated Menaka chat on one phone and retry."}
        ws = phones[0]
        ref = uuid.uuid4().hex
        future = asyncio.get_running_loop().create_future()
        kind = "device" if device else "place"
        self.pending[ref] = ws, future, kind + "_result"
        try:
            await self.adapter._push({"type": kind + "_request", "ref": ref, "args": args}, ws)
            if device:
                return await asyncio.wait_for(future, 80 if "screen" in args["sections"] else 22)
            return await asyncio.wait_for(future, 6 if args["action"] == "list" else 45)
        except asyncio.TimeoutError:
            if device:
                return {"error": "Phone request expired. No current device data."}
            return {"status": "unconfirmed", "instruction": "Check Places on the phone. Do not claim success or repeat."}
        finally:
            self.pending.pop(ref, None)

    async def message(self, frame, ws):
        event_id = "place-" + uuid.UUID(frame["id"]).hex
        text = str(frame.get("text") or "").strip()
        if not 0 < len(text) <= 500:
            return
        history = self.adapter._history
        if not history.get(event_id):
            now = int(time.time() * 1000)
            sent = min(int(frame.get("ts") or now), now)
            event = history.add(dict(type="message", id=event_id, role="agent", chat="owner",
                                     text=text, ts=sent, final=True))
            await self.adapter._push(event)
        await self.adapter._push(dict(type="mobile_result", ref=frame.get("ref"), ok=True), ws)

    async def handle(self, reader, writer):
        try:
            args = json.loads(await asyncio.wait_for(reader.readline(), 3))
            result = await self.call(args)
            writer.write(json.dumps(result).encode() + b"\n")
            await writer.drain()
        finally:
            writer.close()
