"""Exercise the socket protocol with real SQLite history and independent synthetic clients."""
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock

from .adapter import DotsAdapter, _History


class Reactions(IsolatedAsyncioTestCase):
    def setUp(self):
        root = TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.path = Path(root.name) / "events.db"
        self.phone, self.web, self.legacy = object(), object(), object()
        self.a = a = SimpleNamespace(
            _history=_History(self.path), _clients={self.phone: {}, self.web: {"reactions": True},
                                                   self.legacy: {"web": "old"}},
            _push=AsyncMock(), _reaction_handler=AsyncMock(),
            _agent_name="fixture", _agent_id="fixture", _public_activities=lambda: ({}, {}),
            _dots_payload=lambda: [],
        )
        a._on_user_reaction = lambda *args: DotsAdapter._on_user_reaction(a, *args)
        a._agent_reaction = lambda *args: DotsAdapter._agent_reaction(a, *args)
        self.addCleanup(lambda: self.a._history._db.close())
        a._history.add(dict(type="message", role="agent", id="a", chat="other", text="partial"))
        a._history.add(dict(type="message", role="user", id="b", chat="owner", read=True))
        a._history.add(dict(type="tool", id="t", chat="owner"))

    async def send(self, client, emoji, **kwargs):
        frame = dict(type="reaction", message_id="a", chat="other", emoji=emoji, client_id=client)
        self.a._push.reset_mock()
        await DotsAdapter._on_frame(self.a, {**frame, **kwargs}, self.phone)
        ack, peer = self.a._push.await_args_list[0].args
        self.assertIs(peer, self.phone)
        self.assertEqual(ack["type"], "reaction_ack")
        self.assertEqual(ack["client_id"], client)
        return ack

    async def test_restart_stale_retry_and_removal(self):
        a = self.a
        ack = await self.send("one", "👍")
        self.assertTrue(ack["ok"])
        self.assertEqual(ack["reactions"], {"user": "👍"})
        self.assertEqual(a._push.await_count, 2)
        a._push.assert_awaited_with(dict(type="reaction", message_id="a", chat="other", actor="user",
                                        emoji="👍", reactions={"user": "👍"}), self.web)
        self.assertEqual(a._reaction_handler.await_args.args[0]["channel_id"], "other")
        await self.send("two", "👍")
        a._reaction_handler.assert_awaited_once()
        await self.send("three", "❤️")
        rev = a._history.revision
        a._history._db.close()
        a._history = _History(self.path)
        for op in ("one", "two"):
            self.assertEqual((await self.send(op, "👍"))["reactions"], {"user": "❤️"})
            self.assertEqual(a._push.await_count, 1)
        self.assertEqual(a._history.revision, rev)
        await self.send("four", None)
        await self.send("four", None)
        self.assertEqual(a._reaction_handler.await_count, 3)
        self.assertEqual(a._reaction_handler.await_args.args[0]["event_name"], "reaction:removed")
        self.assertEqual(a._history.changes(rev, 3)[0]["reactions"], {})
        self.assertEqual(a._history.seq, 3)
        self.assertEqual(a._history.page("other", None, 10)[0][0]["reactions"], {})
        a._history.delete_chat("other")
        self.assertEqual(a._history._db.execute("SELECT COUNT(*) FROM reaction_receipts").fetchone()[0], 0)
        self.assertFalse((await self.send("one", "👍"))["ok"])
        self.assertIsNone(a._history.get("a"))

    async def test_snapshots_include_both_senders_and_preserve_other_edits(self):
        a = self.a
        a._reaction_handler = None
        await self.send("one", "🥳")
        a._history.update("a", text="final")
        await DotsAdapter._add_reaction(a, "speaker~other", "a", "👀")
        both = {"user": "🥳", "agent": "👀"}
        self.assertEqual(a._history.get("a")["reactions"], both)
        self.assertEqual(a._push.await_args.args[0]["actor"], "agent")
        self.assertEqual(a._push.await_args.args[0]["chat"], "other")
        await DotsAdapter._on_frame(a, dict(type="hello", last_seq=3, revision=0, reactions=True), self.phone)
        welcome = a._push.await_args.args[0]
        self.assertTrue(welcome["reactions"])
        self.assertTrue(a._clients[self.phone]["reactions"])
        self.assertEqual(welcome["history"], [])
        self.assertEqual(welcome["patches"][0]["reactions"], both)
        self.assertEqual(welcome["patches"][0]["text"], "final")
        await DotsAdapter._remove_reaction(a, "owner", "a")
        self.assertEqual(a._history.get("a")["reactions"], both)
        await DotsAdapter._remove_reaction(a, "other", "a")
        self.assertEqual(a._history.get("a")["reactions"], {"user": "🥳"})
        await DotsAdapter._add_reaction(a, "owner", "b", "👍")
        self.assertTrue(a._history.get("b")["read"])
        self.assertEqual(a._history.since(1)[0][0]["reactions"], {"agent": "👍"})

    async def test_legacy_id_only_and_invalid_target(self):
        a = self.a
        for kwargs in (dict(chat="owner"), dict(message_id="missing"), dict(message_id="t", chat="owner")):
            self.assertFalse((await self.send("bad", "👍", **kwargs))["ok"])
        for value in (42, {}, ["👍"], "x" * 65):
            self.assertFalse((await self.send("bad", value))["ok"])
        a._reaction_handler.assert_not_awaited()
        self.assertEqual(a._history.revision, 0)
        for _ in range(2):
            await DotsAdapter._on_frame(a, dict(type="reaction", message_id="a", emoji="👍"), self.legacy)
        a._reaction_handler.assert_awaited_once()
        self.assertEqual(a._history.get("a")["reactions"], {"user": "👍"})
        self.assertEqual(a._reaction_handler.await_args.args[0]["channel_id"], "other")
        self.assertNotIn("reactions", a._history.get("b"))
