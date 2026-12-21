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
    @patch("subprocess.run")
    def test_project_routes(self, run):
        with tempfile.TemporaryDirectory() as temp, patch.object(reader, "HOME", Path(temp).resolve()):
            root = reader.HOME / "Work"
            root.mkdir()
            run.return_value.stdout = b"[]"
            self.assertEqual(reader.project_request(["create", "Sample"]), {"project": "Sample"})
            self.assertTrue((root / "Sample").is_dir())
            self.assertEqual(run.call_args.args[0][1:], ["project", "add", str(root / "Sample")])
            self.assertEqual(reader.project_request(["list", "Sample"]), [])
            reader.project_request(["start", "Sample", "research"])
            self.assertEqual(run.call_args.args[0][1:], ["thread", "start", str(root / "Sample"), "-", "--json"])
            self.assertEqual(run.call_args.kwargs["input"], b"research")
            (root / "linked").symlink_to(temp)
            run.reset_mock()
            for args in (["list", "linked"], ["create", "../out"], ["create", "/tmp"],
                         ["start", "Sample", ""], ["show", "--help", "1"], ["show", "x", "9"],
                         ["send", "../other", "yes"], ["auth", "login"], ["create", "Work"]):
                with self.assertRaises(ValueError):
                    reader.project_request(args)
            run.assert_not_called()

    @patch("pathlib.Path.read_text", return_value='{"thread_id":"mcp:private"}')
    @patch("subprocess.run")
    def test_project_send_preserves_id_and_never_answers_questions(self, run, _pin):
        ident = "mcp:2034c8ad-0000-4000-8000-000000000000"
        state = dict(threadId=ident, status="completed", pendingRequestCount=0, runtimeMode="full-access")
        for override in (dict(status="running"), dict(waitingForInput=True), dict(pendingRequestCount=1),
                         dict(threadId="mcp:private"), dict(runtimeMode="auto"), dict(readOnly=True),
                         dict(activeRunId="new"), dict(pendingQuestionRequestIds=["pending"])):
            run.return_value.stdout = json.dumps({"thread": state | override}).encode()
            with self.assertRaises(ValueError):
                reader.project_request(["send", override.get("threadId", ident), "brief"])
            self.assertEqual(run.call_args.args[0][2], "show")
        run.return_value.stdout = json.dumps({"thread": state}).encode()
        reader.project_request(["send", ident, "brief"])
        self.assertEqual(run.call_args.args[0][1:], ["thread", "send", ident, "-", "--json"])
        self.assertEqual(run.call_args.kwargs["input"], b"brief")

    def test_technical_requests_only_launch_the_isolated_broker(self):
        args = dict(action="consult", thread_id="ignored", executable="ignored")
        data = json.dumps(["technical_repair", args]).encode() + b"\n"
        stdin, stdout = SimpleNamespace(buffer=io.BytesIO(data)), SimpleNamespace(buffer=io.BytesIO())
        with patch("sys.stdin", stdin), patch("sys.stdout", stdout), patch("subprocess.run") as run:
            run.return_value = SimpleNamespace(returncode=0, stdout=b'{"status":"invalid"}\n')
            reader.serve()
        job = Path(reader.__file__).with_name("technical_repairs.py")
        run.assert_called_once_with(["/usr/bin/python3", "-I", job], input=json.dumps(args).encode(),
                                    capture_output=True, timeout=28, cwd=reader.HOME)
        header, reply = stdout.buffer.getvalue().split(b"\n", 1)
        self.assertEqual(json.loads(header), [0, len(reply)])
        self.assertEqual(json.loads(reply), {"status": "invalid"})
        for tool in ("technical_repair", "t3"):
            with self.assertRaises(ValueError):
                command(tool, ["thread", "send", "other", "-"])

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
        self.assertEqual([("Calendar event created","Meeting\n2030-01-01")], list(reader.google_outcome(
            args+["calendar","create"], '{"event":{"status":"confirmed","summary":"Meeting","id":"evt","start":{"date":"2030-01-01"}}}')))
        self.assertEqual([("Document shared","Google Drive · Can view")], list(reader.google_outcome(
            args+["drive","share"], '{"permissionId":"id","permission":{"id":"id","role":"reader"},"link":"secret"}')))

    def test_google_capture_writes_no_tokens_or_notes_and_leaves_existing_cli_intact(self):
        import sqlite3
        import tempfile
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
