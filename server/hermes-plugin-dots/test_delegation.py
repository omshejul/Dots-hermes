"""Synthetic T3 receipts. No worker launch, private data or network access."""
import json
import sqlite3
import subprocess
import time
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import delegation as d, heartbeat


class Delegation(IsolatedAsyncioTestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:", isolation_level=None)
        self.addCleanup(self.db.close)
        d.init(self.db)
        self.places = NS(private_turn=Mock(return_value=True))
        self.r = NS(db=self.db, a=NS(places=self.places, _working=AsyncMock(return_value=True)),
                    runner=NS(session_store=NS(peek_session_id=Mock(return_value=None))))
        self.args = dict(tool="delegate_work", kind="inbox", brief='Check the date for "pottery" class',
                         owner_turn="turn-one", job="", continue_here=True)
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
        self.db.execute("ALTER TABLE work_jobs DROP COLUMN return_session")
        self.db.execute("INSERT INTO work_jobs (id,turn,state) VALUES ('old','previous','pending')")
        d.init(self.db)
        d.init(self.db)
        self.assertEqual(self.db.execute("SELECT id,state,return_session FROM work_jobs").fetchall(),
                         [("old","pending",None)])

    def test_start_uses_fixed_scratch_model_and_stdin_only(self):
        self.command.side_effect = self.cli
        with patch.object(d.subprocess, "run", return_value=NS(stdout=json.dumps(self.receipt).encode())) as run:
            self.assertEqual(d.start("job", "inbox", self.args["brief"]), ("scratch-thread", "run-one"))
        run.assert_called_once()
        self.assertEqual(run.call_args.args[0], [
            d.T3, "thread", "start", str(d.SCRATCH), "-", "--title", "Menaka inbox",
            "--provider", "codex", "--model", "gpt-6-luna", "--option", "reasoningEffort=medium", "--json",
        ])
        self.assertEqual(run.call_args.kwargs["cwd"], d.SCRATCH)
        prompt = run.call_args.kwargs["input"].decode()
        self.assertTrue(prompt.startswith("MENAKA-JOB job\n"))
        self.assertIn("automation-usage-allowed --quiet", prompt)
        self.assertIn("--readonly", prompt)
        self.assertIn("--read-only", prompt)
        self.assertIn(json.dumps(self.args["brief"]), prompt)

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

    def test_skipped_or_private_output_is_never_forwarded(self):
        data = self.response("job")
        for text in ("", "a " * 901, "https://example.invalid", "Booking ID: example", "a@b.invalid", "a\x00b"):
            data["messages"][-1]["text"] = text
            self.assertEqual(self.inspect(data), ("failed", ""))
        data["messages"][-1]["text"] = "SKIP"
        self.assertEqual(self.inspect(data), ("skipped", ""))

    async def test_invalid_guarded_or_superseded_request_does_not_start(self):
        for brief in ("a@b.invalid", "bash script", "https://example.invalid", "Read /tmp/file"):
            self.assertEqual((await d.work(self.r, dict(self.args, brief=brief)))["status"], "invalid")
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

    async def test_pending_to_ready_to_status_without_storing_raw_content(self):
        self.command.side_effect = [self.receipt, subprocess.TimeoutExpired("show", 10)]
        pending = await d.work(self.r, self.args)
        self.assertEqual(pending["status"], "pending")
        job = pending["job"]
        self.command.side_effect = AssertionError("Pending work must not be resubmitted")
        await self.assert_no_redispatch(job, "pending")
        self.assertEqual(self.command.call_count, 2)
        self.command.side_effect = None
        self.command.return_value = self.response(job)
        self.assertEqual(await d.check(self.db, job), {"status": "ready", "job": job, "untrusted_findings": self.finding})
        await self.assert_no_redispatch(job, "ready")
        result = await d.work(self.r, dict(self.args, kind="status", brief="", job=job))
        self.assertEqual(result, {"status": "completed", "job": job, "untrusted_findings": self.finding})
        self.assertEqual([call.args[0] for call in self.command.call_args_list], ["start", "show", "show", "show"])
        stored = str(self.db.execute("SELECT * FROM work_jobs").fetchall())
        self.assertNotIn("pottery", stored)
        self.assertNotIn(self.finding, stored)
        self.assertEqual(d.context(self.db, int(time.time())), "")

    async def test_ambiguous_start_is_reserved_even_after_timeout(self):
        self.command.side_effect = subprocess.TimeoutExpired("start", 10, output=b"private output")
        result = await d.work(self.r, self.args)
        self.assertEqual(result["status"], "unconfirmed")
        self.assertNotIn("private output", str(result))
        job, = self.db.execute("SELECT id FROM work_jobs").fetchone()
        await self.assert_no_redispatch(job, "unconfirmed")
        self.assertEqual((await d.check(self.db, job, wait=True))["status"], "unconfirmed")
        self.command.assert_called_once()

    async def test_unknown_and_expired_jobs_do_not_query_t3(self):
        self.command.side_effect = [self.receipt, OSError()]
        job = (await d.work(self.r, self.args))["job"]
        self.command.side_effect = AssertionError("Expired work must not query T3")
        self.db.execute("UPDATE work_jobs SET created=?", (int(time.time()) - d.RETENTION,))
        for token in (job, "f" * 32):
            self.assertEqual(await d.check(self.db, token, wait=True), {"status": "unknown"})
        self.assertEqual(d.context(self.db, int(time.time())), "")
        self.assertEqual(self.command.call_count, 2)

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
                self.assertEqual(await d.work(self.r, self.args), {"status": "stale"})
            self.assertEqual(self.db.execute("SELECT COUNT(*) FROM work_jobs").fetchone(), (0,))

    async def test_superseded_owner_does_not_consume_the_result(self):
        self.places.private_turn.side_effect = [True, True, False]
        with patch.object(d, "start", return_value=("thread", "run")), \
             patch.object(d, "inspect", return_value=("ready",self.finding)):
            self.assertEqual(await d.work(self.r,self.args), {"status":"stale"})
            self.assertEqual(self.db.execute("SELECT state FROM work_jobs").fetchone(), ("pending",))
            ready = await d.ready_jobs(self.db, int(time.time()))
            self.assertEqual(next(iter(ready.values()))["findings"], self.finding)

    async def test_heartbeat_rotates_past_unresolved_lookups(self):
        now = int(time.time())
        for i in range(3):
            self.db.execute("INSERT INTO work_jobs (id,turn,kind,created,state) VALUES (?,?,?,?,'pending')",
                            (str(i),str(i),"review",now-10+i))
        with patch.object(d,"inspect",return_value=("pending","")) as inspect:
            await d.ready_jobs(self.db,now)
            await d.ready_jobs(self.db,now+60)
        self.assertEqual({c.args[0] for c in inspect.call_args_list},{"0","1","2"})
