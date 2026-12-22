import asyncio
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock

from .adapter import DotsAdapter, _History
from .place_bridge import PlaceBridge


class Phone:
    closed = False


class SecretPromptTest(IsolatedAsyncioTestCase):
    def setUp(self):
        home = Path(self.enterContext(TemporaryDirectory()))
        h = _History(home / "events.db")
        self.addCleanup(h._db.close)
        self.phone, self.once = Phone(), Phone()
        self.client = dict(web=None, native=True, foreground=True, drafts=True, secret_input=True)
        self.adapter = a = SimpleNamespace(_agent_name="Menaka", _agent_id="agent", _history=h, _rooms={},
            _clients={self.phone:self.client, self.once:dict(self.client)}, _push=AsyncMock(),
            _turns={"owner":"turn"})
        self.bridge = a.places = PlaceBridge(a)
        h.add(dict(id="turn", type="message", role="user", chat="owner", text="Store a key"))
        self.bridge.owner_turn(self.phone, "turn")
        self.args = dict(tool="request_secret", owner_turn="turn", name="ACME_API_KEY")
        self.broker = self.bridge._phone_result = AsyncMock(return_value=dict(status="saved", proof="receipt", answer="{}"))

    async def start(self):
        self.pending = asyncio.create_task(self.bridge.call(self.args))
        await asyncio.sleep(0)
        prompt, ws = self.adapter._push.await_args.args
        self.assertIs(self.phone, ws)
        self.assertEqual(set(prompt), {"type", "ref", "name", "turn"})
        self.assertEqual(prompt["type"], "secret_request")
        self.prompt = prompt["ref"]
        self.data = dict(name="ACME_API_KEY", request=self.prompt, action="save", value="private-test-value")
        self.frame = dict(type="secret", ref="a"*36, payload=json.dumps(self.data), proof="fixture")

    async def test_prompt_bound_to_foreground_owner_and_no_free_text(self):
        for change in (dict(owner_turn="other"), dict(value="bad"), dict(name="PATH"), dict(name="API key")):
            result = await self.bridge.call({**self.args, **change})
            self.assertIn(result["status"], ("invalid", "unavailable"))
        for field, bad in (("web","browser"), ("native",False), ("secret_input",False), ("foreground",False)):
            self.client[field] = bad
            self.assertEqual(await self.bridge.call(self.args), dict(status="unavailable"))
            self.client[field] = None if field == "web" else True
        self.adapter._rooms["owner"] = True
        self.assertEqual(await self.bridge.call(self.args), dict(status="unavailable"))
        self.adapter._push.assert_not_called()

    async def test_receipt_only_never_replays_or_adds_events(self):
        await self.start()
        for change in (dict(name="OTHER_TOKEN"), dict(request="b"*32)):
            await DotsAdapter._on_frame(self.adapter, dict(self.frame, payload=json.dumps({**self.data, **change})), self.once)
        self.broker.assert_not_called()
        await DotsAdapter._on_frame(self.adapter, self.frame, self.once)
        self.assertEqual(await self.pending, {"status":"saved"})
        await DotsAdapter._on_frame(self.adapter, self.frame, self.once)
        self.broker.assert_awaited_once()
        self.assertEqual(self.adapter._history.seq, 1)
        self.assertNotIn("private-test-value", str(self.adapter._push.await_args_list))
        self.assertEqual(await self.bridge.call(self.args), dict(status="unavailable"))

    async def test_older_socket_and_fake_approval_cannot_confirm(self):
        await self.start()
        self.adapter._clients[self.once]["web"] = "browser"
        await DotsAdapter._on_frame(self.adapter, self.frame, self.once)
        await DotsAdapter._on_frame(self.adapter, dict(type="secret_cancel", ref=self.prompt), self.once)
        await DotsAdapter._on_frame(self.adapter, dict(type="draft_result", ref=self.prompt,
            result={"status":"saved"}), self.phone)
        self.broker.assert_not_called()
        self.assertFalse(self.pending.done())
        await DotsAdapter._on_frame(self.adapter, dict(type="secret_cancel", ref=self.prompt), self.phone)
        self.assertEqual(await self.pending, {"status":"cancelled"})

    async def test_room_or_new_turn_invalidates_and_dropped_phone_does_not_retry(self):
        await self.start()
        self.adapter._turns["owner"] = "new"
        await DotsAdapter._on_frame(self.adapter, self.frame, self.once)
        self.broker.assert_not_called()
        self.bridge.disconnected(self.phone)
        self.assertEqual(await self.pending, {"status":"unconfirmed"})

    async def test_settings_cannot_satisfy_chat_or_send_secrets_as_phone_approvals(self):
        await self.start()
        await DotsAdapter._on_frame(self.adapter, dict(self.frame, payload=json.dumps(dict(self.data,request=""))), self.once)
        self.broker.assert_awaited_once()
        self.assertFalse(self.pending.done())
        await self.bridge.phone_proof(dict(action="secret", payload=self.frame["payload"]), self.once)
        self.broker.assert_awaited_once()
        self.bridge.secret_cancel(self.phone)
        await self.pending

    async def test_real_broker_round_trip_outside_chat_with_disposable_phone(self):
        import hashlib
        import hmac
        import sys
        import time
        import uuid
        from unittest.mock import patch
        # Use a disposable HOME, socket, identity and vault, including when run
        # by the installed suite, which moves the plugin into a temporary package.
        root = Path(self.enterContext(TemporaryDirectory()))
        broker = Path(__file__).resolve().parents[1] / "phone-only/dispatch.py"
        if not broker.is_file():
            broker = broker.parent.parent / "server/phone-only/dispatch.py"
        self.assertTrue(broker.is_file())
        private = root / ".local/state/wacli/.menaka"
        private.mkdir(parents=True, mode=0o700)
        key = "3"*64
        (private / "device.key").write_text(key)
        (root / ".hermes").mkdir()
        self.enterContext(patch("pathlib.Path.home", return_value=root))
        del self.bridge._phone_result
        marker = "disposable-%-value-☕"
        wire = []

        async def dispatch(reader, writer):
            try:
                kind, request = json.loads(await reader.readline())
                self.assertEqual(kind, "phone_proof")
                proc = await asyncio.create_subprocess_exec(sys.executable, "-I", str(broker),
                    stdin=-1, stdout=-1, stderr=-1, env=dict(HOME=str(root), PATH="/usr/bin:/bin"))
                response, error = await proc.communicate(json.dumps(request).encode())
                wire.append((proc.returncode, error, marker.encode() in response))
                writer.write(json.dumps([0,len(response)]).encode()+b"\n"+response)
                await writer.drain()
            finally:
                writer.close()

        async def submit(action, request="", version=""):
            data = dict(action=action, name="ACME_API_KEY", ts=int(time.time()*1000), request=request,
                        value=marker if action == "save" else "", target="", version=version, nonce=uuid.uuid4().hex)
            raw = json.dumps(data, ensure_ascii=False)
            def sign(text):
                return hmac.digest(key.encode(), text.encode(), hashlib.sha256).hex()
            frame = dict(type="secret", ref=str(uuid.uuid4()), payload=raw, proof=sign("vault:"+raw))
            await DotsAdapter._on_frame(self.adapter, frame, self.once)
            reply, target = self.adapter._push.await_args.args
            self.assertIs(target, self.once)
            self.assertEqual(reply["proof"], sign("vault-reply:"+raw+"\n"+reply["answer"]))
            return json.loads(reply["answer"])

        async with await asyncio.start_unix_server(dispatch, path=str(root / ".hermes/menaka-reader.sock")):
            await self.start()
            self.assertEqual((await submit("inspect", self.prompt))["version"], "")
            self.assertEqual(await submit("save", self.prompt), {"status": "saved"})
            self.assertEqual(await self.pending, {"status":"saved"})
            saved = await submit("inspect")
            self.assertTrue(saved["version"])
            self.assertEqual(await submit("delete", version=saved["version"]), {"status":"deleted"})
        self.assertEqual(wire, [(0,b"",False)]*4)
        self.assertEqual(self.adapter._history.seq, 1)
        self.assertNotIn(marker, str(self.adapter._push.await_args_list))
