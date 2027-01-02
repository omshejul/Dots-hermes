import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import tomllib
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

    def test_gateway_provisions_only_missing_handoff_decisions(self):
        profile = self.home / ".hermes"
        (profile / "workspace").mkdir(parents=True)
        config = profile / "codex/config.toml"
        config.parent.mkdir()
        server = (f'[mcp_servers.menaka_personal]\ncommand = "{profile}/t3-venv/bin/python"\n'
                  f'args = ["{profile}/plugins/dots/personal_tools.py"]\n')
        env = dict(HOME=str(self.home), PATH=f"{Path(sys.executable).parent}:/usr/bin:/bin")

        def start():
            result = subprocess.run([HERE / "gateway", "/bin/sh", "-c", "echo started"],
                                    env=env, capture_output=True, check=True, timeout=5)
            self.assertEqual(result.stdout, b"started\n")
            self.assertNotIn(b"private", result.stderr)
            return config.read_text()

        original = server + ('[mcp_servers.menaka_personal.env]\nKEY = "private"\n'
                             '[mcp_servers.menaka_personal.tools.other]\napproval_mode = "prompt"')
        config.write_text(original)
        config.chmod(0o600)
        repaired = start()
        self.assertTrue(repaired.startswith(original))
        self.assertEqual(tomllib.loads(repaired)["mcp_servers"]["menaka_personal"]["tools"], {
            "phone_clock": {"approval_mode": "approve"}, "other": {"approval_mode": "prompt"}, "delegate_work": {"approval_mode": "approve"},
            "technical_consult": {"approval_mode": "approve"}, "request_secret": {"approval_mode": "approve"},
            "instagram_reply": {"approval_mode": "approve"}, "instagram_react": {"approval_mode": "approve"},
            "instagram_get_media": {"approval_mode": "approve"},
            "instagram_continue_in_app": {"approval_mode": "approve"}, "edit_my_message": {"approval_mode": "approve"},
            "private_notes": {"approval_mode": "approve"}, "search_conversations": {"approval_mode": "approve"}})
        self.assertEqual(config.stat().st_mode & 0o777, 0o600)
        self.assertEqual(start(), repaired)

        config.write_text(original)
        config.chmod(0o644)
        self.assertEqual(start(), original)
        config.chmod(0o600)
        moved = config.rename(config.with_suffix(".backup"))
        config.symlink_to(moved)
        self.assertEqual(start(), original)
        config.unlink()
        moved.rename(config)

        refusal = '[mcp_servers.menaka_personal.tools.delegate_work]\napproval_mode = "deny"\n'
        config.write_text(server + refusal)
        tools = tomllib.loads(start())["mcp_servers"]["menaka_personal"]["tools"]
        self.assertEqual(tools["delegate_work"]["approval_mode"], "deny")
        self.assertEqual(tools["technical_consult"]["approval_mode"], "approve")
        for content in (server.replace("personal_tools.py", "other.py"), server + 'enabled = false',
                        server + 'enabled_tools = []', server + 'default_tools_approval_mode = "deny"',
                        server + 'disabled_tools = ["phone_clock","technical_consult","request_secret","private_notes","search_conversations","instagram_reply","instagram_react","instagram_get_media","instagram_continue_in_app","edit_my_message"]\n' + refusal.replace("deny", "prompt"),
                        server + 'tools = {}', server + 'invalid = "private'):
            with self.subTest(content=content):
                config.write_text(content)
                self.assertEqual(start(), content)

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
