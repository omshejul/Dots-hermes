import unittest
from reader import command

class ReaderTest(unittest.TestCase):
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
