import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("menaka_t3", HERE.parent / "menaka_t3.py")
local = importlib.util.module_from_spec(spec)
spec.loader.exec_module(local)


class LocalT3(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.home = Path(folder.name).resolve()
        self.pin = self.home / "pin.json"
        self.pin.write_text('{"thread_id":"mcp:private"}')
        for key, value in (("HOME", self.home), ("PIN", self.pin)):
            mock = patch.object(local, key, value)
            mock.start()
            self.addCleanup(mock.stop)

    def test_gateway_executes_in_host_session(self):
        (self.home / ".hermes/workspace").mkdir(parents=True)
        env = dict(os.environ, HOME=str(self.home), DBUS_SESSION_BUS_ADDRESS="test-bus",
                   GOG_ACCESS_TOKEN="private", GOG_KEYRING_PASSWORD="private")
        probe = """set -eu
test "$HERMES_HOME" = "$HOME/.hermes"
test "$CODEX_HOME" = "$HERMES_HOME/codex"
test "$PWD" = "$HERMES_HOME/workspace"
test "${PATH%%:*}" = /usr/local/lib/menaka-phone/bin
test "$DBUS_SESSION_BUS_ADDRESS" = test-bus
test -z "${GOG_ACCESS_TOKEN-}${GOG_KEYRING_PASSWORD-}"
echo "$$"
"""
        with subprocess.Popen(["/bin/sh", HERE/"gateway", "/bin/sh", "-c", probe],
                              stdout=subprocess.PIPE, env=env) as proc:
            output = proc.communicate(timeout=5)[0]
            self.assertEqual(proc.returncode, 0)
            self.assertEqual(int(output), proc.pid)

    def test_login_path_applies_only_to_menaka(self):
        env = dict(HOME=str(self.home), PATH="/usr/bin:/bin")
        for hermes, codex, expected in ((False, False, False), (True, False, False),
                                        (False, True, False), (True, True, True)):
            env["HERMES_HOME"] = str(self.home / ".hermes") if hermes else ""
            env["CODEX_HOME"] = str(self.home / ".hermes/codex") if codex else ""
            path = subprocess.check_output(
                ["/bin/sh", "-c", '. "$1"; echo "$PATH"', "sh", HERE / "menaka.profile"],
                env=env, text=True).strip()
            self.assertEqual(path, ("/usr/local/lib/menaka-phone/bin:" if expected else "") + env["PATH"])

    @patch("subprocess.run")
    def test_start_with_stdin_and_track(self, run):
        root = self.home / "Work"
        (root / "Sample").mkdir(parents=True)
        (root / "linked").symlink_to(self.home)
        run.return_value.stdout = b'{"threadId":"mcp:mock"}'
        local.handoff("start", "Sample", "research")
        run.assert_called_once_with([self.home / ".local/bin/t3", "thread", "start",
                                     str(root / "Sample"), "-", "--json"],
                                    cwd=self.home, input=b"research", capture_output=True, check=True, timeout=15)
        self.assertTrue((self.home / ".hermes/heartbeat-threads/mcp:mock").is_file())
        run.reset_mock()
        for args in (("start", "linked"), ("start", "../out"), ("start", "/tmp"),
                     ("send", "--help"), ("send", "../out"), ("send", "mcp:private"), ("auth", "login")):
            with self.assertRaises(ValueError):
                local.handoff(*args, "example")
        with self.assertRaises(ValueError):
            local.handoff("start", "Sample", " ")
        run.assert_not_called()

    @patch("subprocess.run")
    def test_send_preserves_id_and_never_answers_questions(self, run):
        ident = "thread:project:mcp%3Asample:ab"
        state = dict(threadId=ident, status="completed", pendingRequestCount=0, runtimeMode="full-access")
        for override in (dict(status="running"), dict(waitingForInput=True), dict(pendingRequestCount=1),
                         dict(threadId="mcp:private"), dict(runtimeMode="auto"), dict(readOnly=True),
                         dict(activeRunId="new"), dict(pendingQuestionRequestIds=["pending"])):
            run.return_value.stdout = json.dumps({"thread": state | override}).encode()
            with self.assertRaises(ValueError):
                local.handoff("send", ident, "brief")
            self.assertEqual(run.call_args.args[0][2], "show")
        run.reset_mock()
        run.return_value.stdout = json.dumps({"thread": state}).encode()
        with patch.object(Path, "touch", side_effect=OSError):
            self.assertEqual(local.handoff("send", ident, "brief"), {"thread": state})
        self.assertEqual(run.call_count, 2)
        self.assertEqual(run.call_args.args[0][1:], ["thread", "send", ident, "-", "--json"])
        self.assertEqual(run.call_args.kwargs["input"], b"brief")
