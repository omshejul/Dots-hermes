from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

import sqlite3
from . import widget_tasks, heartbeat, reminders, commitments
from .adapter import DotsAdapter


class WidgetTasks(IsolatedAsyncioTestCase):
    def setUp(self):
        self.rows = {
            "a": [dict(id="x", title="🟢 Apply", due="2026-12-20T00:00:00Z", etag="v1",
                       notes="never on launcher", status="needsAction"),
                  dict(id="y", title="Old", status="completed"),
                  dict(id="z", title="Hidden", status="needsAction", hidden=True)],
            "b": [dict(id="x", title="Apply", status="needsAction", etag="v1")]
        }
        self.writes = []
        self.enterContext(patch.object(widget_tasks, "google_account", return_value="owner"))
        self.enterContext(patch.object(widget_tasks, "read", side_effect=self.google))
        self.enterContext(patch.object(heartbeat, "google_account", return_value="owner"))
        self.enterContext(patch.object(heartbeat, "read", side_effect=self.google))

    def google(self, tool, *args):
        self.assertEqual((tool, *args[:2]), ("gog", "--account", "owner"))
        self.assertEqual(set(args[2:4]), {"--no-input", "--json"})
        if args[4] == "--readonly":
            self.assertIn("--all", args)
            if args[6] == "lists":
                return {"tasklists": [dict(id=k) for k in self.rows]}
            self.assertEqual(args[5:7], ("tasks", "list"))
            return {"tasks": self.rows[args[7]]}
        self.assertEqual(args[4:6], ("tasks", "done"))
        self.writes.append(args[6:])
        self.rows[args[6]][0]["status"] = "completed"
        return {}

    def test_all_lists_and_idempotent_completion(self):
        a,b = widget_tasks.sync(None)
        self.assertEqual(a, dict(title="Apply", key=a["key"], due="2026-12-20"))
        self.assertNotEqual(a["key"], b["key"])
        self.assertEqual(b["due"], "")
        for _ in range(2):
            self.assertEqual(widget_tasks.sync(None, b["key"]), [a])
        self.assertEqual(self.writes, [("b", "x")])

    def test_widget_reply_keeps_the_end_of_a_long_title(self):
        title = "A" * 512 + " after Friday"
        self.rows["a"][0]["title"] = title
        self.assertEqual(widget_tasks.sync(None)[0]["title"], title)

    def test_stale_and_invalid_taps(self):
        old = widget_tasks.sync(None)[0]
        self.rows["a"][0]["etag"] = "changed"
        self.assertEqual(len(widget_tasks.sync(None, old["key"])), 2)
        for key in ("", "--help", [], "x"*64):
            with self.assertRaises(ValueError):
                widget_tasks.sync(None, key)
        self.assertFalse(self.writes)

    async def test_mobile_result_only_to_authenticated_phone(self):
        phone, web = object(), object()
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        reminders.init(db)
        a = SimpleNamespace(reminders=SimpleNamespace(home=None, db=db), _push=AsyncMock(),
                            _clients={phone: {"web":None}, web: {"web":"other"}})
        req = dict(type="widget_tasks", ref="abc")
        await DotsAdapter._on_frame(a, dict(req, complete=widget_tasks.sync(None)[0]["key"]), web)
        a._push.assert_not_awaited()
        self.assertFalse(self.writes)
        await DotsAdapter._on_frame(a, req, phone)
        a._push.assert_awaited_once_with(dict(type="mobile_result", ref="abc", ok=True,
                                              items=widget_tasks.sync(None)), phone)
        for lid in self.rows:
            db.execute("INSERT INTO tasks(id,title) VALUES(?, 'Apply')", (lid,))
            commitments.link_task(db, lid, dict(self.rows[lid][0], list=lid))
        await DotsAdapter._on_frame(a, dict(req, complete=widget_tasks.sync(None)[0]["key"]), phone)
        self.assertEqual(db.execute("SELECT id FROM tasks").fetchall(), [("b",)])
        self.assertEqual(db.execute("SELECT * FROM chat_actions").fetchall(), [])
        with patch.object(heartbeat, "read", side_effect=OSError("offline")):
            await DotsAdapter._on_frame(a, req, phone)
        a._push.assert_awaited_with(dict(type="mobile_result", ref="abc", ok=False), phone)


    def test_disappearing_task_does_not_confirm_a_tap(self):
        token = widget_tasks.sync(None)[0]["key"]
        with patch.object(widget_tasks, "read", side_effect=lambda *a: self.rows["a"].pop(0)):
            with self.assertRaisesRegex(RuntimeError, "unconfirmed"):
                widget_tasks.sync(None, token)
