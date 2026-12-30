"""Private memory operations with a real history and fictional owner turns."""
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

from . import morning, topic_memory
from .adapter import _History, DotsAdapter, ticket_context
from .place_bridge import PlaceBridge, instagram_turn


class MemoryFiles(IsolatedAsyncioTestCase):
    def setUp(self):
        home = Path(self.enterContext(TemporaryDirectory()))
        hist = _History(home / "history.db")
        self.addCleanup(hist._db.close)
        with topic_memory.locked(home):
            topic_memory.apply(home, {"plans/exhibition.md": ["April"]})
        self.ws, self.web = object(), object()
        self.a = SimpleNamespace(
            _clients={self.ws: dict(native=True, web=None, foreground=True),
                      self.web: dict(native=False, web="browser", foreground=True, hello=True)},
            _agent_name="Menaka", _agent_id="test", _rooms={}, _owner_room_admissions=0,
            _history=hist, _push=AsyncMock(), _public_activities=lambda: {},
            reminders=SimpleNamespace(home=home, hint=lambda: 0, followup_until=lambda: 0))
        self.frame = dict(type="memory_files", ref="17e4531f-6372-4da1-927e-f5b87f0b577d",
                          action="read", path="topics/plans/exhibition.md")

    async def request(self, ws=None, **changes):
        target = ws or self.ws
        self.a._push.reset_mock()
        await DotsAdapter._on_frame(self.a, {**self.frame, **changes}, target)
        self.a._push.assert_awaited_once()
        reply, recipient = self.a._push.await_args.args
        self.assertIs(recipient, target)
        self.assertEqual(reply.pop("type"), "memory_files")
        self.assertEqual(reply.pop("ref"), self.frame["ref"])
        return reply

    async def test_native_hello_then_private_listing_and_read_never_enter_history(self):
        self.assertFalse((await self.request())["ok"])
        await DotsAdapter._on_frame(self.a, dict(type="hello", foreground=True), self.ws)
        writes = self.a._history._db.total_changes
        self.assertEqual(await self.request(action="list", path="", offset=0),
                         dict(ok=True, entries=[dict(name="topics", kind="folder")]))
        self.assertEqual(await self.request(), dict(ok=True, text="April\n"))
        self.assertTrue(self.a._clients[self.ws]["foreground"])
        self.assertEqual(self.a._history._db.total_changes, writes)
        await DotsAdapter._on_frame(self.a, dict(type="presence", foreground=False), self.ws)
        self.assertFalse((await self.request())["ok"])

    async def test_browser_room_generic_and_changed_requests_cannot_read(self):
        unavailable = dict(ok=False, error="unavailable")
        self.a._clients[self.ws]["hello"] = True
        with patch.object(topic_memory, "browse", side_effect=AssertionError):
            self.assertEqual(await self.request(self.web), unavailable)
            for extra in (dict(chat="other"), dict(room=["other"]), dict(offset=0), dict(attachment="file")):
                self.assertEqual(await self.request(**extra), unavailable)
            self.a._rooms["owner"] = object()
            self.assertEqual(await self.request(), unavailable)
            self.a._rooms.clear()
            self.a._owner_room_admissions = 1
            self.assertEqual(await self.request(), unavailable)
            self.a._owner_room_admissions = 0
            self.a._agent_name = "Other"
            self.assertEqual(await self.request(), unavailable)
            self.a._push.reset_mock()
            await DotsAdapter._on_frame(self.a, {**self.frame, "ref": "bad"}, self.ws)
            self.a._push.assert_not_awaited()

    async def test_reset_during_read_suppresses_stale_text(self):
        self.a._clients[self.ws]["hello"] = True

        def reset(*args):
            self.a._history.reset_seq += 1
            return dict(ok=True, text="obsolete")

        with patch.object(topic_memory, "browse", side_effect=reset):
            self.assertEqual(await self.request(), dict(ok=False, error="unavailable"))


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

    async def test_edit_only_completed_private_agent_text(self):
        import sqlite3
        from contextlib import closing
        from hashlib import sha256
        self.a._push = AsyncMock()
        self.a.MAX_MESSAGE_LENGTH = 16000
        def add(mid, **kw):
            self.history.add(dict(dict(type="message", chat="owner", role="agent", final=True,
                                       id=mid, text="Try here."), **kw))
        add("ordinary")
        add("announcement")
        for mid, fields in (("other", dict(chat="other")), ("room", dict(room=["x"])),
                            ("stream", dict(final=False)), ("user", dict(role="user")),
                            ("alert", dict(reminder=True)), ("file", dict(kind="file"))):
            add(mid, **fields)
        add("current", role="user")
        self.a._turns["owner"] = "current"
        args = dict(tool="edit_my_message", owner_turn="current", message_id="ordinary")
        self.assertEqual((await self.bridge.call(args))["text"], "Try here.")
        args.update(original="here", replacement="[here](https://example.org)")
        for mid in ["other", "room", "stream", "user", "alert", "file", "current"]:
            self.assertEqual((await self.bridge.call(dict(args, message_id=mid)))["status"], "unavailable")
        self.assertEqual((await self.bridge.call(dict(args, owner_turn=self.turn)))["status"], "stale")
        self.a._push.assert_not_awaited()
        revision = self.history.revision
        seq = self.history.seq
        self.assertEqual((await self.bridge.call(args))["status"], "edited")
        text = "Try [here](https://example.org)."
        self.a._push.assert_awaited_once_with(dict(type="edit", id="ordinary", edited=True, final=True, text=text))
        self.assertEqual(self.history.seq, seq)
        self.assertTrue(self.history.changes(revision, seq)[0]["edited"])
        self.assertEqual((await self.bridge.call(dict(args, original="gone")))["status"], "conflict")
        db = self.history._db
        db.execute("INSERT INTO release_receipts VALUES ('one','old','announcement','facts')")
        with closing(sqlite3.connect(self.home / "state.db", isolation_level=None)) as state:
            state.execute("CREATE TABLE messages(role, platform_message_id, content)")
            args["message_id"] = "announcement"
            self.assertEqual((await self.bridge.call(args))["status"], "unconfirmed")
            self.assertEqual(self.history.get("announcement")["text"], "Try here.")
            state.execute("INSERT INTO messages VALUES ('assistant','announcement','Try here.')")
            self.assertEqual((await self.bridge.call(args))["status"], "edited")
            self.assertEqual(state.execute("SELECT content FROM messages").fetchone()[0], text)
            self.assertEqual(db.execute("SELECT digest FROM release_receipts").fetchone()[0], sha256(text.encode()).hexdigest())

    async def test_instagram_and_app_share_notes_only_during_owner_turn(self):
        self.path = "instagram/places.md"
        callback = AsyncMock(return_value={"status": "sent"})
        with instagram_turn("owner", callback) as token:
            note = dict(tool="private_notes", owner_turn=token, path=self.path)
            self.assertFalse(self.bridge.private_turn(token))
            self.assertEqual(await self.bridge.call(dict(note, action="save", lines=["Cafe Iris"])),
                             {"status": "saved"})
            person = dict(note, action="save", path="people/ira.md", lines=["Ira from design"])
            self.assertEqual(await self.bridge.call(person), {"status": "saved"})
            self.assertEqual((await self.call("read", path="people/ira.md"))["lines"], person["lines"])
            folder = self.home / "memories/topics/instagram"
            self.assertEqual((folder / "places.md").read_text(), "Cafe Iris\n")
            self.assertIn("places.md", (folder / "INDEX.md").read_text())
            read = await self.call("read", path=self.path)
            self.assertEqual(read["lines"], ["Cafe Iris"])
            await self.call("save", path=self.path, lines=["Cafe Iris at noon"], revision=read["revision"])
            self.assertEqual((await self.bridge.call(dict(note, action="read")))["lines"], ["Cafe Iris at noon"])
            self.assertEqual(await self.bridge.call(dict(note, action="forget")), {"status": "need_app"})
            reply = dict(tool="instagram_reply", owner_turn=token)
            self.assertEqual(await self.bridge.call(reply), {"status": "sent"})
            self.assertEqual(await self.bridge.call(dict(reply, owner_turn=self.turn)), {"status": "stale"})
        self.assertEqual(await self.bridge.call(reply), {"status": "stale"})
        self.assertEqual(await self.bridge.call(dict(note, action="read")), {"status": "stale"})
        with instagram_turn("friend", callback) as friend:
            note["owner_turn"] = friend
            self.assertEqual((await self.bridge.call(dict(note, action="read")))["status"], "missing")
            self.assertEqual((await self.bridge.call(dict(note, action="find")))["paths"], [])
            self.assertEqual(await self.bridge.call(dict(note, action="save", lines=["Park"])), {"status": "saved"})
            read = await self.bridge.call(dict(note, action="read"))
            self.assertEqual(read["lines"], ["Park"])
            self.assertEqual(await self.bridge.call(dict(note, action="forget", revision=read["revision"], lines=[])),
                             {"status": "forgotten"})
            self.assertEqual((await self.call("read", path=self.path))["lines"], ["Cafe Iris at noon"])
            lookup = dict(tool="search_conversations", owner_turn=friend, role="owner")
            with patch("dots.conversation_search.search", return_value={"status":"ok"}) as search:
                await self.bridge.call(lookup)
                self.assertEqual(search.call_args.kwargs["role"], "friend")
        self.assertEqual(await self.bridge.call(lookup), {"status":"stale"})
        callback.assert_awaited_once_with(reply)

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
