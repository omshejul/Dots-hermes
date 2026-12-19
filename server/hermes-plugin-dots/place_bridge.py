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
        for _, future in self.pending.values():
            if not future.done():
                future.set_result({"error": "Disconnected. Check Places before retrying."})

    def receive(self, ws, frame):
        pair = self.pending.get(frame.get("ref"))
        if pair and pair[0] is ws and not pair[1].done() and isinstance(frame.get("result"), dict):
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
            times = [dict(title=i["title"], time=datetime.fromtimestamp(i["next_ms"]/1000, IST).strftime("%H:%M"),
                          repeat="daily" if i["period"] == 1 else "weekly") for i in items]
            text = ("System update from Menaka: phone_reminder now supports urgent=true and repeat=daily or weekly. "
                    "The schedule changed AFTER the earlier conversation. Recheck it now with phone_reminder(action='list'). "
                    "Use the current repeat field, not the prior chat, to confirm the new schedule to Shruti. "
                    "Correct any earlier one-time status in a single short sentence with repeat and both times in IST. "
                    "Read only. No writes or external sends. Current gateway schedule data: "
                    + json.dumps(times, ensure_ascii=False))
            await a.handle_message(MessageEvent(text=text, message_type=MessageType.TEXT,
                source=a._source("owner"), user_name="System", internal=True, allow_gateway_control=False,
                channel_prompt=a._channel_prompt("owner")))
            return {"status":"submitted"}
        if args.get("tool") == "heartbeat":
            return self.adapter.heartbeat_schedule.context(args["situation"])
        phones = [ws for ws, c in self.adapter._clients.items()
                  if c.get("places") and c.get("foreground") and c.get("web") is None and not ws.closed]
        if len(phones) != 1:
            return {"error": "Open the updated Menaka chat on one phone and retry."}
        ws = phones[0]
        ref = uuid.uuid4().hex
        future = asyncio.get_running_loop().create_future()
        self.pending[ref] = ws, future
        try:
            await self.adapter._push({"type": "place_request", "ref": ref, "args": args}, ws)
            return await asyncio.wait_for(future, 6 if args["action"] == "list" else 45)
        except asyncio.TimeoutError:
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
