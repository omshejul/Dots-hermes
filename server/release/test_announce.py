import json
import sqlite3
import tempfile
import unittest
from contextlib import closing
from io import BytesIO
from pathlib import Path
from unittest.mock import patch

import announce


class AnnounceTest(unittest.TestCase):
    @patch("announce.http.client.HTTPConnection")
    def test_requires_both_receipts_and_never_retries(self, connection):
        with tempfile.TemporaryDirectory() as root:
            home = Path(root)
            (home / ".env").write_text("DOTS_TOKEN=fictional")
            (home / "platforms/dots").mkdir(parents=True)
            payload = dict(release="example", context="Private detail", text="Try the new kite 🪁")
            with closing(sqlite3.connect(home / "platforms/dots/history.db")) as db, db:
                db.execute("CREATE TABLE events(id,chat,data)")
                db.execute("INSERT INTO events VALUES('m','owner',?)",
                           (json.dumps(dict(role="agent", text=payload["text"])),))
            with closing(sqlite3.connect(home / "state.db")) as db:
                db.execute("CREATE TABLE messages(platform_message_id,role,content)")
                conn = connection.return_value
                for expected in ("uncertain", "already_sent"):
                    reply = BytesIO(b'{"ok":true,"status":"already_sent","message_id":"m"}')
                    reply.status = 200
                    conn.getresponse.return_value = reply
                    self.assertEqual(announce.announce(payload, home), expected)
                    conn.request.assert_called_once()
                    self.assertEqual(conn.request.call_args.args[:2], ("POST", "/dots/release"))
                    self.assertEqual(json.loads(conn.request.call_args.args[2]), payload)
                    conn.reset_mock()
                    if expected == "uncertain":
                        db.execute("INSERT INTO messages VALUES('m','assistant',?)", (payload["text"],))
                        db.commit()
