import sqlite3
import tempfile
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import care, reminders


class Care(IsolatedAsyncioTestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        home = Path(tmp.name)
        (home/"config.yaml").write_text("model: {default: test}")
        self.db = sqlite3.connect(":memory:", isolation_level=None)
        self.addCleanup(self.db.close)
        reminders.init(self.db)
        self.now = reminders.stamp("2030-01-01T01:30")
        self.rows = []
        self.r = NS(db=self.db, home=home, hist=NS(seq=1,page=lambda *a:(self.rows,False)),
                    busy=Mock(return_value=False), a=NS(send=AsyncMock()))
        for obj, name, value in [(care.time,"time",self.now),(care,"allowed",True),
                                 (care,"calendar_context",[]),(care,"isolated_reply",'{"kind":"night","text":"Up late?"}')]:
            mock = patch.object(obj,name,return_value=value)
            self.reply = mock.start()
            self.addCleanup(mock.stop)

    async def test_confirm_once_and_cooldown(self):
        ticket = await care.prepare(self.r, True)
        self.assertTrue(ticket)
        self.r.a.send.assert_not_called()
        self.assertFalse(await care.deliver(self.r, "wrong"))
        self.assertTrue(await care.deliver(self.r, ticket))
        self.assertFalse(await care.deliver(self.r, ticket))
        self.r.a.send.assert_awaited_once_with("owner","Up late?",metadata={"personal_check":True})
        self.assertFalse(care.available(self.r,self.now+86400,True,[dict(role="user",ts=(self.now+80)*1000)]))
        self.assertFalse(care.available(self.r,self.now+4*86400,True,[]))

    async def test_stale_or_changed(self):
        ticket = await care.prepare(self.r, True)
        self.r.hist.seq += 1
        self.assertFalse(await care.deliver(self.r, ticket))
        self.r.a.send.assert_not_called()

    async def test_skip_and_throttle(self):
        self.reply.return_value = "SKIP"
        for _ in range(2):
            self.assertFalse(await care.prepare(self.r, True))
        self.reply.assert_called_once()

    async def test_quiet_and_busy(self):
        self.assertFalse(await care.prepare(self.r, False))
        self.rows.append(dict(role="user",ts=self.now*1000))
        self.assertFalse(await care.prepare(self.r, True))
        self.rows.clear()
        with patch.object(care, "calendar_context",return_value=None):
            self.assertFalse(await care.prepare(self.r, True))
        self.reply.assert_not_called()

    def test_day_and_context(self):
        self.assertTrue(care.available(self.r,self.now+36000,False,[]))
        self.rows.extend([dict(role="agent",type="message",personal_check=True,text="How was it?"),
                          dict(role="user",type="message",text="Great")])
        self.assertIn("How was it?",reminders.Reminders.last_prompt(self.r))

    async def test_no_usage(self):
        with patch.object(care,"allowed",return_value=False):
            self.assertFalse(await care.prepare(self.r, True))
        self.reply.assert_not_called()
