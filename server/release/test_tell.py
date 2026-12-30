"""Exercise the operator CLI against a disposable local socket only."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import redirect_stdout
from io import BytesIO, StringIO
import json
from pathlib import Path
import socket
import tempfile
import unittest
from unittest.mock import patch

import tell


ID = "a0" * 16
CHATS = ("app", "instagram-om", "instagram-shruti")


class TellTest(unittest.TestCase):
    def setUp(self):
        root = self.enterContext(tempfile.TemporaryDirectory())
        self.path = Path(root) / "agent.sock"
        self.enterContext(patch.object(tell, "SOCKET", self.path))

    def invoke(self, data, args=()):
        raw = data if isinstance(data, bytes) else json.dumps(data).encode()
        with redirect_stdout(StringIO()) as out:
            code = tell.main(args, BytesIO(raw))
        return code, json.loads(out.getvalue())

    def serve(self, data, *replies):
        calls = []
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as listener, ThreadPoolExecutor(1) as pool:
            listener.bind(str(self.path))
            listener.listen()
            listener.settimeout(2)
            result = pool.submit(self.invoke, data)
            for response in replies:
                conn, _ = listener.accept()
                with conn, conn.makefile("rb") as reader:
                    conn.settimeout(2)
                    line = reader.readline()
                    self.assertTrue(line.endswith(b"\n"))
                    calls.append(json.loads(line.decode("utf-8")))
                    conn.sendall(response)
            code, receipt = result.result(timeout=7)
            listener.setblocking(False)
            with self.assertRaises(BlockingIOError):
                listener.accept()
        return code, receipt, calls

    def test_single_submission_generates_id_and_preserves_text_privately(self):
        data = {"target": "instagram-om", "text": "🪁\n" * 8000}
        code, receipt, calls = self.serve(data, b'{"status":"queued","detail":"private"}\n')
        token = receipt["id"]
        self.assertRegex(token, r"^[0-9a-f]{32}$")
        self.assertEqual(calls, [dict(data, id=token)])
        self.assertEqual((code, receipt), (0, {"id": token, "results": {"instagram-om": "queued"}}))

    def test_explicit_broadcast_keeps_id_and_never_replays_a_dropped_ack(self):
        data = {"target": "all", "id": ID, "text": "Check the paper kite."}
        code, receipt, calls = self.serve(data, b'{"status":"running"}\n', b'', b'{"status":"conflict"}\n')
        self.assertEqual(calls, [dict(data, target=t) for t in CHATS])
        expected = dict(zip(CHATS, ("running", "unconfirmed", "conflict")))
        self.assertEqual((code, receipt), (1, {"id": ID, "results": expected}))

    def test_status_never_includes_text(self):
        data = {"target": "all", "id": ID}
        code, receipt, calls = self.serve(data, b'{"status":"sent"}\n', b'{"status":"silent"}\n',
                                          b'{"status":"delegated"}\n')
        self.assertEqual(calls, [dict(data, target=t) for t in CHATS])
        expected = dict(zip(CHATS, ("sent", "silent", "delegated")))
        self.assertEqual((code, receipt), (0, {"id": ID, "results": expected}))

    def test_missing_socket_and_malformed_receipts(self):
        data = {"target": "app", "id": ID}
        self.assertEqual(self.invoke(data), (1, {"id": ID, "results": {"app": "unavailable"}}))
        code, receipt, _ = self.serve(dict(data, target="all"), b'{"status":"private"}\n',
                                       b'{"status":"sent"}', b'\xff\n')
        self.assertEqual((code, receipt), (1, {"id": ID, "results": dict.fromkeys(CHATS, "unconfirmed")}))

    def test_invalid_input_never_connects(self):
        valid = {"target": "app", "text": "Check the kite."}
        with patch.object(tell, "exchange") as send:
            for data in (b"{", [], {"text": "x"}, {"target": "app"}, dict(valid, target="other"),
                         dict(valid, extra=1), dict(valid, id=None), dict(valid, id="A" * 32),
                         dict(valid, id="a" * 31), dict(valid, text=" \n"), dict(valid, text=None),
                         dict(valid, text="a" * 16001), dict(valid, text="\ud800"),
                         b'{"target":"app","target":"all","text":"x"}'):
                self.assertEqual(self.invoke(data), (2, {"status": "invalid"}))
            self.assertEqual(self.invoke(valid, ["x"]), (2, {"status": "invalid"}))
            send.assert_not_called()
