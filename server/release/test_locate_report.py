import hashlib
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

from locate_report import locate


class ReportLookup(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path = Path(folder.name).resolve() / "history.db"
        self.db = sqlite3.connect(self.path)
        self.addCleanup(self.db.close)
        self.db.execute("CREATE TABLE events(seq INTEGER PRIMARY KEY, id TEXT, data TEXT, chat TEXT)")

    def add(self, uid, **fields):
        event = dict(type="message", chat="owner", text="Repeated preview", role="agent", ts=123)
        event.update(fields)
        with self.db:
            self.db.execute("INSERT INTO events(id,data,chat) VALUES(?,?,?)", (uid, json.dumps(event), event["chat"]))
        return hashlib.sha256(uid.encode()).hexdigest()

    def test_exact_message_coordinates_only(self):
        self.add("first")
        ref = self.add("🔎 second ", role="user")
        self.assertEqual(locate(self.path, ref), dict(seq=2, ts=123, role="user"))
        with self.db:
            self.db.execute("DELETE FROM events WHERE seq=2")
        with self.assertRaises(ValueError):
            locate(self.path, ref)

    def test_reject_ambiguous_non_message_and_room_events(self):
        self.add("duplicate")
        for ref in ("invalid", self.add("duplicate"), self.add("other", chat="other"),
                    self.add("tool", type="tool"), self.add("room", room=["member"]),
                    self.add("reply", turn="room"), self.add("speaker", speaker="member")):
            with self.subTest(ref=ref), self.assertRaises(ValueError):
                locate(self.path, ref)
