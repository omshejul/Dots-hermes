"""Relay Menaka tool calls to one paired Android client. Never persist locations."""
import asyncio
import json
import os
from pathlib import Path
import uuid
import time


class PlaceBridge:
    def __init__(self, adapter):
        self.adapter = adapter
        self.pending = {}
        self.draft_turn = None

    def owner_turn(self, ws, event_id):
        client = self.adapter._clients.get(ws, {})
        self.draft_turn = None
        if event_id and client.get("web") is None and client.get("drafts") and client.get("foreground"):
            self.draft_turn = (ws, event_id, time.monotonic() + 180)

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
        if self.draft_turn and self.draft_turn[0] is ws:
            self.draft_turn = None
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
        draft = args.get("tool") == "prepare_message"
        if draft:
            # Only the phone that initiated this private turn can see a draft.
            # Consume before awaiting I/O. No replay on timeout, decline, or reconnect.
            if not self.draft_turn:
                return {"error": "A fresh request in the updated Android chat is required. Do not retry."}
            ws, turn, until = self.draft_turn
            client = self.adapter._clients.get(ws, {})
            if (self.adapter._turns.get("owner") != turn or time.monotonic() >= until or ws.closed
                    or client.get("web") is not None or not client.get("drafts") or not client.get("foreground")):
                return {"error": "No active private phone request. Do not retry."}
            self.draft_turn = None
            delivery = args.get("delivery", "draft")
            if delivery != "draft" and not client.get("one_time"):
                return {"error": "Update Menaka to approve a one-time send. Nothing scheduled. Do not substitute a reminder."}
            args = {k: args.get(k, "") for k in ("channel", "recipient", "subject", "body", "place", "replace_id")}
            args["delivery"] = delivery
            args["turn"] = turn
        else:
            phones = [ws for ws, c in self.adapter._clients.items()
                      if c.get("web") is None and not ws.closed and
                      (c.get("device_info") if device else c.get("places") and c.get("foreground"))]
            if len(phones) != 1:
                return {"error": "Open the updated Menaka chat on one phone and retry."}
            ws = phones[0]
        ref = uuid.uuid4().hex
        future = asyncio.get_running_loop().create_future()
        kind = "draft" if draft else "device" if device else "place"
        self.pending[ref] = ws, future, kind + "_result"
        try:
            await self.adapter._push({"type": kind + "_request", "ref": ref, "args": args}, ws)
            if draft:
                result = await asyncio.wait_for(future, 93)
                if delivery in ("arrive", "leave") and result.get("status") == "scheduled":
                    return {"status": "scheduled", "instruction": "Approved once for this location event within 24 hours. Not sent yet."}
                if delivery == "now" and result.get("status") == "submitted":
                    return {"status": "submitted", "instruction": "Submitted once. Recipient delivery unknown."}
                if delivery == "draft" and result.get("status") == "opened":
                    return {"status": "opened", "instruction": "Draft opened. Only Shruti can send it in the app. Delivery unknown."}
                return {"status": "not_confirmed", "reason": result.get("error", result.get("status", "unknown")),
                        "instruction": "No send confirmed. Stop here. Do not retry or switch tools."}
            if device:
                return await asyncio.wait_for(future, 80 if "screen" in args["sections"] else 22)
            return await asyncio.wait_for(future, 6 if args["action"] == "list" else 45)
        except asyncio.TimeoutError:
            if draft:
                return {"error": "No confirmation before timeout. Check the destination or Reminders. Do not retry."}
            if device:
                return {"error": "Phone request expired. No current device data."}
            return {"status": "unconfirmed", "instruction": "Check Places on the phone. Do not claim success or repeat."}
        finally:
            self.pending.pop(ref, None)

    async def phone_proof(self, frame, ws):
        # Only relay authenticated phone requests and their bound server responses.
        result = {"status": "unknown"}
        try:
            args = {k: frame[k] for k in ("action", "digest", "payload", "proof") if k in frame}
            data = json.dumps(["phone_proof", args]).encode()
            if len(data) > 60000:
                raise ValueError
            reader, writer = await asyncio.open_unix_connection(str(Path.home() / ".hermes/menaka-reader.sock"))
            try:
                writer.write(data + b"\n")
                await writer.drain()
                code, size = json.loads(await asyncio.wait_for(reader.readline(), 51))
                if code == 0 and 0 < size <= 32768:
                    value = (await asyncio.wait_for(reader.readexactly(size), 2)).decode()
                    answer = json.loads(value)
                    result = {key: answer[key] for key in ("status", "answer", "proof") if key in answer}
            finally:
                writer.close()
        except (OSError, ValueError, TypeError, asyncio.IncompleteReadError):
            pass
        await self.adapter._push(dict(type="mobile_result", ref=frame.get("ref"), **result), ws)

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
