"""Fictional instructions through the private operator socket and real Hermes session handlers."""
import asyncio
import json
import os
from pathlib import Path
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from gateway.config import Platform, PlatformConfig
from PIL import Image

from . import instagram_bridge as ig, test_work_gateway
from .place_bridge import AgentRelay


class Relay(IsolatedAsyncioTestCase):
    _gateway = test_work_gateway.WorkGateway._gateway

    async def asyncSetUp(self):
        self.app, r, _ = self._gateway()
        self.home = r.home
        self.profile = self.home / ".hermes"
        self.profile.mkdir(mode=0o700)
        self.enterContext(patch.object(ig, "HOME", self.profile))
        self.enterContext(patch.object(ig, "report"))
        self.enterContext(patch("gateway.delivery_ledger.ledger_enabled", return_value=False))
        Platform._add_pseudo_member("instagram")
        self.instagram = ig.InstagramAdapter(PlatformConfig())
        self.instagram._running = True
        self.client = Mock()
        self.people = {"10": ("11", "12"), "20": ("21", "22")}
        self.client.list_threads.return_value = {"threads": [
            dict(thread_fbid=k, is_group=False, users=[dict(ig_id=i, fbid=f)])
            for k, (i, f) in self.people.items()]}
        def lookup(thread):
            pk, sender = self.people[thread]
            return dict(is_group=False, users=[dict(pk=pk, interop_messaging_user_fbid=sender)])
        self.client.thread_raw.side_effect = lookup
        self.client.send_text.side_effect = lambda chat, text, parent: dict(message_id="sent-" + chat)
        self.client.send_photo.return_value = {"message_id":"photo"}
        db = ig.open_db(self.profile)
        self.addCleanup(db.close)
        self.channel = ig.Channel(self.client, db, self.instagram.hermes_reply, "11", "22")
        self.enterContext(patch.object(ig, "live_channel", self.channel))
        self.steer = AsyncMock(return_value=False)
        self.tasks = [asyncio.create_task(self.channel.worker(q, ConnectionError, self.steer))
                      for q in self.channel.queues.values()]
        await self.app.places.start(self.profile)
        self.inbox = self.app.places.agents

    async def asyncTearDown(self):
        self.app.places.close()
        for task in self.tasks:
            task.cancel()
        await asyncio.gather(*self.tasks, *self.inbox.workers.values(), return_exceptions=True)

    async def cli(self, **data):
        top = Path(__file__).resolve().parents[1]
        cli = (top / "release" if top.name == "server" else top / "server/release") / "tell.py"
        proc = await asyncio.create_subprocess_exec("/usr/bin/python3", "-I", "-B", cli,
            stdin=-1, stdout=-1, env={**os.environ, "HOME": str(self.home)})
        out, _ = await proc.communicate(json.dumps(data).encode())
        return json.loads(out)

    async def drain(self):
        await asyncio.wait_for(asyncio.gather(*self.inbox.workers.values()), 10)

    async def test_all_destinations_use_their_own_session_and_reply_once(self):
        received = {}
        async def app_model(event):
            received["app"] = event
            return "Ready in the app."
        async def dm_model(event):
            received[event.source.chat_id] = event
            body = json.loads(event.text)
            if event.source.chat_id == "friend":
                Image.new("RGB", (12,12), "orange").save(body["image_output"])
                return '{"files":["reply.png"]}'
            return '{"text":"Ready in the DM."}'
        self.instagram.set_message_handler(dm_model)
        self.app.set_message_handler(app_model)
        data = dict(target="all", text="You can now finish the fictional garden card.")
        self.assertEqual((self.profile / "menaka-agents.sock").stat().st_mode & 0o777, 0o600)
        ack = await self.cli(**data)
        self.assertEqual(ack["results"], dict.fromkeys(AgentRelay.TARGETS, "queued"))
        await self.drain()
        check = dict(target="all", id=ack["id"])
        result = await self.cli(**check)
        self.assertEqual(result["results"], dict.fromkeys(AgentRelay.TARGETS, "sent"))
        self.assertEqual(await self.cli(**check, text=data["text"]), result)
        self.assertEqual((await self.cli(**check, text="Changed"))["results"],
                         dict.fromkeys(AgentRelay.TARGETS, "conflict"))
        self.assertEqual(set(received), {"app","owner","friend"})
        for role, event in received.items():
            self.assertTrue(event.internal)
            self.assertFalse(event.allow_gateway_control)
            if role != "app":
                self.assertEqual(event.source.chat_id, role)
                instruction = json.loads(event.text)
                self.assertEqual((instruction["author"], instruction["instruction"]), ("Om", data["text"]))
                self.assertNotIn("sender_text", instruction)
            else:
                self.assertIn("From Om via T3", event.text)
        app_messages = self.app.reminders.hist.page("owner",None,10)[0]
        self.assertEqual([m["text"] for m in app_messages], ["Ready in the app."])
        self.client.send_text.assert_called_once_with("10","Ready in the DM.",None)
        self.client.send_photo.assert_called_once()
        self.assertEqual(self.client.send_photo.call_args.args[0::2], ("20",None))
        self.client.mark_seen.assert_not_called()
        self.assertEqual(sorted(self.channel.db.execute("SELECT role,direction FROM messages")),
                         [("friend","out"),("owner","out")])
        self.assertFalse(self.app.reminders.db.execute("SELECT 1 FROM agent_relays WHERE instruction IS NOT NULL").fetchall())

    async def test_owner_instructions_cannot_take_private_authority_or_switch_destination(self):
        actions = []
        async def model(event):
            data = json.loads(event.text)
            for tool, extra in (("private_notes",dict(action="find")), ("search_conversations",dict(channel="app")),
                                ("instagram_continue_in_app",dict(t3_kind="inbox",brief="Mailbox",message_id=data["message_id"]))):
                actions.append(await self.app.places.call(dict(tool=tool, owner_turn=data["owner_turn"], **extra)))
            return '{"text":"An ordinary answer."}'
        self.instagram.set_message_handler(model)
        ack = await self.cli(target="instagram-shruti", text="Look at the last thing here.")
        await self.drain()
        self.assertEqual(actions, [{"status":"owner_required"}]*3)
        self.assertEqual(self.inbox.request(dict(target="instagram-om", id=ack["id"])), "unknown")
        self.client.send_text.assert_called_once_with("10","An ordinary answer.",None)
        self.assertFalse(self.app.reminders.hist.seq)

    async def test_ambiguous_or_changed_dm_is_never_used(self):
        model = AsyncMock(return_value='{"text":"Done."}')
        self.instagram.set_message_handler(model)
        threads = self.client.list_threads.return_value["threads"]
        threads.append(dict(threads[1],thread_fbid="other"))
        self.assertEqual(await self.channel.relay_from_t3("friend","a"*32,"Run"), "unavailable")
        model.assert_not_awaited()
        threads.pop()
        self.client.thread_raw.side_effect = [
            dict(is_group=False, users=[dict(pk="21",interop_messaging_user_fbid="22")]),
            dict(is_group=True, users=[dict(pk="21",interop_messaging_user_fbid="22")])]
        self.assertEqual(await self.channel.relay_from_t3("friend","b"*32,"Run"), "unavailable")
        model.assert_awaited_once()
        self.client.send_text.assert_not_called()

    async def test_delegated_job_finishes_in_same_dm_without_a_synthetic_reply_parent(self):
        from . import delegation
        jobs = []
        async def model(event):
            data = json.loads(event.text)
            jobs.append(await self.app.places.call(dict(tool="instagram_continue_in_app",
                message_id=data["message_id"], owner_turn=data["owner_turn"],
                t3_kind="creative", brief="Draw the requested kite.")))
            return "{}"
        self.instagram.set_message_handler(model)
        with patch.object(delegation, "start_dm", return_value=("worker","run")) as start, \
                patch.object(delegation, "inspect", return_value=("ready","Kite ready")), \
                patch.object(delegation, "_settle") as settle:
            ack = await self.cli(target="instagram-om", text="You can finish the kite now.")
            check = dict(target="instagram-om",id=ack["id"])
            await self.drain()
            self.assertEqual(jobs, [{"status":"continued"}])
            self.assertEqual(self.inbox.request(check), "delegated")
            output = start.call_args.args[-1] / "output"
            Image.new("RGB", (32,32), "yellow").save(output / "kite.png")
            with self.channel.db:
                self.channel.db.execute("UPDATE dm_jobs SET due=0")
            await self.channel.followup_once()
            await self.channel.followup_once()
            self.assertEqual((await self.cli(**check))["results"], {"instagram-om":"sent"})
            self.client.send_text.assert_called_once_with("20","Kite ready",None)
            self.client.send_photo.assert_called_once()
            self.assertEqual(self.client.send_photo.call_args.args[0::2], ("20",None))
            settle.assert_called_once()

    async def test_real_dm_and_instruction_stay_separate_and_a_timeout_is_not_replayed(self):
        reading, resume = asyncio.Event(), asyncio.Event()
        received = []
        async def model(event):
            received.append(json.loads(event.text)["source"])
            if len(received) == 1:
                reading.set()
                await resume.wait()
                return '{"text":"First"}'
            return '{"text":"Second"}'
        self.instagram.set_message_handler(model)
        self.client.send_text.side_effect = [dict(message_id="first"), TimeoutError]
        await self.channel.queues["friend"].put(("20", dict(role="friend",id="actual",kind="text",text="Hi")))
        await asyncio.wait_for(reading.wait(), 5)
        data = dict(target="instagram-om",id="7"*32,text="Continue")
        self.assertEqual(self.inbox.request(data), "queued")
        await asyncio.sleep(0)
        resume.set()
        await self.drain()
        self.assertEqual(self.inbox.request(data), "unconfirmed")
        self.assertEqual(received, ["instagram", "t3"])
        self.steer.assert_not_called()
        self.client.mark_seen.assert_called_once_with("20","actual")
        self.assertEqual([c.args for c in self.client.send_text.call_args_list],
                         [("20","First","actual"), ("20","Second",None)])

    async def test_reconnect_resumes_only_unstarted_tasks(self):
        busy = AsyncMock(return_value="busy")
        key = dict(id="d"*32, target="app")
        self.assertEqual(self.inbox.request(key), "unknown")
        for bad in (dict(key,target="all"), dict(key,id=""),dict(key,extra=1),dict(key,text=" ")):
            self.assertEqual(self.inbox.request(bad), "invalid")
        with patch.object(self.app, "relay_from_t3", busy):
            self.assertEqual(self.inbox.request(dict(key,text="Try later")), "queued")
            await asyncio.sleep(0)
            busy.assert_awaited_once()
            self.assertEqual(self.inbox.request(key), "queued")
            self.inbox.close()
            await asyncio.gather(*self.inbox.workers.values(),return_exceptions=True)
        self.app.reminders.db.execute("INSERT INTO agent_relays VALUES(?,?,?,?,'running')",
                                      ("app","c"*32,"digest","In flight"))
        with patch.object(self.app, "relay_from_t3", AsyncMock(return_value="sent")) as deliver:
            self.inbox = self.app.places.agents = AgentRelay(self.app)
            await self.inbox.start(self.profile)
            await self.drain()
            deliver.assert_awaited_once_with(key["id"],"Try later")
            self.assertEqual(self.inbox.request(key),"sent")
            self.assertEqual(self.inbox.request(dict(key,id="c"*32)),"unconfirmed")
