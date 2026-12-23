import asyncio
import json
import os
import sqlite3
import tempfile
from datetime import datetime
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import Mock, patch
from . import morning as m


class Tests(IsolatedAsyncioTestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = home = Path(tmp.name)
        (home/"config.yaml").write_text("model: {default: gpt-6.3-astra}")
        db = sqlite3.connect(":memory:", isolation_level=None)
        self.addCleanup(db.close)
        db.execute("create table events(seq integer,chat text,data text)")
        for chat in ["owner","other"]:
            db.execute("insert into events values(1,?,?)",(chat,json.dumps(dict(type="message",role="user",text=chat))))
        self.session = Mock(_thread_id="abc",_active_turn_id=None)
        self.session.ensure_started.return_value = "abc"
        self.session.compact_thread.return_value = NS(compacted=True,error=None,interrupted=False)
        runner = Mock()
        runner._cached_agent_for.return_value = NS(session_id="s",_codex_session=self.session)
        self.r = NS(home=home,db=db,hist=NS(seq=1,reset_seq=0),busy=Mock(return_value=False),runner=runner)
        self.job = m.Morning(self.r)
        self.data = {name:["One"] for name in m.FILES}

    @patch.object(m, "binding", return_value=("s", "abc"))
    async def test_reflection_uses_chat_model_with_low_effort(self, _):
        with patch.object(m, "isolated_reply", return_value=json.dumps(self.data)) as reply:
            self.assertTrue(await self.job.check("2030-01-01"))
        self.assertEqual(reply.call_args.args[2], "gpt-6.3-astra")
        self.assertEqual(reply.call_args.kwargs["effort"], "low")
        self.assertTrue(reply.call_args.kwargs["tools_off"])

    def test_limits_and_links(self):
        m.save(self.home,self.data)
        for bad in [["x"]*50,["x\ny"],["x"*241]]:
            with self.assertRaises(ValueError):
                m.save(self.home,dict(self.data,**{"PROFILE.md":bad}))
        self.assertEqual(m.notes(self.home),self.data)
        m.save(self.home,{name:["x"]*49 for name in m.FILES})
        self.assertEqual(len(m.notes(self.home)["PROFILE.md"]),49)
        profile = self.home/"memories/PROFILE.md"
        profile.unlink()
        os.link(self.home/"config.yaml",profile)
        with self.assertRaises(ValueError):
            m.notes(self.home)
        profile.unlink()
        profile.symlink_to(self.home/"config.yaml")
        with self.assertRaises(ValueError):
            m.notes(self.home)
        with self.assertRaises(ValueError):
            m.save(self.home,self.data)

    @patch.object(m,"binding",return_value=("s","abc"))
    async def test_once_and_owner_only(self,_):
        with patch.object(m,"reflect",return_value=self.data) as call:
            for _ in range(2):
                self.assertTrue(await self.job.check("2030-01-01"))
            self.assertEqual(call.call_args.args[2],[[None,"user","owner"]])
            self.assertEqual(m.notes(self.home),self.data)
            self.session.compact_thread.assert_called_once()

    def topics(self, **changes):
        with m.topic_memory.locked(self.home):
            if changes:
                m.topic_memory.apply(self.home, changes)
            return m.topic_memory.snapshot(self.home)

    def message(self, text):
        self.r.hist.seq += 1
        self.r.db.execute("INSERT INTO events VALUES(?,'owner',?)",
                          (self.r.hist.seq, json.dumps(dict(type="message", role="user", text=text))))

    def test_only_send_complete_relevant_topics_from_large_index(self):
        topics = {f"plans/project-{i}.md": ["x"*240]*49 for i in range(100)}
        topics["trips/japan.md"] = ["Temple"]
        index, shown = m._context(self.data, [[0, "user", "Project and Japan"]], topics)
        self.assertLessEqual(len(index), 64)
        self.assertIn("trips/japan.md", shown)
        self.assertLessEqual(sum(len(s) for page in shown.values() for s in page), 12000)
        for path in shown:
            self.assertIn(path, index)
            self.assertEqual(shown[path], topics[path])

    @patch.object(m, "binding", return_value=("s", "abc"))
    async def test_edits_only_changed_topics_and_retires_deleted_topic(self, _):
        self.topics(**{"plans/japan.md": ["March"], "work/brief.md": ["No changes"]})
        self.message("Now Japan is in April and the Lyon trip is new")
        edits = {"plans/japan.md": ["April"], "plans/lyon.md": ["In progress"]}
        with patch.object(m, "isolated_reply", return_value=json.dumps(dict(self.data, topics=edits))) as reply:
            self.assertTrue(await self.job.check("2030-01-01"))
        sent = json.loads(reply.call_args.args[1])
        self.assertEqual(sent["topics"], {"plans/japan.md": ["March"]})
        self.assertIn("work/brief.md", sent["topic_index"])
        self.assertEqual(self.topics(), {**edits, "work/brief.md": ["No changes"]})
        self.message("Forget the Lyon trip")
        with patch.object(m, "isolated_reply", return_value=json.dumps(dict(self.data, topics={"plans/lyon.md": []}))):
            self.assertTrue(await self.job.check("2030-01-02"))
        self.assertEqual(self.topics(), {"plans/japan.md": ["April"], "work/brief.md": ["No changes"]})
        self.assertTrue((self.home/"memories/.forget-epoch").is_file())

    @patch.object(m, "binding", return_value=("s", "abc"))
    async def test_reject_unshown_topic_deletion_and_invalid_write(self, _):
        before = self.topics(**{"work/brief.md": ["Original"]})
        for bad in ({"work/brief.md": []}, {"work/brief.md": ["Oops"]}, {"../escape.md": ["Oops"]}):
            with patch.object(m, "isolated_reply", return_value=json.dumps(dict(self.data, topics=bad))):
                with self.assertRaises(ValueError):
                    await self.job.check("2030-01-01")
        self.assertEqual(self.topics(), before)
        self.assertIsNone(m._cursor(self.r.db))
        self.session.compact_thread.assert_not_called()

    @patch.object(m, "binding", return_value=("s", "abc"))
    async def test_concurrent_edit_wins_even_without_a_new_chat_event(self, _):
        def race(*_args, **_kwargs):
            self.topics(**{"new.md": ["From chat"]})
            return json.dumps(dict(self.data, topics={"new.md": ["Outdated"]}))
        with patch.object(m, "isolated_reply", side_effect=race):
            self.assertFalse(await self.job.check("2030-01-01"))
        self.assertEqual(self.topics(), {"new.md": ["From chat"]})
        self.assertIsNone(m._cursor(self.r.db))

    @patch.object(m, "binding", return_value=("s", "abc"))
    async def test_forget_interrupts_review_and_restart_excludes_earlier_messages(self, _):
        self.message("Forget it")
        async def interrupt(*_args):
            m.forget_through(self.r.db, 2)
            m.forget_through(self.r.db, 1)
            return self.data
        with patch.object(m.asyncio, "to_thread", side_effect=interrupt):
            self.assertFalse(await self.job.check("2030-01-01"))
        self.assertEqual(m._cursor(self.r.db)[1], 2)
        self.assertFalse(any(m.notes(self.home).values()))
        self.message("New request")
        with patch.object(m, "reflect", return_value=self.data) as review:
            self.assertTrue(await m.Morning(self.r).check("2030-01-01"))
        self.assertEqual(review.call_args.args[2], [[None, "user", "New request"]])

    @patch.object(m, "binding", return_value=("s", "abc"))
    async def test_interrupted_batches_do_not_commit_a_partial_update(self, _):
        self.message("Japan " + "x"*60000)
        first = json.dumps(dict(self.data, topics={"plans/japan.md": ["Proposed"]}))
        with patch.object(m, "isolated_reply", side_effect=[first, RuntimeError("interrupted")]):
            with self.assertRaises(RuntimeError):
                await self.job.check("2030-01-01")
        self.assertEqual(self.topics(), {})
        self.assertIsNone(m._cursor(self.r.db))
        with patch.object(m, "isolated_reply", side_effect=[first, json.dumps(self.data)]) as review:
            self.assertTrue(await m.Morning(self.r).check("2030-01-01"))
        self.assertEqual(json.loads(review.call_args.args[1])["topics"], {"plans/japan.md": ["Proposed"]})
        self.assertEqual(self.topics(), {"plans/japan.md": ["Proposed"]})

    async def test_late_restart_attempts_missed_daily_review(self):
        with patch.object(m, "datetime") as clock, patch.object(m, "allowed", return_value=True), \
                patch.object(self.job, "check", return_value=True) as check, \
                patch.object(m.asyncio, "sleep", side_effect=asyncio.CancelledError):
            clock.now.return_value = datetime(2030, 1, 1, 14, tzinfo=m.IST)
            with self.assertRaises(asyncio.CancelledError):
                await self.job.run()
        check.assert_awaited_once_with("2030-01-01")

    @patch.object(m,"binding",return_value=("s","abc"))
    async def test_busy_or_changed_chat(self,_):
        self.r.busy.return_value=True
        self.assertFalse(await self.job.check("2030-01-01"))
        self.r.busy.return_value=False
        def change(*args):
            self.r.hist.seq += 1
            return self.data
        with patch.object(m,"reflect",side_effect=change):
            self.assertFalse(await self.job.check("2030-01-01"))
        self.assertFalse((self.home/"memories").exists())
        self.session.compact_thread.assert_not_called()

    @patch.object(m,"binding",return_value=("s","abc"))
    async def test_retry_after_restart_and_daily_cleanup(self,_):
        self.r.db.execute("DROP TABLE morning")
        self.r.db.execute("CREATE TABLE morning (id INTEGER PRIMARY KEY, day TEXT, reviewed INTEGER)")
        self.job = m.Morning(self.r)
        with patch.object(m,"reflect",return_value=self.data) as review, patch.object(m,"save",wraps=m.save) as save:
            self.session.compact_thread.return_value.interrupted = True
            self.assertFalse(await self.job.check("2030-01-01"))
            self.session.compact_thread.return_value.interrupted = False
            self.job = m.Morning(self.r)
            self.assertTrue(await self.job.check("2030-01-01"))
            review.assert_called_once()
            save.assert_called_once()
            self.assertEqual(self.session.compact_thread.call_count,2)
            self.assertTrue(await self.job.check("2030-01-02"))
            self.assertEqual(review.call_count,2)
            self.assertEqual(review.call_args.args[2],[])

    def test_failed_resume_never_starts_new_thread(self):
        self.session.ensure_started.return_value="other"
        self.assertFalse(m.compact(self.session,"abc",True))
        self.session.close.assert_called_once()
        self.session.compact_thread.assert_not_called()

    def test_interrupt(self):
        self.session.compact_thread.return_value.interrupted=True
        self.assertFalse(m.compact(self.session,"abc",False))
        self.session._interrupt_event.clear.assert_called_once()

    def test_instructions(self):
        for path in Path(__file__).parent.glob("*.md"):
            self.assertLess(len(path.read_text().splitlines()), 50, path.name)
