import sqlite3
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import personal_tools as tools
from reminders import init


class PersonalToolsTest(unittest.TestCase):
    def test_follow_up_survives_separate_tool_calls(self):
        import time
        import json
        with tempfile.TemporaryDirectory() as tmp, patch.object(tools, "HOME", Path(tmp)):
            folder = Path(tmp) / ".hermes/platforms/dots"
            folder.mkdir(parents=True)
            db = sqlite3.connect(folder / "history.db")
            init(db)
            db.execute("CREATE TABLE events(seq INTEGER PRIMARY KEY, chat TEXT, data TEXT)")
            entry = dict(role="user", type="message", text="Not yet", ts=int(time.time()*1000))
            db.execute("INSERT INTO events VALUES(1,'owner',?)", (json.dumps(entry),))
            db.commit()
            db.close()
            plan = tools.phone_reminder("follow_up", "Sorted?", mode="phone_use")
            self.assertEqual(plan["status"], "saved")
            self.assertEqual(tools.phone_reminder("list")["followups"][0]["id"], plan["id"])
            self.assertEqual(tools.phone_reminder("cancel", id=plan["id"]), {"updated": 1})
            self.assertFalse(tools.phone_reminder("list")["followups"])
            topic = tools.phone_reminder("track", "Get quote", state="waiting", mode="review", at="2099-01-02T12:00")
            items = tools.phone_reminder("list")["commitments"]
            self.assertEqual(items[0]["id"], topic["id"])
            self.assertFalse(items[0]["ready"])
            tools.phone_reminder("track", id=topic["id"], state="completed")
            self.assertFalse(tools.phone_reminder("list")["commitments"])

    def test_only_runtime_tools(self):
        import asyncio
        registered = {t.name: t for t in asyncio.run(tools.app.list_tools())}
        self.assertEqual(set(registered), {"phone_reminder", "location_reminder", "assess_urgency", "get_device_info", "read_maps_link", "prepare_message", "technical_consult"})
        self.assertTrue(registered["read_maps_link"].annotations.readOnlyHint)

    def test_private_consult_only_forwards_the_selected_fields(self):
        uid = "b" * 32
        with patch.object(tools, "technical_request", return_value={"status": "pending", "id": uid}) as request:
            result = tools.technical_consult("consult", "mcp", "read", "timeout")
            self.assertEqual(result, {"status": "pending", "id": uid})
            request.assert_called_once_with(dict(action="consult", component="mcp", operation="read", symptom="timeout"))
            tools.technical_consult("consult", "mcp", "read", "timeout", context="Only fails on reconnect.")
            request.assert_called_with(dict(action="consult", component="mcp", operation="read", symptom="timeout",
                                            context="Only fails on reconnect."))
            tools.technical_consult("status", id=uid)
            request.assert_called_with(dict(action="status", id=uid))
            tools.technical_consult("follow_up", id=uid, outcome="verified_defect")
            request.assert_called_with(dict(action="follow_up", id=uid, outcome="verified_defect"))
            self.assertEqual(tools.technical_consult("report"), {"status": "invalid"})
            self.assertEqual(request.call_count, 4)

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
