import sqlite3
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import personal_tools as tools
from reminders import init


class PersonalToolsTest(unittest.TestCase):
    def test_only_runtime_tools(self):
        import asyncio
        names = {t.name for t in asyncio.run(tools.app.list_tools())}
        self.assertEqual(names, {"phone_reminder", "location_reminder", "assess_urgency"})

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
