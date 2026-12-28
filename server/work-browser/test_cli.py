"""Offline contract checks for the work browser client."""
import json
from pathlib import Path
import runpy
import unittest
from unittest.mock import Mock, call, patch

cli = runpy.run_path(str(Path(__file__).with_name("menaka-work")))
Connection = cli["WorkConnection"]


class WorkBrowserTests(unittest.TestCase):
    def call(self, args, path, body=None, response=None, status=200):
        reply = Mock(status=status)
        reply.read.return_value = json.dumps(response or {}).encode()
        with patch.object(Connection, "request") as send, patch.object(Connection, "getresponse", return_value=reply):
            try:
                return cli["main"](args)
            finally:
                if body is None:
                    send.assert_called_once_with("GET", path)
                else:
                    send.assert_called_once()
                    method, target, payload, headers = send.call_args.args
                    self.assertEqual((method, target, json.loads(payload), headers),
                                     ("POST", path, body, {"Content-Type": "application/json"}))

    def test_open_contexts(self):
        url = "https://example.org/"
        for cmd, route in [("open", "/navigate"), ("public-open", "/public-navigate")]:
            tab = self.call([cmd, url], route, {"url": url, "newTab": True}, {"tabId": "only_A-1"})
            self.assertEqual(tab, "only_A-1")
            with patch.object(Connection, "request"), self.assertRaisesRegex(SystemExit, "without credentials"):
                cli["main"]([cmd, "https://user@site.example/"])

    def test_job_routes_and_cannot_replay_a_manual_handoff(self):
        job = "a" * 32
        url = "https://example.org"
        for cmd, profile in [("open", "/navigate"), ("public-open", "/public-navigate"), ("vps-open", "/public-navigate")]:
            tab = self.call([cmd, url, "--job", job, "--desktop"], profile,
                            {"url": url, "newTab": True, "job": job, "desktop": True}, {"tabId": "v_test"})
            self.assertEqual(tab, "v_test")
        with patch.object(Connection, "request") as send, patch.object(Connection, "getresponse") as receive, patch("time.sleep"):
            responses = [Mock(status=423), Mock(status=200), Mock(status=200)]
            for response, held in zip(responses, [True, True, False]):
                response.read.return_value = json.dumps({"held": held}).encode()
            receive.side_effect = responses
            with self.assertRaisesRegex(SystemExit, "Refresh the snapshot"):
                cli["main"](["close", "v_test"])
            self.assertEqual(send.call_args_list, [
                call("POST", "/tabs/v_test/close", "{}", {"Content-Type": "application/json"}),
                call("GET", "/tabs/v_test/status"),
                call("GET", "/tabs/v_test/status")
            ])

    def test_look_and_control(self):
        self.call(["press", "t", "Enter"], "/tabs/t/press", {"key": "Enter"})
        self.call(["click", "t", "40", "9"], "/tabs/t/point", {"x": 40, "y": 9})
        self.call(["scroll", "t", "down"], "/tabs/t/scroll", {"to": "down"})
        with patch.object(Connection, "request") as send, self.assertRaises(SystemExit):
            cli["main"](["scroll", "t", "left"])
        send.assert_not_called()
        picture = Path(self.call(["look", "t"], "/tabs/t/look", response={"jpeg": "/9j/"}))
        self.addCleanup(picture.unlink)
        self.assertEqual((picture.read_bytes(), picture.stat().st_mode & 0o777), (b"\xff\xd8\xff", 0o600))

    def test_guest_socket_follows_tab_after_open(self):
        with patch("socket.socket") as socket, patch.object(Connection, "getresponse") as receive:
            receive.return_value.status = 200
            receive.return_value.read.return_value = b'{"tabId":"v_test","text":"Hello"}'
            cli["main"](["vps-open", "https://example.org"])
            cli["main"](["text", "v_test"])
            cli["main"](["text", "mac_test"])
            vps = str(cli["SOCKET"].with_name("vps.sock"))
            self.assertEqual(socket.return_value.connect.call_args_list,
                             [call(vps), call(vps), call(str(cli["SOCKET"]))])

    def test_tab_operations(self):
        nodes = [{"ref": "e1", "role": "textbox", "value": "secret"}, {"ref": "e2", "name": "", "label": "Go"}]
        result = self.call(["snapshot", "T"], "/tabs/T/snapshot?filter=interactive&maxTokens=2000", response={"nodes": nodes})
        self.assertEqual(result, "[e1] textbox\n[e2] element Go")
        self.assertEqual(self.call(["text", "T"], "/tabs/T/text?mode=raw&maxChars=8000", response={"text": "Done"}), "Done")
        self.call(["fill", "T", "e1", "query"], "/tabs/T/action", {"kind": "fill", "ref": "e1", "text": "query"})
        self.call(["select", "T", "e3", "Blue"], "/tabs/T/action", {"kind": "select", "ref": "e3", "text": "Blue"})
        self.call(["click", "T", "e2"], "/tabs/T/action", {"kind": "click", "ref": "e2"})
        self.call(["close", "T"], "/tabs/T/close", {})

    def test_paused_unavailable_and_redirect(self):
        for status, message in [(423, "paused"), (503, "unavailable"), (302, "refused")]:
            with self.assertRaisesRegex(SystemExit, message):
                self.call(["close", "T"], "/tabs/T/close", {}, status=status)


if __name__ == "__main__":
    unittest.main()
