import json
import subprocess
import tempfile
from datetime import datetime
from pathlib import Path
from unittest import TestCase
from unittest.mock import patch

from . import heartbeat as h


class LiveInbox(TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name) / ".hermes"
        self.home.mkdir()
        self.state = self.home.parent / "Work/work-compass/state.json"
        self.state.parent.mkdir(parents=True)
        self.state.write_text(json.dumps({"main@example.test": {}, "version": 1}))
        self.now = datetime(2030, 3, 1, 13, tzinfo=h.IST)
        self.stamp = int(self.now.timestamp())
        self.enterContext(patch.object(h, "google_account", return_value="MAIN@example.test"))
        self.sync = self.enterContext(patch.object(h.subprocess, "run"))
        self.read = self.enterContext(patch.object(h, "read", side_effect=self.fetch))
        self.chats, self.mail, self.sent = [], {}, []

    def fetch(self, tool, *args, **kw):
        if tool == "wacli":
            return {"data": {"messages": self.chats, "page": {"has_more": False}}}
        account = args[args.index("--account") + 1]
        if any(a.startswith("in:sent ") for a in args):
            return {"messages": self.sent}
        messages = self.mail.get(account, [])
        if isinstance(messages, Exception):
            raise messages
        return {"messages": messages}

    def chat(self, ident, text, chat="123@s.whatsapp.net", **kw):
        return dict(ChatJID=chat, MsgID=ident, ChatName="Team", SenderName="Rae",
                    FromMe=False, Text=text, Timestamp="2030-03-01T06:30:00Z") | kw

    def message(self, ident, **kw):
        return {"id": ident, "threadId": ident, "from": "Sam <sam@example.test>",
                "subject": "Invite", "date": "2030-03-01 12:30", "body": "Tomorrow at 4pm"} | kw

    def test_account_isolation_cursors_and_bounded_read_only_calls(self):
        self.state.write_text(json.dumps({"main@example.test": {}, "Second@example.test": {},
                                          "offline@example.test": {}, "--invalid@example.test": {}}))
        self.mail["main@example.test"] = [self.message("same", attachments=[{"filename": "private.ics"}])]
        self.mail["second@example.test"] = [self.message("same", subject="Booking moved to Friday")]
        self.mail["offline@example.test"] = TimeoutError("secret exception content")
        second = "gmail-" + h.key("second@example.test")[:12]
        cursors = {"gmail": self.stamp - 120, second: self.stamp - 350, "whatsapp": self.stamp - 75}
        with self.assertNoLogs(h.log):
            result = h.live_inbox(self.home, self.now, cursors, set())
        self.assertEqual(result["inbox_checked"], ["whatsapp", "gmail", second])
        self.assertEqual(result["inbox_unavailable"], ["gmail-" + h.key("offline@example.test")[:12]])
        contexts = result["inbox_context"]
        self.assertIn("calendar invite attached", contexts["gmail-main:" + h.key("gmail", "same")])
        self.assertIn("moved to Friday", contexts[second + ":" + h.key(second, "same")])
        for private in ("@", "private.ics", "secret exception"):
            self.assertNotIn(private, str(result))
        self.sync.assert_called_once()
        command = self.sync.call_args.args[0]
        self.assertIn("--lock-wait", command)
        self.assertIn("quiet", command)
        self.assertIn("--download-media=false", command)
        self.assertIn(datetime.fromtimestamp(self.stamp - 75, h.IST).isoformat(), self.read.call_args_list[0].args)
        for call in self.read.call_args_list:
            args = call.args
            if args[0] == "wacli":
                self.assertIn("--read-only", args)
                continue
            self.assertIn("--readonly", args)
            self.assertIn("--sanitize-content", args)
            account = args[args.index("--account") + 1]
            source = {"main@example.test": "gmail", "second@example.test": second}.get(account)
            self.assertTrue(any(f"after:{cursors.get(source, self.stamp-7200)}" in a for a in args))
            if any(a.startswith("in:sent ") for a in args):
                self.assertNotIn("--include-body", args)
        self.assertEqual(list(self.home.iterdir()), [])

    def test_refresh_failure_leaves_whatsapp_cursor_and_isolates_stale_context(self):
        self.sync.side_effect = subprocess.TimeoutExpired("sync", 30)
        self.chats = [self.chat("1", "Meet tomorrow at 5?"), self.chat("2", "Movie at eight?", "team@g.us"),
                      self.chat("3", "", "team@g.us", MediaType="document", MediaCaption="Booking cancelled"),
                      self.chat("4", "Forwarded", IsForwarded=True), self.chat("5", "Gone", Revoked=True),
                      self.chat("6", "Handled", "other@lid", FromMe=True), self.chat("7", "Old", "other@lid")]
        result = h.live_inbox(self.home, self.now, {}, set())
        self.assertEqual(result["inbox_stale"], ["whatsapp"])
        self.assertEqual(result["inbox_checked"], ["gmail"])
        items = list(result["inbox_context"].values())
        self.assertEqual(len(items), 3)
        self.assertIn("12:00 IST", items[0])
        self.assertIn("Meet tomorrow", items[0])
        self.assertIn("Rae", items[1])
        self.assertIn("Movie at eight?", items[1])
        self.assertIn("[attachment] Booking cancelled", items[2])

    def test_answered_superseded_sensitive_and_seen_items_are_excluded(self):
        self.sent = [self.message("answer", threadId="closed", date="2030-03-01 12:45"),
                     self.message("question", threadId="open", date="2030-03-01 12:00")]
        self.mail["main@example.test"] = [
            self.message("closed"), self.message("update", threadId="open", body="Reservation cancelled"),
            self.message("open"), self.message("seen"), self.message("bulk", headers={"List-Id": "digest"}),
            self.message("promo", body="Use this promo code today")]
        self.chats = [self.chat("x", "See you tomorrow"), self.chat("y", "Limited time offer")]
        seen = {h.key("gmail", "seen"), h.key("wa", "123@s.whatsapp.net", "x")}
        result = h.live_inbox(self.home, self.now, {}, seen)
        self.assertEqual(list(result["inbox_context"]), ["gmail-main:" + h.key("gmail", "update")])
        self.assertIn("Reservation cancelled", str(result["inbox_context"]))

    def test_coverage_keeps_her_details(self):
        self.chats = [self.chat(str(i), "Meet Sam at 15:00? sam@example.test https://example.test/a "
                                "Booking reference A91BC2 +91 12345 67890") for i in range(15)]
        self.mail["main@example.test"] = [self.message(str(n)) for n in range(9)]
        result = h.live_inbox(self.home, self.now, {}, set())
        self.assertEqual(result["inbox_partial"], [])
        self.assertEqual(len(result["inbox_context"]), 24)
        content = "\n".join(result["inbox_context"].values())
        self.assertIn("15:00", content)
        for detail in ("sam@example.test", "https://example.test/a", "A91BC2", "+91 12345 67890"):
            self.assertIn(detail, content)

    def test_money_and_health_messages_reach_the_review(self):
        self.chats = [self.chat("bill", "Your credit card bill is due Friday"),
                      self.chat("rx", "Prescription ready at the clinic"),
                      self.chat("link", "Pay here https://example.test/" + "a" * 120 + " by noon")]
        content = str(h.live_inbox(self.home, self.now, {}, set())["inbox_context"])
        for detail in ("credit card bill is due Friday", "Prescription ready", "by noon"):
            self.assertIn(detail, content)
        self.assertNotIn("a" * 100, content)

    def test_old_cursor_reports_bounded_coverage(self):
        result = h.live_inbox(self.home, self.now, {"gmail": self.stamp - 3*86400}, set())
        self.assertEqual(result["inbox_partial"], ["gmail"])
        self.assertIn(f"after:{self.stamp-86400}", " ".join(self.read.call_args.args))

    def test_whatsapp_catches_up_after_pause_without_advancing_incomplete_reads(self):
        def page(tool, *args):
            if tool != "wacli":
                return self.fetch(tool, *args)
            offset = int(args[args.index("--cursor") + 1]) if "--cursor" in args else 0
            end = offset + int(args[args.index("--limit") + 1])
            return {"data": {"messages": self.chats[offset:end],
                             "page": {"has_more": end < len(self.chats), "next_cursor": str(end)}}}

        self.read.side_effect = page
        self.chats = [self.chat(str(i), "News", IsForwarded=True) for i in range(700)]
        self.chats.append(self.chat("oldest", "Meeting moved to Friday"))
        cursors = {"whatsapp": self.stamp - 6 * 3600}
        result = h.live_inbox(self.home, self.now, cursors, set())
        self.assertIn("whatsapp", result["inbox_checked"])
        self.assertIn("Meeting moved to Friday", str(result["inbox_context"]))
        self.chats *= 3
        result = h.live_inbox(self.home, self.now, cursors, set())
        self.assertNotIn("whatsapp", result["inbox_checked"])
        self.assertEqual(result["inbox_partial"], ["whatsapp"])

    def test_incomplete_mail_read_does_not_advance_its_cursor(self):
        with patch.object(h,"_mail_search",return_value={"messages": [],"nextPageToken":"partial"}):
            result = h.live_inbox(self.home, self.now, {}, set())
        self.assertEqual(result["inbox_checked"], ["whatsapp"])
        self.assertEqual(result["inbox_partial"], ["gmail"])

    def test_held_mail_rechecks_one_item_without_reviving_old_mail_or_rewinding_chat(self):
        self.state.write_text(json.dumps({"second@example.test": {}}))
        other = "gmail-" + h.key("second@example.test")[:12]
        self.mail["second@example.test"] = [self.message("other", date="2030-03-01 12:55")]
        self.mail["main@example.test"] = [self.message("fresh"), self.message("old", date="2030-03-01 09:30"),
                                          self.message("held", date="2030-03-01 09:00")]
        ident = h.key("gmail", "held")
        cursors = {"whatsapp": self.stamp-300, "gmail": self.stamp-3600, other: self.stamp-600}
        result = h.live_inbox(self.home, self.now, cursors, {ident}, held=["gmail-main:" + ident])
        self.assertEqual(list(result["inbox_context"]), ["gmail-main:" + ident, "gmail-main:" + h.key("gmail", "fresh"),
                                                         other + ":" + h.key(other, "other")])
        self.assertIn(datetime.fromtimestamp(self.stamp-300, h.IST).isoformat(), self.read.call_args_list[0].args)
        for call in self.read.call_args_list[1:]:
            start = self.stamp-86400 if "main@example.test" in call.args else cursors[other]
            self.assertIn(f"after:{start}", " ".join(call.args))
        self.assertEqual(cursors["gmail"], self.stamp-3600)

    def test_secondary_watch_and_legacy_hold_keep_their_keys(self):
        self.state.write_text(json.dumps({"second@example.test": {}}))
        other = "gmail-" + h.key("second@example.test")[:12]
        ident = h.key(other, "held")
        self.mail["second@example.test"] = [self.message("held", date="2030-03-01 09:00")]
        cursors = {"gmail": self.stamp-300, other: self.stamp-600}
        for prefix, primary_start in ((other, cursors["gmail"]), ("gmail", self.stamp-86400)):
            self.read.reset_mock()
            ref = prefix + ":" + ident
            result = h.live_inbox(self.home, self.now, cursors, {ident}, held=[ref])
            self.assertEqual(list(result["inbox_context"]), [ref])
            self.assertEqual(result["inbox_checked"], ["whatsapp", "gmail", other])
            for call in self.read.call_args_list[1:]:
                start = primary_start if "main@example.test" in call.args else self.stamp-86400
                self.assertIn(f"after:{start}", " ".join(call.args))

    def test_held_chat_keeps_its_slot_and_respects_fresh_replies(self):
        self.chats = [self.chat(str(i), "Meet tomorrow?", Timestamp="2030-03-01T07:15:00Z") for i in range(12)]
        self.chats.extend([self.chat("old", "Unrelated"), self.chat("held", "Dinner tonight?")])
        held = ["whatsapp:" + h.key("wa", "123@s.whatsapp.net", "held")]
        cursors = {"whatsapp": self.stamp-1800, "gmail": self.stamp-120}
        result = h.live_inbox(self.home, self.now, cursors, set(), held=held)
        self.assertEqual(next(iter(result["inbox_context"])), held[0])
        self.assertEqual(len(result["inbox_context"]), 13)
        self.assertEqual(result["inbox_partial"], [])
        self.assertIn(f"after:{self.stamp-120}", " ".join(self.read.call_args.args))
        self.chats = [self.chat("response", "Already handled", FromMe=True), *self.chats[-2:]]
        result = h.live_inbox(self.home, self.now, cursors, set(), held=held)
        self.assertFalse(result["inbox_context"])

    def test_held_email_correction_supersedes_original_outside_window(self):
        self.mail["main@example.test"] = [self.message("new", threadId="proposal", body="Cancelled"),
                                          self.message("proposal", date="2030-03-01 10:00")]
        held = ["gmail-main:" + h.key("gmail", "proposal")]
        result = h.live_inbox(self.home, self.now, {"gmail": self.stamp-3600}, set(), held=held)
        self.assertEqual(list(result["inbox_context"]), ["gmail-main:" + h.key("gmail", "new")])

    def test_missing_work_state_and_chat_read_failures_allow_default_mail(self):
        self.state.unlink()
        self.read.side_effect = [OSError("offline"), {"messages": []}]
        result = h.live_inbox(self.home, self.now, {}, set())
        self.assertEqual(result["inbox_unavailable"], ["whatsapp", "work_review"])
        self.assertEqual(result["inbox_checked"], ["gmail"])
        self.assertEqual(result["inbox_stale"], [])
