"""Synthetic T3 receipts. No worker launch, private data or network access."""
import json
import sqlite3
import subprocess
import time
from contextlib import nullcontext
from tempfile import TemporaryDirectory
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import delegation as d, heartbeat, initiative


class Delegation(IsolatedAsyncioTestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:", isolation_level=None)
        self.addCleanup(self.db.close)
        d.init(self.db)
        self.places = NS(private_turn=Mock(return_value=True))
        hist = NS(reset_seq=0, get=Mock(return_value=dict(seq=1, role="user", type="message", chat="owner")))
        self.r = NS(db=self.db, a=NS(places=self.places, _working=AsyncMock(return_value=True)),
                    hist=hist, runner=NS(session_store=NS(peek_session_id=Mock(return_value="owner-session"))))
        self.args = dict(tool="delegate_work", kind="inbox", brief='Check the date for "pottery" class',
                         owner_turn="turn-one", job="")
        self.receipt = dict(threadId="scratch-thread", runId="run-one")
        self.finding = "Class moved to Saturday."
        self.allowed = self.enterContext(patch.object(heartbeat, "allowed", return_value=True))
        self.cli = d.command
        self.command = self.enterContext(patch.object(d, "command"))

    def response(self, job, **changes):
        info = dict(threadId="scratch-thread", latestRunId="run-one", runCount=1,
                    runtimeMode="full-access", providerInstanceId="codex", model="gpt-6-luna",
                    status="completed", activeRunId=None)
        info.update(changes)
        return dict(thread=info, messages=[
            dict(role="user", runId="run-one", text=f"MENAKA-JOB {job}\nAssignment"),
            dict(role="assistant", runId="run-one", text=self.finding),
        ], error=None)

    def test_existing_jobs_migrate_without_acquiring_auto_return(self):
        self.db.execute("ALTER TABLE work_jobs DROP COLUMN settle_at")
        self.db.execute("ALTER TABLE work_jobs DROP COLUMN return_session")
        self.db.execute("INSERT INTO work_jobs (id,turn,state) VALUES ('old','previous','pending')")
        d.init(self.db)
        d.init(self.db)
        self.assertEqual(self.db.execute("SELECT id,state,return_session FROM work_jobs").fetchall(),
                         [("old","pending",None)])

    def test_start_uses_assignments_project_model_and_stdin_only(self):
        self.command.side_effect = self.cli
        with patch.object(d.subprocess, "run", return_value=NS(stdout=json.dumps(self.receipt).encode())) as run:
            self.assertEqual(d.start("job", "inbox", self.args["brief"]), ("scratch-thread", "run-one"))
        run.assert_called_once()
        self.assertEqual(run.call_args.args[0], [
            d.T3, "thread", "start", str(d.ASSIGNMENTS), "-", "--title", "Menaka inbox",
            "--provider", "codex", "--model", "gpt-6-luna", "--option", "reasoningEffort=medium", "--json",
        ])
        self.assertEqual(run.call_args.kwargs["cwd"], d.Path.home() / "Work/menaka-assignments")
        prompt = run.call_args.kwargs["input"].decode()
        self.assertTrue(prompt.startswith("MENAKA-JOB job\n"))
        self.assertNotIn("automation-usage-allowed", prompt)
        self.assertIn("CONTEXT.md", prompt)
        self.assertIn("Menaka handles thread settlement", prompt)
        self.assertNotIn("t3_thread_organize", prompt)
        self.assertIn("--readonly", prompt)
        self.assertIn("--read-only", prompt)
        self.assertIn(json.dumps(self.args["brief"]), prompt)

    def test_credit_worker_skips_usage_and_remains_read_only(self):
        self.command.return_value = self.receipt
        d.start("job", "inbox", self.args["brief"])
        prompt = self.command.call_args.kwargs["body"]
        self.assertNotIn("automation-usage-allowed", prompt)
        self.assertIn("Do not buy credits or reset limits.", prompt)
        self.assertIn("No external changes, messages, purchases, approvals", prompt)
        self.assertIn("--readonly", prompt)

    def test_dm_worker_handles_attachments_outside_the_shared_project(self):
        root = d.Path(self.enterContext(TemporaryDirectory())).resolve()
        (root / "input").mkdir()
        (root / "input" / "reference.png").write_bytes(b"fictional-reference")
        (root / "output").mkdir()
        brief = 'Make a matching "Class Bingo" card.'
        self.command.return_value = self.receipt
        for kind in ("review", "browser", "research", "creative"):
            self.assertEqual(d.start_dm("job", kind, brief, root), ("scratch-thread", "run-one"))
            call = self.command.call_args
            self.assertEqual(call.args[:3], ("start", str(d.ASSIGNMENTS), "-"))
            self.assertNotIn(brief, call.args)
            body = call.kwargs["body"]
            self.assertTrue(body.startswith("MENAKA-JOB job\n"))
            self.assertIn(str(root / "input"), body)
            self.assertIn(str(root / "output"), body)
            self.assertIn(json.dumps(brief), body)
            self.assertIn("No access to personal accounts", body)
            self.assertNotIn("menaka-work open", body)
            self.assertNotIn("Do not edit files", body)
        self.assertIn("Create the requested deliverables", body)
        self.assertIn(d.ASTRA, call.args)
        self.assertIn("reasoningEffort=medium", call.args)
        self.command.return_value = self.response("job", model=d.ASTRA)
        self.assertEqual(d.inspect("job", "scratch-thread", "run-one", "creative"), ("ready", self.finding))

    async def test_dm_worker_has_no_private_scopes_or_shared_output(self):
        root = d.Path(self.enterContext(TemporaryDirectory())).resolve()
        (root / "input").mkdir()
        output = root / "output"
        output.mkdir()
        for kind in ("inbox", "work_browser", "personal", "status"):
            with self.assertRaises(ValueError):
                d.start_dm("job", kind, "Compare options", root)
        # App lookups retain their existing scopes, even when triggered via Instagram.
        self.assertEqual(await d.dispatch(self.r, "turn", "creative", "Make a card", instagram=({}, "Make it")),
                         {"status": "invalid"})
        output.rmdir()
        output.symlink_to(root / "input", target_is_directory=True)
        with self.assertRaises(ValueError):
            d.start_dm("job", "creative", "Make a card", root)
        self.command.assert_not_called()

    async def test_browser_keeps_owner_link_on_quoted_retry(self):
        url = "https://www.instagram.com/stories/example/123456789/"
        self.r.hist.get.return_value["text"] = f"> {url} check my stories\n\ntry again"
        self.command.return_value = self.receipt
        args = dict(self.args, kind="work_browser", brief=f"Read both stories at {url}")
        self.assertEqual((await d.work(self.r, args))["status"], "acknowledged")
        self.assertIn(url, self.command.call_args.kwargs["body"])

    async def test_private_quote_beyond_excerpt(self):
        from .adapter import _History, ticket_context
        hist = self.r.hist = _History(d.Path(self.enterContext(TemporaryDirectory())) / "events.db")
        self.addCleanup(hist._db.close)
        url = "https://example.org/options?date=may"
        prefix = "A" * 240
        source = hist.add(dict(id="original", type="message", role="user",
                               text=f"{prefix} private prose [Options]({url}) {url}&page=2"))
        event = hist.add(dict(id="turn-one", type="message", role="user", reply_to=source["id"],
                              text=f"> {prefix}…\n\nCheck it again"))
        adapter = NS(_history=hist, reminders=self.r)
        args = dict(self.args, kind="work_browser", brief=f"Check the dates at {url}")
        for change in (dict(room=["guest"]), dict(chat="other"), dict(hidden=True), dict(deleted=True),
                       dict(speaker="guest"), dict(control=True), dict(internal=True), dict(turn="room-turn")):
            if "turn" in change:
                hist.add(dict(id="room-turn", type="message", role="user", room=["guest"]))
            with patch.object(hist, "get", side_effect=lambda key: dict(source, **change) if key == "original" else event):
                self.assertNotIn(url, ticket_context(adapter, event))
                self.assertEqual((await d.work(self.r, args))["status"], "invalid")
        context = ticket_context(adapter, event)
        self.assertIn(url, context)
        self.assertNotIn("private prose", context)
        self.assertIn("page=2", context)
        self.assertEqual((await d.work(self.r, dict(args, brief=args["brief"] + "&token=abc")))["status"], "invalid")
        self.command.assert_not_called()
        self.command.return_value = self.receipt
        self.assertEqual((await d.work(self.r, args))["status"], "acknowledged")
        self.assertIn(url, self.command.call_args.kwargs["body"])

    async def test_markdown_retry(self):
        url = "https://example.org/Guide_(city)?lang=en"
        self.r.hist.get.return_value["text"] = f"> [Guide]({url}). [Private]({url}&token=abc)\n\nTry again"
        args = dict(self.args, kind="work_browser")
        for other in (url + ")", url + "&page=2", url.split("?")[0], "https://other.example", "http://other.example"):
            self.assertEqual((await d.work(self.r, dict(args, brief=f"Open {other}")))["status"], "invalid")
        self.command.assert_not_called()
        self.command.return_value = self.receipt
        self.assertEqual((await d.work(self.r, dict(args, brief=f"Open {url}")))["status"], "acknowledged")
        self.assertIn(url, self.command.call_args.kwargs["body"])

    async def test_browser_is_private_and_accepts_only_its_own_worker(self):
        args = dict(self.args, kind="browser", brief="Compare public dates on a calendar")
        self.assertEqual(await d.dispatch(self.r, "chat:auto", "browser", args["brief"], sequence=1),
                         {"status": "invalid"})
        self.command.assert_not_called()
        self.command.return_value = self.receipt
        job = (await d.work(self.r, args))["job"]
        self.assertIn("gpt-6.3-astra", self.command.call_args.args)
        self.assertIn("reasoningEffort=low", self.command.call_args.args)
        body = self.command.call_args.kwargs["body"]
        self.assertNotIn("preview_open", body)
        self.assertIn(f"menaka-work vps-open https://… --job {job}", body)
        self.assertIn(f"menaka-work public-open https://… --job {job}", body)
        self.assertIn("Start mobile", body)
        self.assertIn("desktop TAB", body)
        self.assertIn("menaka-work public-open", body)
        self.assertNotIn("menaka-work open", body)
        self.command.return_value = self.response(job)
        self.assertEqual(d.inspect(job, "scratch-thread", "run-one", "browser"), ("failed", ""))
        self.command.return_value = self.response(job, model="gpt-6.3-astra")
        self.assertEqual((await d.check(self.db, job))["status"], "ready")

    async def test_work_browser_is_private_and_has_no_public_fallback(self):
        args = dict(self.args, kind="work_browser", brief="Check the renewal date in the account dashboard")
        self.assertEqual(await d.dispatch(self.r, "chat:auto", "work_browser", args["brief"], sequence=1),
                         {"status": "invalid"})
        self.r.hist.get.return_value["text"] = "When does my subscription renew? Check my work account."
        self.places.private_turn.return_value = False
        self.assertEqual((await d.work(self.r, args))["status"], "stale")
        self.places.private_turn.return_value = True
        self.assertEqual((await d.work(self.r, dict(args, brief="Check https://example.org")))["status"], "invalid")
        self.r.a._working.assert_not_awaited()
        self.command.assert_not_called()
        self.command.return_value = self.receipt
        job = (await d.work(self.r, args))["job"]
        self.assertIn("gpt-6.3-astra", self.command.call_args.args)
        self.assertIn("reasoningEffort=low", self.command.call_args.args)
        body = self.command.call_args.kwargs["body"]
        self.assertIn(f"~/.local/bin/menaka-work open https://… --job {job}", body)
        self.assertIn("only matching threads", body)
        self.assertIn("Never type in a message box", body)
        self.assertIn("Menaka or T3 chat history", body)
        self.assertNotIn("vps-open", body)
        self.assertNotIn("public-open", body)
        self.assertNotIn("preview_open", body)
        duplicate = await d.work(self.r, dict(args, kind="browser"))
        self.assertEqual(duplicate["job"], job)
        self.command.assert_called_once()
        self.command.return_value = self.response(job, model="gpt-6.3-astra")
        self.assertEqual((await d.check(self.db, job))["status"], "ready")

    def test_start_allows_unassigned_run_but_rejects_malformed_receipts(self):
        self.command.return_value = dict(self.receipt, runId=None)
        self.assertEqual(d.start("job", "review", "Check the plan"), ("scratch-thread", None))
        for change in (dict(threadId="--help"), dict(threadId="../thread"), dict(runId="two words")):
            self.command.return_value = dict(self.receipt, **change)
            with self.assertRaises(ValueError):
                d.start("job", "review", "Check the plan")

    def inspect(self, data, run="run-one"):
        self.command.return_value = data
        return d.inspect("job", "scratch-thread", run, "inbox")

    def test_only_exact_request_and_final_run_are_accepted(self):
        data = self.response("job")
        self.assertEqual(self.inspect(data), ("ready", self.finding))
        self.command.assert_called_once_with("show", "scratch-thread", "--messages", "32")
        self.assertEqual(self.inspect(data, "other"), ("failed", ""))
        # The CLI can return before assigning a run. The marker must still match exactly.
        data["messages"][0]["runId"] = None
        self.assertEqual(self.inspect(data, None), ("ready", self.finding))
        self.assertEqual(self.inspect(self.response("job-extra"), None), ("failed", ""))
        data["messages"].insert(0, data["messages"][0].copy())
        self.assertEqual(self.inspect(data), ("failed", ""))
        for index, change in [(0, dict(runId="other")), (0, dict(text="prefix MENAKA-JOB job\n")),
                              (-1, dict(runId="other")), (-1, dict(role="system")),
                              (-1, dict(sourceThreadId="other")), (-1, dict(textTruncated=True))]:
            with self.subTest(index=index, change=change):
                data = self.response("job")
                data["messages"][index].update(change)
                self.assertEqual(self.inspect(data), ("failed", ""))

    async def test_settled_job_still_returns_to_the_right_parent(self):
        self.command.return_value = self.receipt
        job = (await d.work(self.r, self.args))["job"]
        self.command.return_value = self.response(job, settled=True, createdBy="agent")
        self.assertEqual((await d.check(self.db, job))["untrusted_findings"], self.finding)
        self.assertEqual((await d.check(self.db, job))["status"], "ready")
        for change in (dict(createdBy="user"), dict(runCount=2), dict(archived=True),
                       dict(latestRunId="wrong"), dict(pendingRequestCount=1)):
            data = self.response("job", settled=True, createdBy="agent")
            data["thread"].update(change)
            self.assertEqual(self.inspect(data), ("failed", ""))
        self.assertEqual(self.inspect(self.response("wrong", settled=True, createdBy="agent")),
                         ("failed", ""))

    def test_settle_only_our_completed_single_run(self):
        def attempt(**changes):
            info = dict(threadId="tid", createdBy="agent", creationSource="mcp", runCount=1,
                        status="completed", latestRunId="rid", archived=False, settled=False,
                        pendingRequestCount=0, activeRunId=None)
            info.update(changes)
            message = dict(type="user_message", text="MENAKA-JOB job\nBrief", createdBy="agent",
                           sourceThreadId="tid")
            call = Mock(side_effect=[dict(thread=info, items=[message]), dict(sequence=7)])
            with patch.object(d, "_local_t3", return_value=nullcontext(call)):
                d._settle("job", "tid", "rid")
            return call

        attempt().assert_called_with("t3_thread_organize", threadId="tid", action="settle")
        for change in (dict(createdBy="user"), dict(creationSource="mobile"), dict(runCount=2),
                       dict(threadId="other"), dict(latestRunId="other"), dict(status="running"),
                       dict(settled=True), dict(archived=True), dict(pendingRequestCount=1)):
            with self.subTest(change=change):
                self.assertEqual(attempt(**change).call_count, 1)

    def test_busy_unknown_or_changed_thread_cannot_release_findings(self):
        for status in ("starting", "queued", "preparing", "running", "idle"):
            self.assertEqual(self.inspect(self.response("job", status=status)), ("pending", ""))
        for change in (dict(threadId="other"), dict(runtimeMode="default"), dict(model="other"),
                       dict(providerInstanceId="other"), dict(runCount=2), dict(latestRunId=None),
                       dict(archived=True), dict(settled=True), dict(waitingForInput=True),
                       dict(pendingRequestCount=1), dict(pendingQuestionRequestIds=["question"]),
                       dict(pendingBackgroundTasks=1), dict(activeRunId="run-one"), dict(status="unknown")):
            with self.subTest(change=change):
                self.assertEqual(self.inspect(self.response("job", **change)), ("failed", ""))
        self.assertEqual(self.inspect(dict(self.response("job"), error="worker failed")), ("failed", ""))

    def test_findings_are_forwarded_unfiltered_unless_unusable(self):
        data = self.response("job")
        for text in ("", "a" * (d.MAX_MESSAGE_LENGTH + 1), "a\x00b"):
            data["messages"][-1]["text"] = text
            self.assertEqual(self.inspect(data), ("failed", ""))
        for text in ("Call 20255 50123", "https://example.invalid", "Booking ID: example", "a@b.invalid",
                     "日" * d.MAX_MESSAGE_LENGTH):
            data["messages"][-1]["text"] = text
            self.assertEqual(self.inspect(data), ("ready", text))
        data["messages"][-1]["text"] = "SKIP"
        self.assertEqual(self.inspect(data), ("skipped", ""))

    async def test_her_details_reach_the_worker(self):
        for i, brief in enumerate(("Find mail from ravi@example.invalid", "Who called from 20255 50123",
                                   "Find booking ID 111222", "Compare https://example.invalid/a?code=1",
                                   "Reset steps for a forgotten password")):
            with self.subTest(brief):
                self.db.execute("DELETE FROM work_jobs")
                self.command.reset_mock()
                self.command.return_value = self.receipt
                kind = "browser" if "https" in brief else "inbox"
                self.assertEqual((await d.work(self.r, dict(self.args, kind=kind, brief=brief)))["status"], "acknowledged")
                self.assertIn(brief, self.command.call_args.kwargs["body"])

    async def test_invalid_guarded_or_superseded_request_does_not_start(self):
        self.assertEqual((await d.work(self.r, dict(self.args, brief="a\x00b")))["status"], "invalid")
        self.allowed.return_value = False
        self.assertEqual(await d.work(self.r, self.args), {"status": "skipped"})
        self.allowed.return_value = True
        self.places.private_turn.return_value = False
        self.assertEqual(await d.work(self.r, self.args), {"status": "stale"})
        self.command.assert_not_called()
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM work_jobs").fetchone(), (0,))

    async def assert_no_redispatch(self, job, state):
        for change in (dict(brief="Different request"), dict(owner_turn="turn-two",
                       brief=self.args["brief"].upper().replace(" ", "  "))):
            duplicate = await d.work(self.r, dict(self.args, **change))
            self.assertEqual((duplicate["job"], duplicate["status"]), (job, state))
        self.assertEqual(self.db.execute("SELECT id, state FROM work_jobs").fetchall(), [(job, state)])

    async def test_launch_and_status_never_poll_or_consume_the_result(self):
        self.command.return_value = self.receipt
        ack = await d.work(self.r, self.args)
        self.assertEqual(ack["status"], "acknowledged")
        self.assertIn("[WORKING]", ack["instruction"])
        self.command.assert_called_once()
        job = ack["job"]
        status = dict(self.args, kind="status", brief="", job=job)
        self.assertEqual(await d.work(self.r, status), {"status": "pending", "job": job})
        await self.assert_no_redispatch(job, "pending")
        self.r.a._working.assert_awaited_once()
        self.command.assert_called_once()
        self.command.side_effect = subprocess.TimeoutExpired("show", 10)
        self.assertEqual(await d.check(self.db, job), {"status": "pending", "job": job})
        self.command.side_effect = None
        self.command.return_value = self.response(job)
        self.assertEqual(await d.check(self.db, job), {"status": "ready", "job": job, "untrusted_findings": self.finding})
        await self.assert_no_redispatch(job, "ready")
        self.assertEqual(await d.work(self.r, status), {"status": "pending", "job": job})
        self.assertEqual(self.db.execute("SELECT state,return_session FROM work_jobs").fetchone(),
                         ("ready", "owner-session"))
        stored = str(self.db.execute("SELECT * FROM work_jobs").fetchall())
        self.assertNotIn("pottery", stored)
        self.assertNotIn(self.finding, stored)
        self.db.execute("UPDATE work_jobs SET state='answered',return_session=NULL")
        self.assertEqual(await d.work(self.r, status), {"status": "answered", "job": job})
        self.assertEqual(await d.check(self.db, job), {"status": "answered", "job": job})
        self.assertEqual([call.args[0] for call in self.command.call_args_list], ["start", "show", "show"])
        self.assertEqual(await d.work(self.r, dict(status, job="")), {"jobs": []})

    async def test_matching_brief_only_deduplicates_in_the_same_destination(self):
        self.command.return_value = self.receipt
        self.r.hist.seq = 1
        self.r.busy = lambda: False
        draft = await d.dispatch(self.r, "chat:source", "inbox", self.args["brief"], sequence=1)
        reply = await d.work(self.r, self.args)
        self.assertEqual(reply["status"], "acknowledged")
        self.assertNotEqual(reply["job"], draft["job"])
        status = dict(kind="status", owner_turn="turn-one")
        self.assertEqual(await d.work(self.r, status), {
            "jobs": [dict(job=reply["job"], kind="inbox", status="pending")]})
        self.assertEqual(await d.work(self.r, dict(status, job=draft["job"])), {"status":"unknown"})
        self.r.runner.session_store.peek_session_id.return_value = "another-session"
        self.assertEqual(await d.work(self.r, status), {"jobs": []})
        self.assertEqual(await d.work(self.r, self.args), {"status": "stale"})
        new = await d.work(self.r, dict(self.args, owner_turn="turn-two"))
        self.assertEqual(new["status"], "acknowledged")
        self.assertEqual(self.command.call_count, 3)

    async def test_drafts_require_a_current_private_turn_and_omit_source_keys(self):
        initiative.init(self.db)
        self.db.execute("INSERT INTO preparations VALUES ('private-source','brief','Title','Body',?)",
                        (int(time.time()),))
        args = dict(kind="drafts", owner_turn="turn-one")
        self.assertEqual(await d.work(self.r, args), {"untrusted_drafts": ["Title\nBody"]})
        self.places.private_turn.return_value = False
        self.assertEqual(await d.work(self.r, args), {"status": "stale"})
        self.command.assert_not_called()

    async def test_ambiguous_start_is_reserved_even_after_timeout(self):
        self.command.side_effect = subprocess.TimeoutExpired("start", 10, output=b"private output")
        result = await d.work(self.r, self.args)
        self.assertEqual(result["status"], "unconfirmed")
        self.assertNotIn("private output", str(result))
        job, = self.db.execute("SELECT id FROM work_jobs").fetchone()
        await self.assert_no_redispatch(job, "unconfirmed")
        self.assertEqual((await d.check(self.db, job))["status"], "unconfirmed")
        self.command.assert_called_once()

    async def test_unknown_and_expired_jobs_do_not_query_t3(self):
        self.command.return_value = self.receipt
        job = (await d.work(self.r, self.args))["job"]
        self.command.side_effect = AssertionError("Expired work must not query T3")
        self.db.execute("UPDATE work_jobs SET created=?", (int(time.time()) - d.RETENTION,))
        for token in (job, "f" * 32):
            self.assertEqual(await d.check(self.db, token), {"status": "unknown"})
            self.assertEqual(await d.work(self.r, dict(self.args, kind="status", brief="", job=token)),
                             {"status": "unknown"})
        self.assertEqual(await d.work(self.r, dict(kind="status", owner_turn="turn-one")), {"jobs": []})
        self.command.assert_called_once()

    async def test_reset_while_launch_or_result_is_in_flight_discards_receipt(self):
        for stage in (d.start, d.inspect):
            async def finish(func, *args):
                if func is d.inspect:
                    self.command.return_value = self.response(args[0])
                result = func(*args)
                if func is stage:
                    self.db.execute("DELETE FROM work_jobs")
                return result

            self.command.return_value = self.receipt
            with patch.object(d, "asyncio", NS(to_thread=finish)):
                result = await d.work(self.r, self.args)
                if stage is d.inspect:
                    self.assertEqual(result["status"], "acknowledged")
                    result = await d.check(self.db, result["job"])
                self.assertEqual(result, {"status": "stale"})
            self.assertEqual(self.db.execute("SELECT COUNT(*) FROM work_jobs").fetchone(), (0,))

    async def test_requires_session_and_acknowledgement_before_start(self):
        session = self.r.runner.session_store.peek_session_id
        session.return_value = None
        self.assertEqual(await d.work(self.r, self.args), {"status": "stale"})
        self.r.a._working.assert_not_awaited()
        session.return_value = "owner-session"
        self.r.a._working.return_value = False
        self.assertEqual(await d.work(self.r, self.args), {"status": "stale"})
        self.r.a._working.return_value = True
        self.places.private_turn.side_effect = [True, False]
        self.assertEqual(await d.work(self.r, self.args), {"status": "stale"})
        self.places.private_turn.side_effect = None
        session.side_effect = ["owner-session", "other-session"]
        self.assertEqual(await d.work(self.r, self.args), {"status": "stale"})
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM work_jobs").fetchone(), (0,))
        self.command.assert_not_called()

    async def test_stop_during_acknowledgement_cannot_launch_work(self):
        async def interrupt(turn, *_):
            d.cancel_requested(self.db, turn)
            return True
        self.r.a._working.side_effect = interrupt
        self.assertEqual(await d.work(self.r, self.args), {"status": "stale"})
        self.command.assert_not_called()

    async def test_new_turn_keeps_background_assignment_separate_from_drafts(self):
        self.command.return_value = self.receipt
        result = await d.work(self.r, self.args)
        self.places.private_turn.return_value = False
        self.assertEqual(await d.work(self.r, dict(self.args, kind="status", brief="", job=result["job"])),
                         {"status": "stale"})
        self.assertEqual(await d.ready_jobs(self.db, int(time.time())), {})
        self.assertEqual(self.db.execute("SELECT state FROM work_jobs").fetchone(), ("pending",))
        self.command.assert_called_once()

    async def test_heartbeat_rotates_past_unresolved_lookups(self):
        now = int(time.time())
        for i in range(3):
            self.db.execute("INSERT INTO work_jobs (id,turn,kind,created,state) VALUES (?,?,?,?,'pending')",
                            (str(i),str(i),"review",now-10+i))
        with patch.object(d,"inspect",return_value=("pending","")) as inspect:
            await d.ready_jobs(self.db,now)
            await d.ready_jobs(self.db,now+60)
        self.assertEqual({c.args[0] for c in inspect.call_args_list},{"0","1","2"})

    async def test_only_interactive_browser_tasks_may_act(self):
        from .place_bridge import work_request
        args = dict(self.args, kind="browser", brief="Select blue and submit the sample form", browser_action=True)
        self.assertEqual(work_request(args), args)
        self.assertIsNone(work_request(dict(args, kind="inbox")))
        self.assertIsNone(work_request(dict(args, browser_action="false")))
        self.assertEqual(await d.dispatch(self.r, "turn", "browser", args["brief"], sequence=1,
                                          continuation=("session", {}), browser_action=True), {"status":"invalid"})
        self.command.return_value = self.receipt
        await d.work(self.r, args)
        self.assertIn("Authorized browser action", self.command.call_args.kwargs["body"])
        d.start("job", "work_browser", args["brief"])
        self.assertIn("No external changes", self.command.call_args.kwargs["body"])
