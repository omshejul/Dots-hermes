import sqlite3
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import personal_tools as tools
from reminders import init


class PersonalToolsTest(unittest.TestCase):
    @patch("personal_tools.google")
    def test_task_readback(self, google):
        task = dict(id="1", title="🟢 Renew pass", due="2030-01-01T00:00:00Z", notes="User notes:")
        google.side_effect = [{"tasks": []}, {"task": task}, {"task": task}]
        self.assertEqual(tools.add_task("Renew pass", "2030-01-01")["id"], "1")
        self.assertEqual(google.call_args.args, ("tasks", "get", "@default", "1"))

    @patch("personal_tools.google")
    def test_existing(self, google):
        google.return_value = {"tasks": [dict(title="🔵 Review draft", id="1")]}
        self.assertIn("existing", tools.add_task("Review draft"))
        google.assert_called_once()

    @patch("personal_tools.google")
    def test_private_event(self, google):
        event = dict(id="event", summary="Lunch", start={"dateTime": "2030-02-02T06:30:00Z"},
                     end={"dateTime": "2030-02-02T07:00:00Z"})
        google.side_effect = [{"events": []}, {"event": event}, {"event": event}]
        self.assertEqual(tools.add_event("Lunch", "2030-02-02T12:00", "2030-02-02T12:30")["id"], "event")
        self.assertIn("--visibility=private", google.call_args_list[1].args)
        self.assertIn("--send-updates=none", google.call_args_list[1].args)

    @patch("personal_tools.google")
    def test_bad_readback(self, google):
        google.side_effect = [{"tasks": []}, {"task": {"id":"1"}}, {"task":{"id":"2"}}]
        with self.assertRaises(RuntimeError):
            tools.add_task("Review draft")

    def test_alert(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(tools, "HOME", Path(tmp)):
            folder = Path(tmp) / ".hermes/platforms/dots"
            folder.mkdir(parents=True)
            db = sqlite3.connect(folder / "history.db")
            init(db)
            db.close()
            for _ in range(2):
                tools.phone_reminder("add", "Test", "2099-01-02T12:00")
            rows = tools.phone_reminder("list")["tasks"]
            self.assertEqual(len(rows), 1)
            self.assertTrue(rows[0]["explicit"])
