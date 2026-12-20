import hmac
import io
import json
import os
from pathlib import Path
import tempfile
import threading
import time
import unittest
from unittest.mock import patch
import uuid

import messaging_diagnostics as diagnostics

SWITCH = "switch_protocol_mismatch"
REVIEW = "review_protocol_mismatch"
URL = "https://receiver.invalid:8443/events"
SECRET = "synthetic-🔑"


class MessagingDiagnostics(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        self.home = root / ".hermes"
        self.home.mkdir()
        self.config = self.home / "messaging-diagnostics.json"
        self.folder = self.home / "messaging-diagnostics"
        self.config.write_text(json.dumps(dict(url=URL, secret=SECRET)))
        self.config.chmod(0o600)
        self.workers = []
        self.mock(patch.object(Path, "home", return_value=root))
        self.mock(patch.object(diagnostics, "_next", {}))
        self.mock(patch.object(diagnostics, "Thread", side_effect=self.thread))
        self.connect = self.mock(patch.object(diagnostics, "HTTPSConnection"))
        self.client = self.connect.return_value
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

    def test_private_record_is_exact_signed_body_before_only_post(self):
        path = self.folder / (SWITCH + ".json")
        saved = []
        self.client.request.side_effect = lambda *a, **kw: saved.append(path.read_bytes())
        self.client.getresponse.return_value.status = 307
        self.client.getresponse.return_value.getheader.return_value = "https://other.invalid"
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
        self.connect.assert_called_once_with("receiver.invalid", 8443, timeout=3)
        signature = hmac.digest(SECRET.encode(), body, "sha256").hex()
        self.client.request.assert_called_once_with("POST", "/events", body=body, headers={
            "User-Agent": "Menaka/1.0", "Content-Type": "application/json",
            "X-Menaka-Signature": "sha256=" + signature})
        self.client.getresponse.return_value.read.assert_not_called()
        self.client.close.assert_called_once()

    def test_unknown_values_do_no_work(self):
        for value in [None, [], {"recipient": "private"}, SWITCH.encode(), REVIEW + " ", "private chat"]:
            diagnostics.report(value)
        self.assertFalse(self.workers)
        self.assertFalse(self.folder.exists())
        self.connect.assert_not_called()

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
        self.assertEqual(self.connect.call_count, 2)
        self.assertEqual(path.read_bytes(), first)
        self.assertEqual(len(list(self.folder.iterdir())), 2)
        expired = time.time() - 3601
        os.utime(path, (expired, expired))
        diagnostics._next.clear()
        self.send(SWITCH)
        self.assertEqual(self.connect.call_count, 3)
        self.assertNotEqual(json.loads(first)["event_id"], json.loads(path.read_bytes())["event_id"])

    def test_missing_malformed_or_insecure_config_never_posts(self):
        self.config.chmod(0o644)
        self.send(SWITCH)
        self.config.unlink()
        self.retry()
        for raw in ("{", "[]", "{}"):
            self.config.write_text(raw)
            self.config.chmod(0o600)
            self.retry()
        for url, secret in [("http://receiver.invalid", SECRET), ("https://user@receiver.invalid", SECRET),
                            (1, SECRET), (URL, None), (URL, 3), (URL, "")]:
            self.config.write_text(json.dumps(dict(url=url, secret=secret)))
            self.retry()
        self.connect.assert_not_called()

    def retry(self):
        (self.folder / (SWITCH + ".json")).unlink()
        diagnostics._next.clear()
        self.send(SWITCH)

    def test_timeout_is_silent_nonblocking_and_does_not_queue_or_retry(self):
        started, finish = threading.Event(), threading.Event()

        def timeout(*args, **kwargs):
            started.set()
            finish.wait(2)
            raise TimeoutError("private response " + SECRET)

        self.client.request.side_effect = timeout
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
        self.client.request.assert_called_once()
        self.client.close.assert_called_once()
        record = (self.folder / (REVIEW + ".json")).read_text()
        self.assertNotIn(SECRET, record)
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
        self.connect.assert_not_called()
