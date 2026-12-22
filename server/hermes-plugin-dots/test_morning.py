import json
import sqlite3
import tempfile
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
