import io
import json
import os
from pathlib import Path
import tempfile
import threading
import time
import unittest
from unittest.mock import MagicMock, patch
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
        self.assertIsNone(diagnostics.report(code))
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
                    diagnostics.report(REVIEW)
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
    def test_reader_frame_and_reply_limits(self):
        args = {"action": "status", "id": "a" * 32}
        reply = dict(status="answered", id=args["id"], advice="Try a synthetic example.")
        raw = json.dumps(dict(reply, unrelated="private")).encode()
        with patch("socket.socket") as factory:
            conn = factory.return_value.__enter__.return_value
            stream = MagicMock()
            conn.makefile.return_value.__enter__.return_value = stream
            stream.readline.return_value = json.dumps([0, len(raw)]).encode()
            stream.read.return_value = raw
            self.assertEqual(diagnostics.technical_request(args), reply)
            conn.connect.assert_called_once_with(str(Path.home() / ".hermes/menaka-reader.sock"))
            conn.settimeout.assert_called_once_with(30)
            self.assertEqual(json.loads(conn.sendall.call_args.args[0]), ["technical_repair", args])
            for header in (b"[0, 8193]", b"[1, 1]", b"[0, -1]", b"bad", b"[0, 3]"):
                stream.readline.return_value = header
                self.assertEqual(diagnostics.technical_request(args), {"status": "unavailable"})
            conn.sendall.side_effect = TimeoutError("private")
            self.assertEqual(diagnostics.technical_request(args), {"status": "unavailable"})
