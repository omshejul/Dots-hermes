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
        (home/"config.yaml").write_text("model: {default: sol}")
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

    def test_limits_and_links(self):
        m.save(self.home,self.data)
        for bad in [["x"]*51,["x\ny"],["x"*241]]:
            with self.assertRaises(ValueError):
                m.save(self.home,dict(self.data,**{"PROFILE.md":bad}))
        self.assertEqual(m.notes(self.home),self.data)
        m.save(self.home,{name:["x"]*50 for name in m.FILES})
        self.assertEqual(len(m.notes(self.home)["PROFILE.md"]),50)
        profile = self.home/"memories/PROFILE.md"
        profile.unlink()
        profile.symlink_to(self.home/"config.yaml")
        self.assertEqual(m.context(self.home),"")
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
        for name in ("ROUTINES.md","REFLECT.md"):
            self.assertLessEqual(len(Path(__file__).with_name(name).read_text().splitlines()),50)
