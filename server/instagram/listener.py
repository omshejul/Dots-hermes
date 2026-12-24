"""Private DM transport for cprite/open-instagram-api at af94ead1b7ce2f23722cdb8f257d637a6f4936ac."""

import asyncio
import hashlib
import os
from pathlib import Path
import shutil
import sys
import time

import requests

from igdm.client import COOKIES, DOC_IDS, IGDirect, SessionExpired
from igdm.dm import DMMixin
from igdm.realtime import Realtime


def prepare_session():
    # The client rotates cookies in place. Keep rotations until the operator
    # installs a different login in the read-only systemd credential.
    source = Path(os.environ["CREDENTIALS_DIRECTORY"]) / "cookies.json"
    digest = hashlib.sha256(source.read_bytes()).hexdigest()
    marker = COOKIES.with_suffix(".sha256")
    if not COOKIES.exists() or not marker.exists() or marker.read_text() != digest:
        shutil.copyfile(source, COOKIES)
        marker.write_text(digest)
    if not DOC_IDS.exists():
        shutil.copyfile(Path(__file__).with_name("doc_ids.json"), DOC_IDS)


class InstagramClient(DMMixin, IGDirect):
    pass


def incoming(event):
    if event["type"] == "message":
        message = event["message"]
        if message.get("is_from_me"):
            return None
        share = message.get("share") or {}
        url = share.get("url") or ""
        text = message.get("text") or ""
        if not (url or text or message.get("kind") == "reel"):
            return None
        payload = {
            "id": str(message.get("id") or ""),
            "kind": message["kind"],
            "text": text,
            "url": url,
            "caption": share.get("caption") or "",
            "reply_to": str(message.get("replied_to_message_id") or ""),
            "reaction": "",
        }
        sender = message.get("sender_fbid")
        thread = message.get("thread_fbid")
    elif "Reaction" in event.get("delta_type", ""):
        delta = event["raw"]
        reaction = delta.get("reaction") or delta
        if not isinstance(reaction, dict) or reaction.get("reaction_status") == "deleted":
            return None
        sender = reaction.get("sender_fbid") or reaction.get("actor_fbid")
        thread = delta.get("thread_fbid") or reaction.get("thread_fbid")
        target = str(delta.get("message_id") or reaction.get("message_id") or "")
        emoji = reaction.get("emoji")
        if not target or not emoji:
            return None
        stamp = reaction.get("timestamp_ms") or delta.get("timestamp_ms") or ""
        key = f"{sender}:{target}:{emoji}:{stamp}"
        payload = {
            "id": "reaction-" + hashlib.sha256(key.encode()).hexdigest(),
            "kind": "reaction", "text": "", "url": "", "caption": "",
            "reply_to": target, "reaction": emoji,
        }
    else:
        return None
    if sender and thread and payload["id"]:
        return str(sender), str(thread), payload


class Channel:
    def __init__(self, client):
        self.client = client
        self.token = os.environ["IG_BRIDGE_TOKEN"]
        self.owner_pk = os.getenv("IG_OWNER_PK", "")
        self.owner = os.getenv("IG_OWNER_ID", "")
        self.friend = os.getenv("IG_FRIEND_ID", "")
        ids = [key for key in (self.owner, self.friend, self.owner_pk) if key]
        if (not self.token or not ids or not all(key.isdecimal() for key in ids)
                or self.owner and self.owner == self.friend):
            raise ValueError("Invalid Instagram channel configuration")
        self.queues = {"owner": asyncio.Queue(64), "friend": asyncio.Queue(64)}
        self.seen = {}

    def identify(self, sender, thread):
        # A trusted sender can also post in groups. Only a private thread
        # with that exact peer may ever receive a reply or owner context.
        raw = self.client.thread_raw(thread)
        users = raw.get("users") or []
        if raw.get("is_group") is not False or len(users) != 1:
            return None
        peer = users[0]
        if str(peer.get("interop_messaging_user_fbid")) != sender:
            return None
        if sender == self.friend:
            return "friend"
        if self.owner and self.owner != sender:
            return None
        if self.owner_pk and str(peer.get("pk") or peer.get("id")) != self.owner_pk:
            return None
        if self.owner or self.owner_pk:
            self.owner = sender
            return "owner"

    def post(self, path, payload):
        with requests.Session() as http:
            http.trust_env = False
            response = http.post(
                "http://127.0.0.1:8797/" + path, json=payload, allow_redirects=False,
                headers={"Authorization": "Bearer " + self.token}, timeout=(3, 210),
            )
            if not 200 <= response.status_code < 300:
                raise RuntimeError(f"Bridge returned {response.status_code}")
            if path == "event":
                return response.json()

    def respond(self, thread, payload):
        result = self.post("event", payload)
        text = (result.get("text") or "").strip()
        emoji = result.get("reaction")
        target = payload["reply_to"] if payload["kind"] == "reaction" else payload["id"]
        ack = {"role": payload["role"], "id": payload["id"],
               "message_id": "", "text": "", "reaction": ""}
        if text:
            sent = self.client.send_text(thread, text, target)
            ack.update(message_id=str(sent["message_id"]), text=text)
        if emoji and payload["kind"] != "reaction":
            try:
                self.client.react(thread, target, emoji)
                ack["reaction"] = emoji
            except SessionExpired:
                if text:
                    self.post("ack", ack)
                raise
            except Exception as exc:
                print("Instagram reaction failed", type(exc).__name__)
        if text or ack["reaction"]:
            self.post("ack", ack)
        print("Instagram turn completed", payload["role"], payload["kind"])

    async def worker(self, queue):
        pending = None
        while True:
            thread, payload, received = pending or await queue.get()
            pending = None
            if payload["url"] and not payload["text"]:
                # Instagram often delivers a share and its note separately.
                remaining = max(0, received + 4 - time.monotonic())
                try:
                    pending = await asyncio.wait_for(queue.get(), remaining)
                except TimeoutError:
                    pass
                if pending:
                    other_thread, note, when = pending
                    if (other_thread == thread and when <= received + 4
                            and note["kind"] == "text" and note["reply_to"] in ("", payload["id"])):
                        payload["text"] = note["text"]
                        pending = None
            try:
                await asyncio.to_thread(self.respond, thread, payload)
            except SessionExpired:
                raise
            except Exception as exc:
                # A failed write may already have reached Instagram. Never replay it.
                print("Instagram turn failed", type(exc).__name__)

    async def receive(self):
        async for event in Realtime(self.client).events():
            if event["type"] == "connected":
                print("Instagram stream connected")
            elif event["type"] == "disconnected":
                if event["error"].startswith("SessionExpired:"):
                    raise SessionExpired()
                print("Instagram stream disconnected, reconnecting")
            else:
                try:
                    item = incoming(event)
                    if not item:
                        continue
                    sender, thread, payload = item
                    if sender not in (self.owner, self.friend) and (self.owner or not self.owner_pk):
                        continue
                    key = (sender, payload["id"])
                    if key in self.seen:
                        continue
                    received = time.monotonic()
                    role = await asyncio.to_thread(self.identify, sender, thread)
                    if role:
                        payload["role"] = role
                        self.queues[role].put_nowait((thread, payload, received))
                        self.seen[key] = None
                        if len(self.seen) > 4096:
                            del self.seen[next(iter(self.seen))]
                except SessionExpired:
                    raise
                except Exception as exc:
                    print("Instagram event skipped", type(exc).__name__)

    async def run(self):
        await asyncio.gather(self.receive(), *(self.worker(q) for q in self.queues.values()))


if __name__ == "__main__":
    try:
        prepare_session()
        asyncio.run(Channel(InstagramClient()).run())
    except SessionExpired:
        print("Instagram login expired, replace the session credential and restart")
        sys.exit(os.EX_NOPERM)
    except Exception as error:
        # API errors can include private payloads.
        sys.exit(f"Instagram stream stopped ({type(error).__name__})")
