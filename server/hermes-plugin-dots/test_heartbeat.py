from datetime import datetime
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch
from types import SimpleNamespace
from pathlib import Path
import sqlite3
import tempfile

from . import heartbeat as h, reminder_voice, reminders, commitments
from .reminders import init


class Check(IsolatedAsyncioTestCase):
    def setUp(self):
        self.now = datetime(2030, 1, 1, 10, tzinfo=h.IST)
        self.mail = {"gmail": [(False, "t", "Email")]}
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        init(self.db)
        self.r = SimpleNamespace(hist=SimpleNamespace(seq=1, page=lambda *a: ([], False)),
                                 a=SimpleNamespace(send=AsyncMock()), db=self.db,
                                 busy=lambda: False, home=Path("test"))

    def test_scheduled_work_does_not_query_provider_usage(self):
        with patch.object(h.subprocess, "run") as command:
            self.assertTrue(h.allowed())
            command.assert_not_called()

    def test_quiet_hours(self):
        for hour in (0, 7, 22, 23):
            self.assertIsNone(h.choose(self.mail, self.now.replace(hour=hour), set(), True))
        for hour in (8, 12, 21):
            self.assertIsNotNone(h.choose(self.mail, self.now.replace(hour=hour), set(), True))
        self.assertIsNone(h.choose(self.mail, self.now, {"t"}, True))
        self.assertIsNone(h.choose(self.mail, self.now, set(), False))

    def test_urgent_only(self):
        now = self.now.replace(hour=23)
        data = {"calendar": [(now.timestamp()-1, "old", "expired"),
                             (now.timestamp()+600, "new", "meeting")]}
        self.assertEqual(h.choose(data, now, set(), False), ("new", "meeting", True))
        self.assertIsNone(h.choose({"whatsapp": [(False,"x","casual")]}, now, set(), True))

    @patch.object(h, "allowed", return_value=False)
    @patch.object(h, "collect")
    async def test_guard(self, collect, guard):
        await h.tick(self.r)
        collect.assert_not_called()
        self.r.a.send.assert_not_awaited()

    @patch.object(h, "allowed", return_value=True)
    @patch.object(h, "collect", return_value={"whatsapp":[(True,"id","check")]})
    async def test_notify_once(self, collect, guard):
        await h.tick(self.r)
        await h.tick(self.r)
        self.r.a.send.assert_awaited_once_with("owner", "check")

    def setup_planner(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.r.home = Path(tmp.name)
        (self.r.home / "config.yaml").write_text("model: {default: test}")
        self.r.wake = Mock()

    @patch.object(reminder_voice, "isolated_reply", return_value="{}")
    async def test_routine_context_is_ephemeral_and_source_is_paced(self, reply):
        self.setup_planner()
        now = self.now.timestamp()
        access = object()
        summary = dict(window_days=30, weekday={"places": {"leave_home": {"days": 4, "typical_time": "10:30"}}},
                       battery_now={"percent": 12, "charging": False})
        bridge = self.r.a.places = SimpleNamespace(routine_consent=Mock(return_value=None),
            call=AsyncMock(return_value={"routines": summary}))
        await h.plan(self.r, {}, [], now)
        bridge.call.assert_not_awaited()
        self.assertNotIn("routines", h.json.loads(reply.call_args.args[1]))
        bridge.routine_consent.return_value = access
        src = "routine:2030-01-01"
        reply.return_value = h.json.dumps([dict(source=src, title="Pack the charger", at="2030-01-01T10:05")])
        await h.plan(self.r, {}, [], now)
        payload = h.json.loads(reply.call_args.args[1])
        self.assertEqual(payload["routines"], summary)
        self.assertIn(src, payload["sources"])
        self.assertNotIn(src, payload["can_prepare"])
        self.assertEqual(self.db.execute("SELECT source FROM planned").fetchall(), [(src,)])
        self.assertNotIn("typical_time", "".join(self.db.iterdump()))
        await h.plan(self.r, {}, [], now)
        self.assertNotIn(src, h.json.loads(reply.call_args.args[1])["sources"])
        bridge.call.side_effect = TimeoutError
        await h.plan(self.r, {}, [], now)
        self.assertNotIn("routines", h.json.loads(reply.call_args.args[1]))

    @patch.object(reminder_voice, "isolated_reply", return_value="{}")
    async def test_timing_coarse_only_live_revocable_and_no_sleep_history(self, reply):
        self.setup_planner()
        token = object()
        bridge = self.r.a.places = SimpleNamespace(routine_consent=lambda: None, phone_consent=Mock(return_value=token),
            call=AsyncMock(return_value={"activity":{"state":"walking"}, "call_state":{"state":"busy","number":"private"},
                "sleep":{"state":"asleep","last_sleep_start":"private"}, "notifications":{"active":["private"]}}))
        messages = [dict(id="r", type="message", role="user", ts=int(self.now.timestamp()-3600)*1000,
                         text="Remind me later", seq=1)]
        await h.plan(self.r, {"calendar":[]}, messages, self.now.timestamp())
        payload = h.json.loads(reply.call_args.args[1])
        self.assertEqual(set(bridge.call.call_args.args[0]["sections"]), {"activity","call_state","sleep"})
        self.assertEqual(payload["phone_now"], dict(activity="walking", call_state="busy", sleep="asleep"))
        self.assertNotIn("private", str(payload["phone_now"]))
        self.assertFalse(payload["can_nudge"])
        self.assertNotIn("note_context", payload)
        self.assertNotIn("walking", "".join(self.db.iterdump()))
        reply.reset_mock()
        bridge.phone_consent.side_effect = [token, None]
        await h.plan(self.r, {}, [], self.now.timestamp())
        reply.assert_not_called()

    def test_short_keys_never_replace_evidence_or_human_text(self):
        chat, task, mail = [kind + ":" + h.key(kind) for kind in ("chat", "task", "gmail")]
        evidence = [["tomorrow", chat, task], ["today", "Menaka", "chat:1"]]
        data = dict(sources={chat: "see lookback", task: [chat, ""]}, ready={task: "title"},
                    context_only={}, worker_results={}, work_review_unlisted={}, inbox={mail: "Hi"},
                    held_questions={mail: "Reply?"}, lookback=evidence, can_delegate=[chat],
                    can_prepare=[task, chat, mail], can_catch_up=[chat], update_sources=[chat])
        compact, originals = h._planner_input(**data)
        self.assertLess(len(h.json.dumps(compact)), len(h.json.dumps(data)))
        self.assertEqual(compact["lookback"][0][2], task)
        self.assertEqual(compact["lookback"][1], evidence[1])
        t, c, m = compact["can_prepare"]
        self.assertEqual(compact["sources"][t][0], chat)
        self.assertIn(m, compact["held_questions"])
        self.assertEqual(compact["lookback"][0][1], c)
        self.assertEqual(compact["update_sources"], [c])
        self.assertEqual(compact["can_catch_up"], [c])
        self.assertEqual(originals, {t:task, c:chat, m:mail})
        raw = dict(delegate=[c], retire=[t], drop_questions=[m], prepare=dict(source=t, body=t),
                   decision=dict(source=m, question=c), updates=[dict(source=c, id=t)],
                   reminders=[dict(source=t, title=m)], catch_up=dict(source="chat:999"))
        self.assertEqual(h._planner_output(h.json.dumps(raw), originals),
            dict(delegate=[chat], retire=[task], drop_questions=[mail], prepare=dict(source=task, body=t),
                 decision=dict(source=mail, question=c), updates=[dict(source=chat, id=t)],
                 reminders=[dict(source=task, title=m)], catch_up=dict(source="chat:999")))
        self.assertEqual(h._planner_output(h.json.dumps(dict(delegate=c)), originals)["delegate"], chat)
        self.assertEqual(data["lookback"][0][1], chat)

    @patch.object(reminder_voice, "isolated_reply")
    async def test_delayed_incomplete_result_can_report_once_without_chat_content(self, reply):
        from . import messaging_diagnostics
        self.setup_planner()
        now = self.now.timestamp()
        recent = [dict(role="user", id="first", text="Check the public page", ts=(now-600)*1000),
                  dict(role="user", id="second", text="Another topic", ts=(now-500)*1000),
                  dict(role="agent", work_result=True, reply_to="first", text="Missing link", ts=now*1000)]
        def choose(prompt, payload, *args, **kwargs):
            data = h.json.loads(payload)
            source = data["lookback"][0][1]
            self.assertEqual(data["lookup_replies"], {source: "Missing link"})
            return h.json.dumps(dict(repair=source))
        reply.side_effect = choose
        with patch.object(messaging_diagnostics, "report") as report:
            await h.plan(self.r, {}, recent, now)
            await h.plan(self.r, {}, recent, now)
            report.assert_called_once_with("lookup_handoff")
        self.r.a.send.assert_not_awaited()

    @patch.object(reminder_voice, "isolated_reply", return_value='{"repair":"instagram_download"}')
    async def test_busy_report_keeps_recurring_instagram_failure(self, reply):
        from . import messaging_diagnostics as diagnostics
        self.setup_planner()
        counts = diagnostics.instagram_failures
        with patch.dict(counts, {"instagram_download": 2}, clear=True), patch.object(
                diagnostics, "report", side_effect=[False, True]) as report:
            await h.plan(self.r, {}, [], self.now.timestamp())
            self.assertEqual(counts["instagram_download"], 2)
            await h.plan(self.r, {}, [], self.now.timestamp())
            self.assertNotIn("instagram_download", counts)
            self.assertEqual(report.call_count, 2)

    @patch.object(reminder_voice, "isolated_reply", return_value='{"repair":"instagram_download"}')
    async def test_repair_only_for_outstanding_repeated_failures(self, reply):
        from . import messaging_diagnostics as diagnostics
        self.setup_planner()
        counts = diagnostics.instagram_failures
        with patch.dict(counts, clear=True), patch.object(diagnostics, "report") as report:
            for count in (1, 2, 0):
                counts["instagram_download"] = count
                await h.plan(self.r, {}, [], self.now.timestamp())
                payload = h.json.loads(reply.call_args.args[1])
                self.assertEqual("recurring_failures" in payload, count == 2)
            report.assert_called_once_with("instagram_download")
            self.r.a.send.assert_not_awaited()

    @patch.object(reminder_voice, "isolated_reply")
    async def test_quiet_memory_review(self, reply):
        from . import topic_memory
        self.setup_planner()
        now = self.now.timestamp()
        with h.closing(sqlite3.connect(self.r.home / "instagram.db")) as db:
            db.execute("CREATE TABLE messages(id,ts,role,direction,text,url)")
            db.executemany("INSERT INTO messages VALUES(?,?,?,'in',?,'')",
                           [("1", now, "owner", "text\nI like tea"), ("2", now, "friend", "Coffee")])
            db.commit()
        recent = [dict(role="user", text="Ira is my editor", id="a", ts=now*1000)]
        def choose(prompt, payload, *args, **kwargs):
            data = h.json.loads(payload)
            self.assertEqual(list(data["instagram"].values()), ["text\nI like tea"])
            app, ig = data["memory_sources"]
            source, path, line = (app, "people/ira.md", "Ira is my editor") if reply.call_count == 1 else (
                ig, "instagram/tea.md", "Likes tea")
            return h.json.dumps(dict(remember=dict(source=source, path=path, line=line)))
        reply.side_effect = choose
        for _ in range(3):
            await h.plan(self.r, {}, recent, now)
        self.assertEqual(topic_memory.snapshot(self.r.home), {
            "people/ira.md": ["Ira is my editor"], "instagram/tea.md": ["Likes tea"]})
        self.r.a.send.assert_not_awaited()

    @patch.object(reminder_voice, "isolated_reply")
    async def test_only_original_ids_reach_storage(self, reply):
        self.setup_planner()
        def choose(prompt, payload, model, auth, **options):
            row = h.json.loads(payload)
            ref = row["lookback"][0][1]
            self.assertIn(ref, row["sources"])
            self.assertLess(len(ref), 16)
            return h.json.dumps([dict(source=ref, title="Call", at="2030-01-01T12:00")])
        reply.side_effect = choose
        now = self.now.timestamp()
        recent = [dict(role="user", text="Call", id="msg", ts=now*1000)]
        await h.plan(self.r, {}, recent, now)
        self.assertEqual(self.db.execute("SELECT source FROM planned").fetchall(), [("chat:"+h.key("msg"),)])

    @patch.object(h, "allowed", return_value=True)
    @patch.object(reminder_voice, "isolated_reply")
    async def test_urgent_inbox_bypasses_planner(self, reply, guard):
        self.setup_planner()
        tasks = [dict(status="needsAction", id=str(i), title=str(i)) for i in range(60)]
        now = self.now.timestamp()
        recent = [dict(type="message", role="user", text="Call", id="msg", ts=now*1000)]
        self.r.hist.page = lambda *args: (recent, False)
        results = {"tasks":tasks, "gmail":[(True,"e","Email")], "whatsapp":[(True,"w","WhatsApp")]}
        reply.return_value = '[{"source":"gmail:e","title":"Later","at":"2030-01-01T12:00"}]'
        with patch.object(h.time, "time", return_value=now), patch.object(h, "collect", return_value=results):
            await h.tick(self.r)
            reply.assert_not_called()
            await h.tick(self.r)
        payload = h.json.loads(reply.call_args.args[1])
        sources = payload["sources"]
        self.assertIn(payload["lookback"][0][1], sources)
        self.assertNotIn(h.key("msg"), reply.call_args.args[1])
        self.assertNotIn("gmail:e", sources)
        self.assertNotIn("whatsapp:w", sources)
        self.assertFalse(self.db.execute("SELECT * FROM planned").fetchall())
        self.r.a.send.assert_awaited_once_with("owner", "WhatsApp\nEmail")

    @patch.object(reminder_voice, "isolated_reply")
    async def test_failed_insert_releases_planned_source(self, reply):
        self.setup_planner()
        self.db.isolation_level = None
        self.db.execute("CREATE TRIGGER fail BEFORE INSERT ON tasks BEGIN SELECT RAISE(ABORT,'test'); END")
        recent = [dict(role="user", text="Call", id="msg", ts=self.now.timestamp()*1000)]
        reply.return_value = h.json.dumps([dict(source="chat:"+h.key("msg"), title="Call", at="2030-01-01T12:00")])
        with self.assertRaises(sqlite3.IntegrityError):
            await h.plan(self.r, {}, recent, self.now.timestamp())
        self.assertFalse(self.db.in_transaction)
        self.assertFalse(self.db.execute("SELECT * FROM planned").fetchall())
        self.r.wake.set.assert_not_called()

    @patch.object(h, "allowed", return_value=True)
    async def test_conversation_changed(self, guard):
        def changed(*args):
            self.r.hist.seq += 1
            return {"whatsapp":[(True,"id","check")]}
        with patch.object(h, "collect", changed):
            await h.tick(self.r)
        self.r.a.send.assert_not_awaited()

    @patch.object(h, "read", side_effect=TimeoutError)
    def test_source_failure(self, read):
        def calendar(*args): raise TimeoutError()
        def tasks(*args): return [1]
        def delegated(*args): return []
        def whatsapp(*args): return []
        with patch.multiple(h, calendar=calendar, tasks=tasks, delegated=delegated, whatsapp=whatsapp):
            with tempfile.TemporaryDirectory() as tmp:
                self.assertEqual(h.collect(Path(tmp),self.now), {"tasks":[1],"delegated":[]})

    @patch.object(h, "google")
    def test_tasks(self, google):
        google.return_value = {"tasks":[dict(id=str(i),title="🟢 Call mum",due=d,status=s)
              for i,(d,s) in enumerate([("2029-12-30","completed"),("2029-12-31","needsAction"),
                                         ("2030-01-02","needsAction"),("","needsAction")])]}
        self.assertEqual(h.tasks(None,self.now),[{**row,"list":"@default"} for row in google.return_value["tasks"]])

        self.assertIn("--show-completed", google.call_args.args)
        self.assertIn("--show-hidden", google.call_args.args)

    @staticmethod
    def task(ident="t1", **extra):
        return {**dict(id=ident, list="L", etag="v1", title="🟢 Pack for "+ident, due="2029-12-30T00:00:00Z",
                       notes="Fictional", status="needsAction"), **extra}

    def linked(self, ident="r1", **extra):
        row = self.task(**extra)
        self.db.execute("INSERT INTO tasks(id,title,due,next,batch) VALUES(?,'Pack',1893500000,1893500000,?)",
                        (ident, "batch-"+ident))
        commitments.link_task(self.db, ident, row)
        return row

    @patch.object(reminder_voice, "isolated_reply")
    async def test_stale_suggestions_never_complete_or_remove(self, reply):
        self.setup_planner()
        row = self.linked()
        reply.return_value = h.json.dumps(dict(remove=[dict(source=src, reason="The trip is over.")
                                    for src in [h.task_source(row), "reminder:r1"]]))
        with patch.object(h, "read") as read:
            await h.plan(self.r, {"tasks": [row]}, [], int(self.now.timestamp()))
            read.assert_not_called()
        self.assertEqual(self.db.execute("SELECT id FROM tasks").fetchall(), [("r1",)])
        self.assertEqual(self.db.execute("SELECT * FROM chat_actions").fetchall(), [])

    async def test_hidden_completion_clears_prior_plan_and_checks_even_while_busy(self):
        now = int(self.now.timestamp())
        row = self.task(status="completed", hidden=True)
        self.db.execute("INSERT INTO planned VALUES(?,'r1',0)", (h.task_source(row),))
        self.db.execute("INSERT INTO tasks(id,title,due,next) VALUES('r1','Pack',?,?)", (now,now))
        commitments.handed_off(self.db, "r1", "Pack", now, True)
        self.r.busy = lambda: True
        with patch.object(h, "collect", return_value={"tasks": [row]}), patch.object(h, "read") as read:
            await h.tick(self.r)
            read.assert_not_called()
        self.assertEqual(self.db.execute("SELECT state FROM commitments").fetchall(), [("completed",)])
        for table in ("tasks","planned","followups","task_links","chat_actions"):
            self.assertFalse(self.db.execute("SELECT * FROM " + table).fetchall(), table)

    async def test_open_missing_deleted_or_different_list_never_close(self):
        row = self.linked()
        for rows in ([], [row], [dict(row,status="completed",deleted=True)], [dict(row,list="B",status="completed")]):
            await h.sync_tasks(self.r, rows, 10)
        self.assertEqual(self.db.execute("SELECT id FROM tasks").fetchall(), [("r1",)])

    async def test_cancellation_snooze_and_alarm_stop_never_complete(self):
        row = self.linked()
        self.assertTrue(reminders.respond(self.db, "batch-r1", "later", 10))
        with patch.object(h, "close_task") as write:
            await h.sync_tasks(self.r, [row], 20)
            reminders.manage(self.db, dict(action="cancel",id="r1"))
            self.assertTrue(reminders.respond(self.db, "alarm-other-123", "done", 20))
            await h.sync_tasks(self.r, [row], 30)
            write.assert_not_called()
        self.assertFalse(self.db.execute("SELECT * FROM task_links").fetchall())

    async def test_phone_done_and_tool_done_write_once_and_read_back_after_timeout(self):
        now = int(self.now.timestamp())
        row = self.linked()
        self.linked("r2")
        self.assertTrue(reminders.respond(self.db, "batch-r1", "done", now))
        self.assertEqual(reminders.manage(self.db, dict(action="done", id="r2")), {"updated":1})
        writes = []
        def read(tool, *args):
            self.assertEqual(args[-2:], ("L", "t1"))
            if "done" in args:
                self.assertLess(args.index("--results-only"), args.index("tasks"))
                writes.append(args[-1])
                raise h.subprocess.TimeoutExpired("gog", 40)
            self.assertIn("--readonly", args)
            return {"task": dict(row, status="completed" if writes else "needsAction")}
        with patch.object(h, "read", side_effect=read), patch.object(h, "google_account", return_value="a"):
            await h.sync_tasks(self.r, [row], now)
            await h.sync_tasks(self.r, [self.task()], now+1)  # reopened
        self.assertEqual(writes, ["t1"])
        self.assertEqual(row["status"], "completed")
        self.assertFalse(self.db.execute("SELECT * FROM task_links").fetchall())
        self.assertEqual(self.db.execute("SELECT count(*) FROM chat_actions").fetchone()[0], 2)

    async def test_unconfirmed_retries_only_the_same_open_revision(self):
        row = self.linked()
        reminders.respond(self.db, "batch-r1", "done", 10)
        with patch.object(h, "close_task", side_effect=[TimeoutError, False, True]) as write:
            await h.sync_tasks(self.r, [row], 20)
            init(self.db)
            await h.sync_tasks(self.r, [row], 21)
            self.assertEqual(self.db.execute("SELECT done FROM task_links").fetchone(), (10,))
            await h.sync_tasks(self.r, [row], 22)
            self.assertEqual(write.call_count, 3)
        self.assertFalse(self.db.execute("SELECT * FROM task_links").fetchall())

    async def test_changed_reopened_assigned_or_parent_is_not_completed(self):
        row = self.linked()
        reminders.respond(self.db, "batch-r1", "done", 10)
        with patch.object(h, "read") as write:
            await h.sync_tasks(self.r, [dict(row, assignmentInfo={"surfaceType":"DOCUMENT"})], 11)
            await h.sync_tasks(self.r, [row, self.task("child",parent="t1")], 12)
            with patch.object(h, "google", return_value={"task":dict(row,etag="v2")}):
                await h.sync_tasks(self.r, [row], 13)
            await h.sync_tasks(self.r, [dict(row,etag="v3")], 14)
            write.assert_not_called()
        self.assertFalse(self.db.execute("SELECT * FROM task_links").fetchall())

    @patch.object(h, "read")
    def test_delegated_only(self, read):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            self.assertEqual(h.delegated(root,self.now), [])
            read.assert_not_called()
            (root/"heartbeat-threads").mkdir()
            (root/"heartbeat-threads"/".git").mkdir()
            (root/"heartbeat-threads"/"unrelated").touch()
            (root/"heartbeat-threads"/str(h.uuid.uuid4())).touch()
            read.return_value = {"thread":{"title":"Research","waitingForInput":True}}
            self.assertIn("needs your input",h.delegated(root,datetime.now(h.IST))[0][2])
            ident = "mcp:" + str(h.uuid.uuid4())
            (root/"heartbeat-threads"/ident).touch()
            self.assertEqual(len(h.delegated(root, datetime.now(h.IST))), 2)
            read.assert_any_call(h.T3, "thread", "show", ident, "--messages", "1", "--json")

    @patch.object(h, "gmail", side_effect=TimeoutError)
    @patch.object(h, "whatsapp", return_value=[("w", "Nina", ["private"])])
    @patch.object(h, "read", return_value={"thread":{"status":"completed","latestRunId":"a"},
                                        "messages":[{"role":"assistant","runId":"a"}]})
    def test_handoff(self, read, wa, gmail):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            db = h.handoff(home)
            self.addCleanup(db.close)
            result = h.prepare(home, db, self.now)
            stamp = int(self.now.timestamp())
            token = result["token"]
            self.assertNotIn("private", str(db.execute("SELECT * FROM batch").fetchall()))
            with self.assertRaises(ValueError):
                h.publish(db, token, "0:reply,send a message", stamp)
            h.publish(db, token, "!0:change", stamp)
            self.assertEqual(dict(db.execute("SELECT * FROM checks")), {"WhatsApp":stamp})
            with self.assertRaises(ValueError):
                h.publish(db, token, "!0:change", stamp)
            with patch.multiple(h, outlook=Mock(return_value=[]), calendar=Mock(__name__="calendar", return_value=[]), tasks=Mock(__name__="tasks", return_value=[]),
                                delegated=Mock(__name__="delegated", return_value=[])):
                self.assertEqual(h.collect(home, self.now)["whatsapp"],
                                 [(True,"w","WhatsApp from Nina mentions a change of plans.")])
            with patch.object(h, "handoff", wraps=h.handoff) as details:
                h.check_inbox_thread(home, self.now)
                details.assert_not_called()
                read.return_value["thread"]["latestRunId"] = "b"
                self.assertEqual(h.check_inbox_thread(home, self.now), {})
                read.return_value["messages"][0]["runId"] = "b"
                h.check_inbox_thread(home, self.now)
                details.assert_called_once()
            wa.assert_called_once()
            gmail.assert_called_once()
            self.assertEqual(h.review([], "SKIP"), [])

    @patch.object(h, "allowed", return_value=True)
    @patch.object(h, "collect", return_value={"gmail":[(False,"e","Email")],
                                             "whatsapp":[(False,"w","WhatsApp")]})
    async def test_overnight_batch_and_dedup(self, collect, guard):
        start = int(self.now.replace(hour=6).timestamp())
        for offset in [0, 7200, 14400]:
            with patch.object(h.time, "time", return_value=start + offset):
                await h.tick(self.r)
            if not offset:
                self.r.a.send.assert_not_awaited()
        self.r.a.send.assert_awaited_once_with("owner", "WhatsApp\nEmail")

    def test_email_selection(self):
        self.assertEqual(h.review([["Email","id","Nina"]], "0:change"),
                         [("email",False,"id","Email from Nina mentions a change of plans.")])


class ScheduleTest(IsolatedAsyncioTestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:", isolation_level=None)
        self.addCleanup(self.db.close)
        self.schedule = h.HeartbeatSchedule(self.db)

    async def test_linked_done_syncs_while_planner_sleeps(self):
        init(self.db)
        row = Check.task()
        commitments.link_task(self.db, "r", row)
        commitments.finish(self.db, "r", "completed", 10)
        r = SimpleNamespace(a=SimpleNamespace(heartbeat_schedule=self.schedule),db=self.db,home=None)
        async def timeout(wait, seconds):
            wait.close()
            self.assertEqual(seconds, 30)
            raise h.asyncio.TimeoutError
        with patch.object(self.schedule, "due", side_effect=[h.time.time()+3600, h.asyncio.CancelledError]), \
             patch.object(h.asyncio, "wait_for", side_effect=timeout), \
             patch.object(h, "tasks", return_value=[row]), patch.object(h, "close_task", return_value=True) as close, \
             patch.object(h.asyncio, "sleep") as sleep, patch.object(h, "tick") as tick, self.assertRaises(h.asyncio.CancelledError):
            await h.heartbeat(r)
        close.assert_called_once()
        sleep.assert_not_called()
        tick.assert_not_called()
        self.assertFalse(self.db.execute("SELECT * FROM task_links").fetchall())

    async def test_scheduler_recovers(self):
        reminders = SimpleNamespace(a=SimpleNamespace(heartbeat_schedule=self.schedule))
        with patch.object(self.schedule, "due", side_effect=[sqlite3.OperationalError, 0]), \
             patch.object(h.asyncio, "sleep") as sleep, \
             patch.object(h, "tick", side_effect=h.asyncio.CancelledError), \
             self.assertLogs(h.log, level="ERROR"), self.assertRaises(h.asyncio.CancelledError):
            await h.heartbeat(reminders)
        sleep.assert_awaited_once_with(60)

    def test_sleep_default_upgrade_and_phone_override(self):
        night = datetime(2030, 1, 1, 1, tzinfo=h.IST).timestamp()
        self.db.execute("INSERT INTO heartbeat_clock VALUES(1,?,240)", (night,))
        clock = h.HeartbeatSchedule(self.db)
        self.assertEqual(clock.due(night), night + 180*60)
        clock.decide(180, sleep="awake")
        self.assertEqual(clock.interval(night), 60)
        day = night + 11*3600
        clock.decide(60, sleep="asleep")
        clock.record(day)
        self.assertEqual(h.HeartbeatSchedule(self.db).due(day), day + 180*60)
        clock.decide(30, sleep="awake")
        self.assertEqual(clock.interval(day), 30)
        clock.decide(10, sleep="asleep")
        self.assertEqual(clock.interval(day), 10)

    async def test_wake_plan_overrides_dawn_and_releases_early(self):
        from .reminders import Reminders, manage
        app = SimpleNamespace(_history=SimpleNamespace(_db=self.db), _clients={}, _push=AsyncMock(),
                              followup_hint=Mock(), heartbeat_schedule=self.schedule)
        reminders = Reminders(app, None, Path("test"))
        now = int(datetime(2030, 1, 1, 6, tzinfo=h.IST).timestamp())
        self.schedule.record(now)
        with patch.object(h.time, "time", return_value=now):
            manage(self.db, dict(action="add", title="Wake", urgent=True, wake_up=True, at="2030-01-01T08:30"))
            await reminders.sync()
            self.assertTrue(self.schedule.changed.is_set())
            self.assertEqual(self.schedule.due(now), now + 150*60)
            self.schedule.changed.clear()
            await reminders.sync()
            self.assertFalse(self.schedule.changed.is_set())
            manage(self.db, dict(action="awake"))
            await reminders.sync()
            self.assertTrue(self.schedule.changed.is_set())
            self.assertEqual(self.schedule.due(now), now + 60*60)

    def test_nap_does_not_delay_calendar_or_repeat_a_wake(self):
        now = datetime(2030, 1, 1, 12, tzinfo=h.IST).timestamp()
        self.schedule.record(now)
        self.schedule.sleep_window(now + 4*3600)
        self.assertEqual(self.schedule.due(now), now + 3*3600)
        self.schedule.observe({"calendar": [(now + 1200, "evt", "meeting")]}, now)
        self.assertEqual(self.schedule.due(now), now + 10*60)
        self.schedule.record(now + 4*3600)
        self.assertEqual(self.schedule.due(now + 4*3600), now + 5*3600)

    def test_calendar_accelerates_and_expires(self):
        self.schedule.observe({"calendar": [(2200,"evt","meeting")]}, 100)
        self.assertEqual(self.schedule.interval(100), 10)
        self.assertEqual(h.HeartbeatSchedule(self.db).interval(1400), 5)
        self.assertEqual(self.schedule.interval(2200), 180)

    def test_urgent_message_cannot_prolong_itself(self):
        data = {"whatsapp": [(True, "a", "urgent")]}
        self.schedule.observe(data, 100)
        self.assertEqual(self.schedule.interval(100), 5)
        self.schedule.observe(data, 1301)
        self.assertEqual(self.schedule.interval(1301), 180)

    def test_resolved_and_failed_source(self):
        self.schedule.observe({"delegated": [("needs your input","abc","input")]}, 100)
        self.schedule.observe({}, 150)
        self.assertEqual(self.schedule.interval(151), 10)
        self.schedule.observe({"delegated": []}, 200)
        self.assertEqual(self.schedule.interval(201), 180)

    def test_chat_context(self):
        with patch.object(h.time, "time", return_value=100):
            self.assertIn("error", self.schedule.context("every minute"))
            self.assertEqual(self.schedule.context("awaiting_reply")["interval_minutes"], 10)
            self.assertEqual(self.schedule.context("imminent_deadline")["interval_minutes"], 5)
            self.assertEqual(self.schedule.interval(1400), 10)
            self.assertEqual(self.schedule.interval(1900), 180)
            self.assertEqual(self.schedule.context("resolved")["interval_minutes"], 180)

    def test_model_cadences_restart_and_morning(self):
        day = datetime(2030,1,1,12,tzinfo=h.IST).timestamp()
        self.assertEqual(self.schedule.interval(day),60)
        for minutes in (5,10,30,60,120):
            self.schedule.decide(minutes)
            self.schedule.record(day)
            self.assertEqual(h.HeartbeatSchedule(self.db).due(day), day+minutes*60)
        self.schedule.decide(1)
        self.assertEqual(self.schedule.interval(day),120)
        self.schedule.decide(180)
        dawn = day-6*3600
        self.schedule.record(dawn)
        self.assertEqual(self.schedule.due(dawn), dawn+3600)

    def test_calendar_interrupts_sleep_without_early_alert(self):
        now = datetime(2030,1,1,1,tzinfo=h.IST)
        ts = now.timestamp()
        self.schedule.record(ts)
        data = {"calendar":[(ts+7200,"event","Call")]}
        self.schedule.observe(data,ts)
        self.assertEqual(self.schedule.due(ts), ts+4500)
        self.assertIsNone(h.choose(data,now.replace(hour=0),set(),True))

    def test_inbox_wakes_and_expires(self):
        with patch.object(h.time,"time",return_value=100):
            self.assertEqual(self.schedule.context("urgent_inbox")["interval_minutes"],5)
            self.assertTrue(self.schedule.changed.is_set())
            self.assertEqual(self.schedule.interval(1301),180)

    @patch.object(h, "google")
    def test_quarter_outlook(self, google):
        today = datetime(2030,1,1,tzinfo=h.IST).date()
        google.return_value = {"events":[dict(id=str(i),status="confirmed",summary="Trip",
            start={"date":day}, recurringEventId="trip") for i,day in enumerate(["2030-03-19","2030-03-02"])]}
        h.outlook.cache_clear()
        self.addCleanup(h.outlook.cache_clear)
        self.assertEqual(h.outlook(None,today),[("2030-03-02","Trip",h.key("trip","2030-03-02"))])
        h.outlook(None,today)
        google.assert_called_once()
        self.assertIn("--to=2030-04-02T00:00:00+05:30",google.call_args.args)
