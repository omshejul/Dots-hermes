import io
import json
from pathlib import Path
from types import SimpleNamespace
import tempfile
import unittest
from unittest.mock import patch

import reader
from reader import command

class ReaderTest(unittest.TestCase):
    def test_phone_socket_does_not_execute_t3_requests(self):
        for tool, args in (("technical_repair", {"action": "consult"}), ("t3_project", ["list", "Work"])):
            data = json.dumps([tool, args]).encode() + b"\n"
            stdin, stdout = SimpleNamespace(buffer=io.BytesIO(data)), SimpleNamespace(buffer=io.BytesIO())
            with patch("sys.stdin", stdin), patch("sys.stdout", stdout), patch("subprocess.run") as run:
                reader.serve()
            run.assert_not_called()
            self.assertEqual(json.loads(stdout.buffer.getvalue().splitlines()[0]), [1, 0])

    def test_cannot_pass_through_credentials_or_change_policy(self):
        for args in (["send", "text"], ["--json", "send", "file"], ["--read-only=false", "send"],
                     ["--store=/tmp", "sync"], ["--account", "other", "history", "backfill"]):
            with self.assertRaises(ValueError):
                command("wacli", args)
        for override in ("--gmail-no-send=false", "--enable-commands=gmail", "--access-token=test", "--home"):
            with self.assertRaises(ValueError):
                command("gog", ["gmail", "send", override])
        with self.assertRaises(ValueError):
            command("/bin/sh", ["-c", "true"])

    def test_whatsapp_queries_and_quiet_refresh(self):
        self.assertIn("--read-only", command("wacli", ["--json", "messages", "list"]))
        self.assertIn("--read-only", command("wacli", ["--json", "messages", "search", "send"]))
        self.assertNotIn("--read-only", command("wacli", ["--json", "history", "backfill"]))
        self.assertNotIn("--read-only", command("wacli", ["media", "download"]))
        sync = command("wacli", ["--json", "--lock-wait", "15s", "sync", "--follow", "--webhook=example"])
        self.assertIn("--once", sync)
        self.assertNotIn("--follow", sync)
        self.assertFalse(any("webhook" in str(a) for a in sync))

    def test_google_command_filter(self):
        argv = command("gog", ["--readonly", "gmail", "messages", "search", "from:me"])
        self.assertIn("--gmail-no-send", argv)
        self.assertIn("--disable-commands=drive.share", argv)
        allow = argv[2].split("=")[1].split(",")
        self.assertIn("gmail.messages.search", allow)
        self.assertIn("calendar", allow)
        self.assertFalse(set(allow) & {"gmail", "gmail.send", "gmail.drafts", "api", "auth", "chat"})

    def test_only_verified_google_writes_have_receipts(self):
        args = ["--account", "test", "--no-input", "--json"]
        task = {"id":"1", "title":"🟢 Bring keys", "status":"completed", "notes":"Private"}
        out = json.dumps({"task":task}).encode()
        for cmd in [["tasks","get"], ["--readonly","tasks","list"], ["tasks","done","-n"],
                    ["tasks","add","--dry-run"], ["gmail","get"], ["tasks","list","tasks","add"]]:
            self.assertEqual([], list(reader.google_outcome(args+cmd,out)))
        self.assertEqual([], list(reader.google_outcome(args+["tasks","done"], '{"task":{"id":"1"}}')))
        self.assertEqual([("Task completed", "Bring keys")], list(reader.google_outcome(args+["tasks","done"],out)))
        self.assertEqual([], list(reader.google_outcome(args+["--results-only","tasks","done"],out)))
        empty = json.dumps({"task":dict(task,title="")})
        self.assertEqual([("Task completed", "Untitled task")], list(reader.google_outcome(args+["tasks","done"],empty)))
        self.assertEqual([("Calendar event created","Meeting\n2030-01-01")], list(reader.google_outcome(
            args+["calendar","create"], '{"event":{"status":"confirmed","summary":"Meeting","id":"evt","start":{"date":"2030-01-01"}}}')))

    def test_google_capture_writes_no_tokens_or_notes_and_leaves_existing_cli_intact(self):
        import sqlite3
        with tempfile.TemporaryDirectory() as folder, patch.object(reader, "HOME", Path(folder)):
            path = Path(folder) / ".hermes/platforms/dots/history.db"
            path.parent.mkdir(parents=True)
            reader.record_google(["tasks","add"], b'not JSON')
            self.assertFalse(path.exists())
            db = sqlite3.connect(path)
            self.addCleanup(db.close)
            db.execute("CREATE TABLE chat_actions(id TEXT PRIMARY KEY,label TEXT,detail TEXT,ts INTEGER)")
            reader.record_google(["tasks","add"], b'{"task":{"id":"secret","title":"Bring keys","notes":"private"}}')
            self.assertEqual([("Task added","Bring keys")], db.execute("SELECT label,detail FROM chat_actions").fetchall())
