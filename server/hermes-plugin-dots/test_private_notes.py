"""Private memory operations with a real history and fictional owner turns."""
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase

from . import morning, topic_memory
from .adapter import _History, DotsAdapter, ticket_context
from .place_bridge import PlaceBridge


class PrivateNotes(IsolatedAsyncioTestCase):
    def setUp(self):
        self.home = Path(self.enterContext(TemporaryDirectory()))
        self.history = _History(self.home / "history.db")
        self.addCleanup(self.history._db.close)
        self.turn = "b" * 32
        self.event = self.history.add(dict(type="message", chat="owner", role="user",
                                           id=self.turn, text="Plan a fictional exhibition"))
        self.r = SimpleNamespace(home=self.home, db=self.history._db)
        morning.Morning(self.r)
        self.a = SimpleNamespace(_history=self.history, _turns={"owner": self.turn},
                                 _rooms={}, reminders=self.r)
        self.bridge = PlaceBridge(self.a)
        self.path = "plans/exhibition.md"

    async def call(self, action, **kw):
        return await self.bridge.call(dict(tool="private_notes", owner_turn=self.turn, action=action, **kw))

    async def test_update_and_read_after_restart(self):
        self.assertIn("private_notes", ticket_context(self.a, self.event))
        await DotsAdapter.tool_started(self.a, "1", "mcp__menaka_personal__private_notes", {"query":"private"})
        self.assertEqual(self.history.seq, self.event["seq"])
        self.assertEqual(await self.call("save", path=self.path, lines=["Open in March"]), {"status":"saved"})
        read = await self.call("read", path=self.path)
        self.assertEqual(read["lines"], ["Open in March"])
        self.assertEqual((await self.call("find", query="MARCH"))["paths"], [self.path])
        self.assertEqual(await self.call("save", path=self.path, revision=read["revision"],
                                         lines=["Open in April"]), {"status":"saved"})
        self.bridge = PlaceBridge(self.a)
        for rev in ("", read["revision"]):
            self.assertEqual(await self.call("save", path=self.path, revision=rev,
                                             lines=["Stale"]), {"status":"conflict"})
        self.assertEqual((await self.call("read", path=self.path))["lines"], ["Open in April"])
        self.assertFalse((await self.call("find", query="march"))["paths"])

    async def test_forget_removes_topic_and_excludes_prior_turns(self):
        marker = self.home / "memories/.forget-epoch"
        await self.call("save", path=self.path, lines=["Open in April"])
        note = await self.call("read", path=self.path)
        with topic_memory.locked(self.home):
            topic_memory.rotate_epoch(self.home)
        before = marker.read_bytes()
        self.assertEqual(await self.call("forget", path=self.path, lines=[], revision="old"),
                         {"status":"conflict"})
        self.assertEqual(marker.read_bytes(), before)
        self.assertEqual(await self.call("forget", path=self.path, lines=[], revision=note["revision"]),
                         {"status":"forgotten"})
        self.assertNotEqual(marker.read_bytes(), before)
        self.assertEqual(morning._cursor(self.r.db)[1], self.event["seq"])
        self.assertFalse((self.home / "memories/topics").exists())
        self.assertEqual(await self.call("read", path=self.path), {"status":"missing"})

    async def test_partial_forget_core_and_unfiled(self):
        self.assertEqual(await self.call("forget", lines=[]), {"status":"excluded"})
        s = await self.call("read", path="PROFILE.md")
        self.assertEqual(await self.call("save", path="PROFILE.md", lines=["Indigo", "Museums"],
                                         revision=s["revision"]), {"status":"saved"})
        s = await self.call("read", path="PROFILE.md")
        self.assertEqual(await self.call("forget", path="PROFILE.md", lines=["New claim"],
                                         revision=s["revision"]), {"status":"invalid"})
        self.assertEqual(await self.call("forget", path="PROFILE.md", lines=["Museums"],
                                         revision=s["revision"]), {"status":"forgotten"})
        self.assertEqual(morning.notes(self.home)["PROFILE.md"], ["Museums"])

    async def test_no_access_from_stale_or_shared_context(self):
        self.a._rooms["owner"] = object()
        self.assertEqual(await self.call("find"), {"status":"stale"})
        self.a._rooms.clear()
        for path in ("../outside.md", "INDEX.md", "MEMORY.md", "secrets.txt"):
            self.assertEqual(await self.call("save", path=path, lines=["x"]), {"status":"invalid"})
        self.history.add(dict(type="message", chat="owner", role="user", id="new"))
        self.assertEqual(await self.call("save", path=self.path, lines=["x"]), {"status":"stale"})
        self.assertEqual(await self.call("read", path="PROFILE.md"), {"status":"stale"})
        self.assertFalse((self.home / "memories/topics").exists())
