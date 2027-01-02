import json
import os
import sqlite3
import subprocess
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

    def test_secret_tool_only_takes_labels_and_returns_fixed_outcomes(self):
        with patch.object(tools, "_request", return_value={"status":"saved", "detail":"private"}) as ask:
            self.assertEqual(tools.request_secret("turn", "value here"), {"status":"invalid"})
            ask.assert_not_called()
            self.assertEqual(tools.request_secret("turn", "GITHUB_TOKEN"), {"status":"saved"})
            ask.assert_called_once_with(dict(tool="request_secret", owner_turn="turn", name="GITHUB_TOKEN"))
            ask.return_value = {"status":"unknown data"}
            self.assertEqual(tools.request_secret("turn", "GITHUB_TOKEN"), {"status":"unconfirmed"})

    def test_only_runtime_tools(self):
        import asyncio
        registered = {t.name: t for t in asyncio.run(tools.app.list_tools())}
        self.assertEqual(set(registered), {"phone_clock", "phone_reminder", "location_reminder", "assess_urgency", "get_device_info", "read_maps_link", "prepare_message", "request_secret", "technical_consult", "present_ticket", "delegate_work", "private_notes", "search_conversations", "instagram_reply", "instagram_react", "instagram_continue_in_app", "instagram_get_media", "edit_my_message"})
        self.assertIn("owner_turn", registered["private_notes"].inputSchema["required"])
        self.assertTrue(registered["read_maps_link"].annotations.readOnlyHint)
        self.assertEqual(set(registered["delegate_work"].inputSchema["properties"]),
                         {"owner_turn", "kind", "brief", "job", "update", "browser_action"})
        self.assertIs(registered["delegate_work"].inputSchema["properties"]["browser_action"]["default"], False)
        self.assertIn("work_browser", registered["delegate_work"].inputSchema["properties"]["kind"]["enum"])

    def test_private_cross_channel_search_excludes_other_people_and_rooms(self):
        from contextlib import closing
        from conversation_search import search
        with tempfile.TemporaryDirectory() as tmp, patch.object(tools, "HOME", Path(tmp)):
            home = Path(tmp) / ".hermes"
            folder = home / "platforms/dots"
            folder.mkdir(parents=True)
            with closing(sqlite3.connect(folder / "history.db")) as db:
                db.execute("CREATE TABLE events(seq INTEGER PRIMARY KEY, id TEXT, chat TEXT, data TEXT)")
                events = [dict(text="Cafe"), dict(room=["helper"]), dict(turn="1"), dict(internal=True)]
                for i, fields in enumerate(events):
                    m = dict(type="message", role="agent", id=str(i), ts=3000, **fields)
                    m.setdefault("text", "private")
                    db.execute("INSERT INTO events(id,chat,data) VALUES(?,'owner',?)", (str(i), json.dumps(m)))
                db.commit()
            self.assertEqual(len(search(home)["messages"]), 1)
            with closing(sqlite3.connect(home / "instagram.db")) as db:
                db.execute("CREATE TABLE messages(role TEXT,id TEXT,direction TEXT,text TEXT,url TEXT,ts INTEGER)")
                db.executemany("INSERT INTO messages VALUES(?,?,?,?,?,?)", [
                    ("owner", "A", "in", "Cafe", "url", 1), ("owner", "B", "out", "Yes", "", 4),
                    ("friend", "C", "in", "private", "", 5), ("friend", "D", "out", "private", "", 6)])
                db.commit()
            result = search(home)["messages"]
            self.assertEqual([row["id"] for row in result], ["B", "0", "A"])
            self.assertEqual(search(home, "CAFE", "instagram")["messages"], result[-1:])
            self.assertEqual(search(home, "private")["messages"], [])
            self.assertEqual([m["id"] for m in search(home, role="friend")["messages"]], ["D", "C"])
            self.assertEqual(search(home, channel="app", role="friend")["messages"], [])
            with patch.object(tools, "_request") as request:
                tools.search_conversations("turn", "CAFE")
                request.assert_called_once_with(dict(tool="search_conversations", owner_turn="turn",
                                                     query="CAFE", channel="both", limit=8))

    def test_instagram_handoff_defaults_to_app_or_names_a_t3_worker(self):
        import asyncio
        tool = next(t for t in asyncio.run(tools.app.list_tools()) if t.name == "instagram_continue_in_app")
        kind = tool.inputSchema["properties"]["t3_kind"]
        self.assertEqual(kind["default"], "")
        self.assertEqual(set(kind["enum"]), {"", "inbox", "research", "browser", "work_browser", "review", "creative"})
        args = dict(tool=tool.name, owner_turn="ig-turn", message_id="m", brief="Compare classes")
        with patch.object(tools, "_request") as request:
            tools.instagram_continue_in_app("ig-turn", "m", "Compare classes")
            request.assert_called_with(args)
            tools.instagram_continue_in_app("ig-turn", "m", "Compare classes", t3_kind="review")
            request.assert_called_with(dict(args, t3_kind="review"))
            tools.instagram_continue_in_app("ig-turn", "m", "Compare classes", "creative", ["a"], ["b.png"], "instagram")
            request.assert_called_with(dict(args, t3_kind="creative", media_ids=["a"], files=["b.png"], return_to="instagram"))

    def test_delegation_accepts_one_brief_or_one_job(self):
        turn, job = "a" * 32, "c" * 32
        with patch.object(tools, "_request", return_value={"status": "acknowledged", "job": job}) as request:
            for kind in ("inbox", "research", "browser", "work_browser", "review"):
                result = tools.delegate_work(turn, kind, "x" * 700)
                self.assertEqual(result["job"], job)
                request.assert_called_with(dict(tool="delegate_work", owner_turn=turn, kind=kind,
                                                brief="x" * 700, job=""))
            tools.delegate_work(turn, "status", job=job)
            request.assert_called_with(dict(tool="delegate_work", owner_turn=turn, kind="status", brief="", job=job))
            for kind in ("drafts", "status"):
                tools.delegate_work(turn, kind)
                request.assert_called_with(dict(tool="delegate_work", owner_turn=turn, kind=kind, brief="", job=""))
            request.reset_mock()
            for args in (("", "review", "check"), (turn, "review", " "), (turn, "review", "x"*701),
                         (turn, "send", "test"), (turn, "inbox", "check", job), (turn, "status", "again", job),
                         (turn, "drafts", "test"), (turn, "drafts", "", job),
                         (turn, "status", "", "z"*32), (turn, "status", "", job[:-1])):
                self.assertEqual(tools.delegate_work(*args), {"status": "invalid"})
            request.assert_not_called()

    def test_instagram_read_timeout_does_not_suggest_nonexistent_status_call(self):
        with patch("socket.socket") as socket:
            client = socket.return_value.__enter__.return_value
            client.makefile.return_value.__enter__.return_value.readline.side_effect = TimeoutError("private")
            result = tools.instagram_get_media("a"*32, "incoming")
            self.assertEqual(result, {"status": "unavailable"})
            self.assertGreater(client.settimeout.call_args.args[0], 110)
            client.sendall.assert_called_once()

    def test_delegation_timeout_does_not_retry_or_expose_details(self):
        with patch("socket.socket") as socket:
            client = socket.return_value.__enter__.return_value
            client.makefile.return_value.__enter__.return_value.readline.side_effect = TimeoutError("private")
            result = tools.delegate_work("a"*32, "research", "Compare public options")
            self.assertEqual(result["status"], "unconfirmed")
            self.assertNotIn("private", str(result))
            client.settimeout.assert_called_once_with(50)
            client.sendall.assert_called_once()

    def test_standalone_update_or_one_update_with_a_background_assignment(self):
        turn = "a" * 32
        note = "I’m checking the show times. I’ll get back to you shortly."
        with patch.object(tools, "_request", return_value={"status": "acknowledged"}) as request:
            tools.delegate_work(turn, "update", update=note)
            request.assert_called_once_with(dict(tool="delegate_work", owner_turn=turn, kind="update",
                                                 update=note, brief="", job=""))
            for kind in ("inbox", "research", "browser", "work_browser", "review"):
                tools.delegate_work(turn, kind, brief="Find the booking", update=note)
                request.assert_called_with(dict(tool="delegate_work", owner_turn=turn, kind=kind,
                                                update=note, brief="Find the booking", job=""))
            for kind in ("browser", "work_browser"):
                tools.delegate_work(turn, kind, brief="Choose blue", browser_action=True)
                request.assert_called_with(dict(tool="delegate_work", owner_turn=turn, kind=kind,
                                                brief="Choose blue", job="", browser_action=True))
            tools.delegate_work(turn, "research", brief="Compare jobs", update="[WORKING]")
            request.assert_called_with(dict(tool="delegate_work", owner_turn=turn, kind="research",
                                            update="", brief="Compare jobs", job=""))
            request.reset_mock()
            for fields in (dict(), dict(update=note, job="b"*32), dict(update=note, brief="Check"),
                           dict(update=" "),
                           dict(update="I’ll check.\nI’ll get back."), dict(update=note + " " * 180 + "x"),
                           dict(update="[WORKING]")):
                self.assertEqual(tools.delegate_work(turn, "update", **fields), {"status": "invalid"})
            self.assertEqual(tools.delegate_work(turn, "status", job="b"*32, update=note), {"status": "invalid"})
            request.assert_not_called()
            for text in ("I’ll check your job application.", "Looking at https://example.invalid/a now."):
                tools.delegate_work(turn, "update", update=text)
                self.assertEqual(request.call_args.args[0]["update"], text)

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

    def test_linked_add_and_track_persist_completion_across_tool_calls(self):
        import time
        with tempfile.TemporaryDirectory() as tmp, patch.object(tools, "HOME", Path(tmp)):
            folder = Path(tmp) / ".hermes/platforms/dots"
            folder.mkdir(parents=True)
            db = sqlite3.connect(folder / "history.db")
            self.addCleanup(db.close)
            init(db)
            db.execute("CREATE TABLE events(seq INTEGER PRIMARY KEY,chat TEXT,data TEXT)")
            entry = dict(role="user", type="message", text="Packed", ts=int(time.time()*1000))
            db.execute("INSERT INTO events VALUES(1,'owner',?)", (json.dumps(entry),))
            db.commit()
            link = dict(task_list="list1",task_id="pack")
            task = dict(id="pack",etag="v1",status="needsAction")
            with patch("heartbeat.google", return_value={"task":task}) as google:
                one = tools.phone_reminder("add", "Pack", "2099-01-02T12:00", **link)
                two = tools.phone_reminder("track", "Packing", mode="none", **link)
                google.assert_called_with(Path(tmp)/".hermes","tasks","get","list1","pack")
                with self.assertRaises(ValueError):
                    tools.phone_reminder("add", "Daily", "2099-01-02T12:00", repeat="daily", **link)
                with self.assertRaises(ValueError):
                    tools.phone_reminder("add", "Wake", "2099-01-02T12:00", urgent=True, **link)
                with self.assertRaises(ValueError):
                    tools.phone_reminder("add", "Wrong", "2099-01-02T12:00", task_list="list1",task_id="other")
            tools.phone_reminder("done", id=one["id"])
            tools.phone_reminder("track", id=two["id"],state="completed")
            self.assertEqual(db.execute("SELECT list_id,task_id,etag FROM task_links WHERE done IS NOT NULL").fetchall(),
                             [("list1","pack","v1")] * 2)
            self.assertFalse(tools.phone_reminder("list")["tasks"])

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

    def test_immediate_and_location_reply_options(self):
        choices = dict(question="Have the keys?", options=["Yes", "Not yet"])
        with patch.object(tools, "_request", return_value={"status": "sent"}) as request:
            for changes in [dict(urgent=True), dict(repeat="daily")]:
                with self.assertRaises(ValueError):
                    tools.phone_reminder("add", "Keys", "now", **changes)
            with self.assertRaises(ValueError):
                tools.phone_reminder("later", id="old", at="now")
            request.assert_not_called()
            result = tools.phone_reminder("add", "Keys", "now", description="Top shelf", **choices)
            self.assertEqual(result["status"], "sent")
            request.assert_called_once_with(dict(tool="remind_now", title="Keys", description="Top shelf", **choices))
            tools.location_reminder("add", "home", "Keys", **choices)
            self.assertEqual(request.call_args.args[0]["checkin"], tools.checkin(**choices))
            self.assertFalse(request.call_args.args[0]["urgent"])

    def test_wake_hold_and_early_release_survive_separate_tool_calls(self):
        from reminders import stamp
        now = stamp("2030-02-01T07:00")
        with tempfile.TemporaryDirectory() as tmp, patch.object(tools, "HOME", Path(tmp)), patch("time.time", return_value=now):
            folder = Path(tmp) / ".hermes/platforms/dots"
            folder.mkdir(parents=True)
            db = sqlite3.connect(folder / "history.db")
            init(db)
            db.commit()
            db.close()
            with self.assertRaises(ValueError):
                tools.phone_reminder("add", "Wake", "now", wake_up=True)
            alarm = tools.phone_reminder("add", "Wake", "2030-02-01T09:00", urgent=True, wake_up=True, sleep_from="now")
            self.assertTrue(alarm["wake_up"])
            self.assertEqual(stamp(alarm["sleep_from"]), now)
            alert = tools.phone_reminder("add", "Keys", "2030-02-01T08:00")
            self.assertEqual(stamp(alert["postponed_until"]), stamp(alarm["at"])+300)
            train = tools.phone_reminder("add", "Train", "2030-02-01T08:00", priority=2)
            self.assertEqual(train["priority"], 2)
            self.assertEqual(train["postponed_until"], alert["postponed_until"])
            tools.phone_reminder("cancel", id=train["id"])
            self.assertEqual(tools.phone_reminder("awake"), {"updated":1})
            current = {t["id"]: t for t in tools.phone_reminder("list")["tasks"]}
            self.assertTrue(current[alarm["id"]]["wake_released"])
            self.assertNotIn("postponed_until", current[alert["id"]])


class TicketSourcesTest(unittest.TestCase):
    pdf = b"%PDF-1.7\nsynthetic\n%%EOF\n"
    jpeg = b"\xff\xd8\xff\xe0synthetic\xff\xd9"
    png = (b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDRsynthetic"
           b"\x00\x00\x00\x00IEND\xaeB\x60\x82")

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        home = Path(tmp.name)
        self.profile = home / ".hermes"
        self.profile.mkdir()
        self.enterContext(patch.object(tools, "HOME", home))
        self.enterContext(patch.dict(os.environ, {"MENAKA_GOOGLE_ACCOUNT": "owner@example.invalid"}))
        self.run_cli = self.enterContext(patch.object(subprocess, "run"))

    def gmail(self, data, mime, size=None, mailbox="", account="owner@example.invalid"):
        part = {"attachmentId": "part_2-A", "mimeType": mime, "size": len(data) if size is None else size}

        def read(args, **kwargs):
            self.assertEqual(args[:5], [tools._READER / "gog", "--account", account,
                                        "--no-input", "--json"])
            self.assertIn("--readonly", args)
            self.assertIn("--use-indexed-attachment-ids=false", args)
            self.assertEqual(kwargs["stderr"], subprocess.DEVNULL)
            self.assertTrue(kwargs["check"])
            if "get" in args:
                self.assertIn("--select=attachments", args)
                self.assertEqual(args[args.index("get")+1], "abcd")
                reply = {"attachments": [dict(part, attachmentId="other", size=1), part]}
            else:
                i = args.index("attachment")
                self.assertEqual(args[i+1:i+3], ["abcd", "part_2-A"])
                target = Path(args[args.index("--out")+1])
                self.assertEqual(target.parent.stat().st_mode & 0o777, 0o700)
                target.write_bytes(data)
                reply = {"path": "/ignored"}
            return subprocess.CompletedProcess(args, 0, json.dumps(reply).encode())

        self.run_cli.side_effect = read
        return tools.ticket_bytes("gmail", "abcd", "part_2-A", mailbox=mailbox)

    def test_gmail_reads_exact_part_and_cleans_private_download(self):
        self.assertEqual(self.gmail(self.pdf, "application/pdf"), (self.pdf, "application/pdf"))
        self.assertEqual(list(self.profile.iterdir()), [])
        del os.environ["MENAKA_GOOGLE_ACCOUNT"]
        (self.profile / "codex").mkdir()
        (self.profile / "codex/config.toml").write_text(
            '[mcp_servers.menaka_personal.env]\nMENAKA_GOOGLE_ACCOUNT="owner@example.invalid"\n')
        self.assertEqual(self.gmail(self.png, "image/png"), (self.png, "image/png"))

    def test_mailbox_must_match_configured_account_or_top_level_email(self):
        self.gmail(self.pdf, "application/pdf", mailbox="OWNER@example.invalid")
        state = tools.HOME / "Work/work-compass/state.json"
        state.parent.mkdir(parents=True)
        state.write_text(json.dumps({"Work@example.invalid": {}, "settings": {"hidden@example.invalid": {}}}))
        self.gmail(self.pdf, "application/pdf", mailbox="work@EXAMPLE.invalid", account="Work@example.invalid")
        self.run_cli.reset_mock()
        for mailbox in ["auto", "settings", "unknown@example.invalid", "hidden@example.invalid",
                        "Work@example.invalid ", "--account", "work"]:
            with self.assertRaises(ValueError):
                tools.ticket_bytes("gmail", "abcd", "part_2-A", mailbox)
        with self.assertRaises(ValueError):
            tools.ticket_bytes("whatsapp", "A1B2", "123@lid", "Work@example.invalid")
        state.write_text('["Work@example.invalid"]')
        with self.assertRaises(ValueError):
            tools.ticket_bytes("gmail", "abcd", "part_2-A", "Work@example.invalid")
        self.run_cli.assert_not_called()

    def test_gmail_rejects_unsupported_or_oversized_parts_before_download(self):
        for mime, size in [("text/html", 15), ("application/pdf", 8 * 1024 * 1024 + 1)]:
            with self.assertRaises(ValueError):
                self.gmail(self.pdf, mime, size)
            self.assertEqual(self.run_cli.call_count, 1)
            self.run_cli.reset_mock()

    def test_gmail_rejects_mismatched_signatures_sizes_and_truncation(self):
        for data, mime, size in [(self.pdf, "image/jpeg", None), (self.pdf, "application/pdf", 3),
                                 (self.png[:-1], "image/png", None), (self.pdf[:-6], "application/pdf", None)]:
            with self.assertRaises(ValueError):
                self.gmail(data, mime, size)
            self.assertEqual(list(self.profile.iterdir()), [])

    def test_whatsapp_matches_chat_and_message_and_never_follows_paths(self):
        chat, message = "123-456@g.us", "A1B2"
        media = dict(chat=chat, id=message, bytes=len(self.jpeg), mime_type="image/jpeg", read_only=True)
        def read(args, **kwargs):
            self.assertEqual(args[:4], [tools._READER / "wacli", "--json", "media", "download"])
            self.assertIn("--read-only", args)
            self.assertNotIn("--retry-on-phone", args)
            self.assertEqual(args[args.index("--chat")+1], chat)
            self.assertEqual(args[args.index("--id")+1], message)
            self.assertEqual(args[args.index("--max-size-mb")+1], "8")
            target = Path(args[args.index("--output")+1])
            if media.get("symlink"):
                target.symlink_to(self.profile / "elsewhere")
            else:
                target.write_bytes(self.jpeg)
            return subprocess.CompletedProcess(args, 0, json.dumps({"success": True, "data": media}).encode())
        self.run_cli.side_effect = read
        self.assertEqual(tools.ticket_bytes("whatsapp", message, chat), (self.jpeg, "image/jpeg"))
        self.assertEqual(list(self.profile.iterdir()), [])
        (self.profile / "elsewhere").write_bytes(self.jpeg)
        for changes in (dict(chat="123@lid"), dict(id="unrelated"), dict(read_only=False), dict(symlink=True)):
            with patch.dict(media, changes), self.assertRaises(ValueError):
                tools.ticket_bytes("whatsapp", message, chat)
        self.assertEqual(list(self.profile.iterdir()), [self.profile / "elsewhere"])

    def test_invalid_references_never_reach_cli_and_errors_redact_arguments(self):
        for params in [("gmail", "abc", "--out"), ("gmail", "../file", "part"),
                       ("whatsapp", "https://example.invalid", "123@lid"),
                       ("whatsapp", "ABC", "/path"), ("file", "abc", "part")]:
            with self.assertRaises(ValueError):
                tools.ticket_bytes(*params)
        self.run_cli.assert_not_called()
        self.run_cli.side_effect = subprocess.TimeoutExpired(["private"], timeout=2)
        with self.assertRaisesRegex(ValueError, "^Ticket unavailable or invalid\\.$") as err:
            tools.ticket_bytes("gmail", "abcd", "part")
        self.assertIsNone(err.exception.__context__)
        self.assertEqual(list(self.profile.iterdir()), [])

    def test_ticket_socket_sends_one_header_then_original_bytes(self):
        begins = "2030-05-01T16:00:00+05:30"
        with patch.object(tools, "ticket_bytes", return_value=(self.pdf, "application/pdf")) as fetch, \
                patch("socket.socket") as socket:
            client = socket.return_value.__enter__.return_value
            stream = client.makefile.return_value.__enter__.return_value
            stream.readline.return_value = b'{"status":"presented"}\n'
            result = tools.present_ticket("gmail", "abcd", "part_2-A", "Show", begins, venue="Hall",
                                          section="Main", seats="12", mailbox="owner@example.invalid",
                                          owner_turn="current")
            fetch.assert_called_once_with("gmail", "abcd", "part_2-A", "owner@example.invalid")
            self.assertEqual(result, {"status": "presented"})
            header, body = [c.args[0] for c in client.sendall.call_args_list]
            self.assertTrue(header.endswith(b"\n"))
            self.assertEqual(json.loads(header), dict(tool="present_ticket", owner_turn="current",
                mime="application/pdf", size=len(self.pdf), chat_file="", title="Show", starts_at=begins,
                venue="Hall", section="Main", seats="12"))
            self.assertEqual(body, self.pdf)

    def test_ticket_display_metadata_stays_with_the_original(self):
        with patch.object(tools, "_request", return_value={"status": "presented"}) as request:
            tools.present_ticket("chat", "b"*32, "", "Music", "2030-05-01T16:00:00+05:30",
                                 owner_turn="current", illustration="music", row="G", gates_open="3 pm")
        data, payload = request.call_args.args
        self.assertEqual(payload, b"")
        self.assertEqual(data["chat_file"], "b"*32)
        self.assertEqual((data["illustration"], data["row"], data["gates_open"]), ("music", "G", "3 pm"))

    def test_private_chat_ref_needs_no_file_read_and_never_retries(self):
        event = "a" * 32
        with patch("socket.socket") as socket:
            client = socket.return_value.__enter__.return_value
            client.makefile.return_value.__enter__.return_value.readline.side_effect = TimeoutError("private")
            result = tools.present_ticket("chat", event, "", "Show", "2030-05-01T16:00:00+05:30",
                                          owner_turn="current")
            self.assertIn("Do not retry", result["error"])
            self.assertNotIn("private", result["error"])
            socket.assert_called_once()
            client.sendall.assert_called_once()
            header = json.loads(client.sendall.call_args.args[0])
            self.assertEqual((header["chat_file"], header["size"], header["mime"]), (event, 0, ""))
        self.run_cli.assert_not_called()

    def test_ticket_requires_current_turn_and_exact_source_before_download(self):
        with patch.object(tools, "_request") as request:
            for source, message, part, turn in [
                ("gmail", "abcd", "part", ""), ("whatsapp", "A1", "123@lid", "  "),
                ("chat", "/tmp/example.pdf", "", "current"), ("chat", "a"*32, "part", "current"),
                ("file", "a"*32, "", "current")]:
                result = tools.present_ticket(source, message, part, "Show", "2030-05-01T16:00:00+05:30",
                                              owner_turn=turn)
                self.assertIn("error", result)
            request.assert_not_called()
        self.run_cli.assert_not_called()
