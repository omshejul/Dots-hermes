import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import time
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch
import uuid

import messaging_diagnostics as diagnostics

SWITCH = "switch_protocol_mismatch"
REVIEW = "review_protocol_mismatch"


class MessagingDiagnostics(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        self.home = root / ".hermes"
        self.home.mkdir()
        self.folder = self.home / "messaging-diagnostics"
        self.workers = []
        self.mock(patch.object(Path, "home", return_value=root))
        self.mock(patch.object(diagnostics, "_next", {}))
        self.mock(patch.object(diagnostics, "Thread", side_effect=self.thread))
        self.request = self.mock(patch.object(diagnostics, "technical_request"))
        self.addCleanup(self.join)

    def mock(self, patcher):
        self.addCleanup(patcher.stop)
        return patcher.start()

    def thread(self, **kwargs):
        worker = threading.Thread(**kwargs)
        self.workers.append(worker)
        return worker

    def join(self):
        for worker in self.workers:
            worker.join(timeout=2)
            self.assertFalse(worker.is_alive())

    def send(self, code):
        self.assertIsInstance(diagnostics.report(code), bool)
        self.join()

    def test_private_evidence_is_recorded_before_code_only_request(self):
        path = self.folder / (SWITCH + ".json")
        saved = []
        self.request.side_effect = lambda args: saved.append(path.read_bytes())
        start = int(time.time())
        self.send(SWITCH)
        self.assertEqual(len(saved), 1)
        body = saved[0]
        event = json.loads(body)
        self.assertEqual(set(event), {"code", "event_id", "timestamp"})
        self.assertEqual(event["code"], SWITCH)
        self.assertEqual(uuid.UUID(hex=event["event_id"]).version, 4)
        self.assertTrue(start <= event["timestamp"] <= int(time.time()))
        self.assertEqual(self.folder.stat().st_mode & 0o777, 0o700)
        self.assertEqual(path.stat().st_mode & 0o777, 0o600)
        self.request.assert_called_once_with({"action": "report", "code": SWITCH})

    def test_unknown_values_do_no_work(self):
        for value in [None, [], {"recipient": "private"}, SWITCH.encode(), REVIEW + " ", "private chat"]:
            diagnostics.report(value)
        self.assertFalse(self.workers)
        self.assertFalse(self.folder.exists())
        self.request.assert_not_called()

    def test_one_hour_per_code_across_worker_restarts(self):
        self.send(SWITCH)
        self.send(SWITCH)
        self.assertEqual(len(self.workers), 1)
        self.send(REVIEW)
        path = self.folder / (SWITCH + ".json")
        first = path.read_bytes()
        recent = time.time() - 3590
        os.utime(path, (recent, recent))
        diagnostics._next.clear()  # Fresh process with only the on-disk records.
        self.send(SWITCH)
        self.send(REVIEW)
        self.assertEqual(self.request.call_count, 2)
        self.assertEqual(path.read_bytes(), first)
        self.assertEqual(len(list(self.folder.iterdir())), 2)
        expired = time.time() - 3601
        os.utime(path, (expired, expired))
        diagnostics._next.clear()
        self.send(SWITCH)
        self.assertEqual(self.request.call_count, 3)
        self.assertNotEqual(json.loads(first)["event_id"], json.loads(path.read_bytes())["event_id"])

    def test_timeout_is_silent_nonblocking_and_does_not_queue_or_retry(self):
        started, finish = threading.Event(), threading.Event()

        def timeout(*args, **kwargs):
            started.set()
            finish.wait(2)
            raise TimeoutError("private response synthetic")

        self.request.side_effect = timeout
        with patch("sys.stderr", new_callable=io.StringIO) as err, patch("sys.stdout", new_callable=io.StringIO) as out:
            try:
                diagnostics.report(REVIEW)
                self.assertTrue(started.wait(1))
                self.assertTrue(self.workers[0].daemon and self.workers[0].is_alive())
                for _ in range(50):
                    self.assertFalse(diagnostics.report(REVIEW))
                self.assertEqual(len(self.workers), 1)
            finally:
                finish.set()
                self.join()
            diagnostics._next.clear()
            self.send(REVIEW)
            self.assertEqual(err.getvalue() + out.getvalue(), "")
        self.request.assert_called_once()
        record = (self.folder / (REVIEW + ".json")).read_text()
        self.assertNotIn("synthetic", record)
        self.assertNotIn("private", record)

    def test_worker_start_and_disk_failures_are_nonfatal(self):
        with patch.object(diagnostics, "Thread", side_effect=RuntimeError("unavailable")):
            diagnostics.report(SWITCH)
        diagnostics._next.clear()
        with patch.object(os, "replace", side_effect=OSError("private failure")):
            self.send(SWITCH)
        self.send(SWITCH)
        self.assertEqual(len(self.workers), 1)
        self.assertEqual(list(self.folder.iterdir()), [])
        self.request.assert_not_called()


class TechnicalRequest(unittest.TestCase):
    @patch("subprocess.run")
    def test_support_process_failure_is_not_proof_of_non_delivery(self, run):
        request = dict(action="support", payload="synthetic", proof="a" * 64)
        run.return_value.stdout = b'{"status":"unavailable"}'
        self.assertEqual(diagnostics.technical_request(request), {"status": "unavailable"})
        for output in (b"", b"{", b"{}", b'{"status":false}'):
            run.return_value.stdout = output
            self.assertEqual(diagnostics.technical_request(request), {"status": "unknown"})
        for error in (subprocess.TimeoutExpired("synthetic", 28), subprocess.CalledProcessError(1, "synthetic")):
            run.side_effect = error
            self.assertEqual(diagnostics.technical_request(request), {"status": "unknown"})

    @patch("subprocess.run")
    def test_direct_case_handler_and_reply_limits(self, run):
        args = {"action": "status", "id": "a" * 32}
        reply = dict(status="answered", id=args["id"], advice="Try a synthetic example.")
        run.return_value.stdout = json.dumps(dict(reply, unrelated="private")).encode()
        self.assertEqual(diagnostics.technical_request(args), reply)
        run.assert_called_once_with(
            ["/usr/bin/python3", "-I", "/usr/local/lib/menaka-phone/technical_repairs.py"],
            input=json.dumps(args).encode() + b"\n", cwd=Path.home(), capture_output=True,
            check=True, timeout=28)
        for raw in (b'{"status":"failed"}', b'{"status":"pending"}'):
            run.return_value.stdout = raw
            self.assertEqual(diagnostics.technical_request(args), json.loads(raw))
        for raw in (b"", b"{}", b"bad", b'{"status":false}', b'{"status":"ok"}' + b" " * 8192):
            run.return_value.stdout = raw
            self.assertEqual(diagnostics.technical_request(args), {"status": "unavailable"})
        for error in (TimeoutError(), subprocess.TimeoutExpired("private", 28),
                      subprocess.CalledProcessError(1, "private")):
            run.side_effect = error
            self.assertEqual(diagnostics.technical_request(args), {"status": "unavailable"})


class PrivateSupport(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.phone = object()
        self.client = dict(web=None, native=True, foreground=True)
        self.event = dict(type="message", id="selected", chat="owner", role="user",
                          text="> unrelated reply\n\nYes", file="private", transcript="private")
        self.adapter = SimpleNamespace(_clients={self.phone: self.client}, _agent_name="Menaka",
            _agent_id="app", _token="private-token", _rooms={}, _push=AsyncMock(),
            _history={"selected": self.event})
        self.data = dict(action="problem", agent_id="app", chat="owner", message_id="selected",
                         message="Yes", comment="", ts=123)
        self.ref = str(uuid.uuid4())
        mock = patch.object(diagnostics, "technical_request", return_value=dict(status="sent", advice="private"))
        self.request = mock.start()
        self.addCleanup(mock.stop)

    async def send(self, data=None, **changes):
        frame = dict(type="support", ref=self.ref, payload=json.dumps(data or self.data), proof="a" * 64)
        frame.update(changes)
        self.adapter._push.reset_mock()
        self.request.reset_mock()
        await diagnostics.support(self.adapter, frame, self.phone)
        self.client["foreground"] = True

    def assert_reply(self, status):
        self.adapter._push.assert_awaited_once_with(dict(type="mobile_result", ref=self.ref, status=status), self.phone)

    async def test_change_progress_is_private_read_only_and_scoped_to_one_receipt(self):
        receipt = "a" * 64
        key = "action-support-" + receipt
        event = dict(id=key, type="action", chat="owner", label="Change request sent", detail="Example")
        self.adapter._history[key] = event
        frame = dict(type="change_progress", ref=self.ref, agent_id="app", id=key)
        base = dict(type="mobile_result", ref=self.ref)

        async def read(**changes):
            self.client["foreground"] = True
            self.adapter._push.reset_mock()
            await diagnostics.change_progress(self.adapter, dict(frame, **changes), self.phone)
            if self.adapter._push.await_count:
                reply, target = self.adapter._push.await_args.args
                self.assertIs(target, self.phone)
                return reply

        with tempfile.TemporaryDirectory() as home, patch.object(Path, "home", return_value=Path(home)):
            self.assertEqual(await read(), dict(base, stage="received"))
            diagnostics.record_stage("b" * 64, "released")
            self.assertEqual(await read(), dict(base, stage="received"))
            for stage in ("working", "testing", "publishing", "released"):
                diagnostics.record_stage(receipt, stage)
                result = await read()
                self.assertGreater(result.pop("updated_ms"), 0)
                self.assertEqual(result, dict(base, stage=stage))
            for changes in (dict(id="../invalid"), dict(id="action-support-" + "b" * 64),
                            dict(agent_id="other"), dict(stage="working")):
                self.assertEqual(await read(**changes), base)
            for changes in (dict(chat="room"), dict(label="Problem report sent"), dict(type="message")):
                with patch.dict(event, changes):
                    self.assertEqual(await read(), base)
            with patch.dict(self.client, web="web"):
                self.assertIsNone(await read())
            with patch.dict(self.adapter._rooms, owner=True):
                self.assertEqual(await read(), base)
            with self.assertRaises(ValueError):
                diagnostics.record_stage(receipt, "free text")
            with self.assertRaises(ValueError):
                diagnostics.record_stage("../invalid", "testing")
            diagnostics._stage_path(receipt).write_text("unexpected")
            self.assertEqual(await read(), base)
        self.request.assert_not_called()

    async def test_exact_preview_or_constant_summary_and_private_receipt_only(self):
        for event, preview in [({}, "Yes"), (dict(kind="voice"), "Voice message"),
                               (dict(kind="file", mime="image/jpeg"), "Photo"), (dict(kind="file"), "File")]:
            with patch.dict(self.event, event):
                data = dict(self.data, message=preview)
                await self.send(data)
                self.request.assert_called_once_with(dict(action="support", payload=json.dumps(data), proof="a" * 64))
                self.assert_reply("sent")
        current = dict(self.data, context="relevant")
        await self.send(current)
        self.request.assert_called_once_with(dict(action="support", payload=json.dumps(current), proof="a" * 64))
        self.assert_reply("sent")
        change = dict(action="change", agent_id="app", chat="owner", comment="Bigger buttons", ts=123)
        for bad in (dict(change, context="relevant"), dict(current, context="all")):
            await self.send(bad)
            self.request.assert_not_called()
            self.assert_reply("invalid")
        self.adapter.reminders = SimpleNamespace(confirmed=AsyncMock())
        for status in ("busy", "skipped", "unavailable", "invalid", "unknown", "answered"):
            self.request.return_value = dict(status=status, advice="private")
            await self.send(change)
            self.assert_reply(status if status != "answered" else "unknown")
        self.adapter.reminders.confirmed.assert_not_awaited()

    async def test_queued_native_one_shot_signed_id_and_missing_selection_lookup(self):
        data = dict(self.data, submission_id=str(uuid.uuid4()), context="relevant")
        for bad in (None, 1, "x", str(uuid.uuid1())):
            await self.send(dict(data, submission_id=bad))
            self.assert_reply("invalid")
            self.request.assert_not_called()
        for changes in (dict(native=False), dict(web="web"), dict(foreground=False)):
            with patch.dict(self.client, changes):
                await self.send(data)
                self.request.assert_not_called()
        for payload in (data, dict(action="change", agent_id="app", chat="owner", comment="Test", ts=123,
                                   submission_id=str(uuid.uuid4()))):
            await self.send(payload)
            self.request.assert_called_once_with(dict(action="support", payload=json.dumps(payload), proof="a" * 64))
            self.assert_reply("sent")
        self.adapter._history.clear()
        for status in ("sent", "unknown", "missing_message"):
            self.request.return_value = dict(status=status)
            await self.send(data)
            self.request.assert_called_once_with(dict(action="support_lookup", payload=json.dumps(data), proof="a" * 64))
            self.assert_reply(status)

    async def test_signed_reference_needs_private_selection_and_context(self):
        data = dict(self.data, context="relevant", message="[Message preview omitted]")
        with patch.dict(self.event, text="Drop a location pin. 📌"):
            await self.send(data)
            self.assert_reply("sent")
            self.request.assert_called_once_with(dict(action="support", payload=json.dumps(data), proof="a" * 64))
        for changes in (dict(room=["other"]), dict(speaker="other"), dict(type="approval"), dict(text="")):
            with patch.dict(self.event, changes):
                await self.send(data)
                self.assert_reply("missing_message")
                self.request.assert_not_called()
        del data["context"]
        await self.send(data)
        self.assert_reply("missing_message")
        self.request.assert_not_called()

    async def test_confirmed_change_uses_one_feed_key_per_delivery(self):
        record = AsyncMock()
        self.adapter.reminders = SimpleNamespace(confirmed=record)
        change = dict(action="change", agent_id="app", chat="owner", comment="Larger buttons")
        # A fresh phone timestamp and signature can still return the same broker receipt.
        for ts, receipt in enumerate(("1" * 64, "1" * 64, "2" * 64)):
            self.request.return_value = dict(status="sent", id=receipt)
            await self.send(dict(change, ts=ts))
            self.assert_reply("sent")
            record.assert_awaited_with("Change request sent", change["comment"], "support-" + receipt)
        await self.send(dict(change, ts=3, comment="🔊" * 350))
        self.assertEqual(record.await_args.args[1], "🔊" * 299 + "…")

    async def test_private_call_report_uses_phone_label_and_omits_summary_from_feed(self):
        record = AsyncMock()
        self.adapter.reminders = SimpleNamespace(confirmed=record)
        self.event.update(role="agent", final=True, text="Audio call · 1:12",
                          audio_call=dict(direction="outgoing", duration_s=72, summary="Private"))
        await self.send(dict(self.data, message="Missed audio call"))
        self.assert_reply("missing_message")
        await self.send(dict(self.data, message="Audio call"))
        self.assert_reply("sent")
        label, detail, key = record.await_args.args
        self.assertEqual(label, "Problem report sent")
        self.assertNotIn("Private", detail)
        self.assertRegex(key, "^support-[a-f0-9]{64}$")  # Older broker without a receipt ID.

    async def test_history_failure_cannot_swallow_the_receipt(self):
        self.adapter.reminders = SimpleNamespace(confirmed=AsyncMock(side_effect=RuntimeError("offline")))
        with self.assertLogs(diagnostics.__name__, level="WARNING"):
            await self.send()
        self.adapter.reminders.confirmed.assert_awaited_once()
        self.assert_reply("sent")

    async def test_lost_mobile_receipt_does_not_prevent_feed_confirmation(self):
        record = AsyncMock()
        self.adapter.reminders = SimpleNamespace(confirmed=record)
        self.adapter._push.side_effect = ConnectionResetError()
        with self.assertRaises(ConnectionResetError):
            await self.send()
        record.assert_awaited_once()

    async def test_reject_browser_wrong_context_stale_message_and_extra_fields(self):
        for changes in (dict(native=False), dict(web="web"), dict(foreground=False)):
            with patch.dict(self.client, changes):
                await self.send()
                self.request.assert_not_called()
        for changes in (dict(speaker="other"), dict(chat="sub"), dict(room=["other"]),
                        dict(text="edited"), dict(kind="takeover"), dict(type="approval")):
            with patch.dict(self.event, changes):
                await self.send()
                self.request.assert_not_called()
        with patch.dict(self.adapter._rooms, owner=True):
            await self.send()
            self.request.assert_not_called()
        for changes in (dict(chat="other"), dict(agent_id="other"), dict(message_id="other"),
                        dict(comment="private-token"), dict(comment=123), dict(comment="a" * 1001),
                        dict(message="> unrelated reply\n\nYes"), dict(history=[]), dict(action="report"),
                        dict(action="change", comment="extra message"), dict(action="approve")):
            await self.send(dict(self.data, **changes))
            self.assert_reply("missing_message" if "message" in changes or "message_id" in changes else "invalid")
            self.request.assert_not_called()
        for changes in (dict(ref="bad"), dict(proof=""), dict(payload="{"), dict(review_id="review-id")):
            await self.send(**changes)
            self.request.assert_not_called()
