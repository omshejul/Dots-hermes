"""Offline tests. All Git objects, deployment files and gateway responses are synthetic."""

import io
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from types import SimpleNamespace

import menaka_server as release


TARGET = "a" * 40
DISPATCH = "server/phone-only/dispatch.py"
ADAPTER = "server/hermes-plugin-dots/adapter.py"
SKILL = "server/skills/whatsapp/SKILL.md"
ADDED = "server/hermes-plugin-dots/album.py"


class Fixture(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name).resolve()

    def mock(self, obj, name, *args, **kwargs):
        p = patch.object(obj, name, *args, **kwargs)
        self.addCleanup(p.stop)
        return p.start()


class Boundaries(Fixture):
    def test_user_input(self):
        baseline = self.mock(release, "baseline")
        for args in ([], ["check"], ["shell", TARGET], ["publish", TARGET, "extra"],
                     ["publish", TARGET + "\n"], ["check", "-a" * 20], ["publish", "HEAD"]):
            with self.assertRaises(RuntimeError):
                release.main(args)
        baseline.assert_not_called()
        self.assertEqual(len(release.BROKER), 4)
        self.assertEqual(len(release.GATEWAY), len(release.PLUGIN_FILES) + 1)
        self.assertEqual(release.FILES[SKILL][1], 0o600)
        for path, mode in release.BROKER.values():
            self.assertEqual(path.parent, Path("/usr/local/lib/menaka-phone"))
            self.assertEqual(mode, 0o755)
        with self.assertRaises(RuntimeError):
            release.manage("server/phone-only/technical-repairs.json", b"old", b"new", 0o755)

    def test_service_accounts_and_environment(self):
        self.mock(release.pwd, "getpwnam", return_value=SimpleNamespace(pw_uid=1031))
        runner = self.mock(subprocess, "run")
        self.mock(release, "healthy")
        release.run(release.BUILD, "/usr/bin/python3", home=self.root, offline=True)
        args = runner.call_args.args[0]
        self.assertEqual(args[:9], ["/usr/bin/unshare", "--net", "--", "/usr/sbin/runuser",
                                    "-u", "menaka-build", "--", "/usr/bin/env", "-i"])
        self.assertIn("HOME=" + str(self.root), args)
        self.assertEqual(runner.call_args.kwargs["env"], {"PATH": "/usr/bin:/bin"})
        release.restart()
        args = runner.call_args.args[0]
        self.assertEqual(args[:4], ["/usr/sbin/runuser", "-u", "shruti-codex", "--"])
        self.assertIn("XDG_RUNTIME_DIR=/run/user/1031", args)
        self.assertEqual(args[-4:], ["/usr/bin/systemctl", "--user", "restart", "shruti-hermes.service"])
        with self.assertRaises(RuntimeError):
            release.gateway_worker(["idle"])

    def test_health_requires_literal_ok(self):
        connection = self.mock(release.http.client, "HTTPConnection")
        relay = self.mock(release.socket, "socket")
        response = connection.return_value.getresponse.return_value
        response.status = 200
        for body in (b'{"ok":1}', b'{"ok":false}', b'oops', b'[]'):
            response.read.return_value = body
            with self.assertRaises(RuntimeError):
                release.healthy()
        response.read.return_value = b'{"ok":true}'
        release.healthy()
        connection.assert_called_with("127.0.0.1", 8787, timeout=2)
        relay.assert_called_with(release.socket.AF_UNIX, release.socket.SOCK_STREAM)
        relay.return_value.connect.assert_called_with("/run/shruti-dots.sock")
        connection.return_value.request.assert_called_with("GET", "/dots/health")
        relay.return_value.connect.side_effect = FileNotFoundError()
        with self.assertRaisesRegex(RuntimeError, "health check failed"):
            release.healthy()

    def test_idle_requires_running_connected_and_no_work(self):
        self.mock(release.os, "geteuid", return_value=1031)
        self.mock(release.pwd, "getpwnam", return_value=SimpleNamespace(pw_uid=1031))
        self.mock(release, "directory")
        read = self.mock(release, "read")
        ok = dict(gateway_state="running", active_agents=0, platforms={"dots": {"state": "connected"}})
        read.return_value = (json.dumps(ok).encode(), 0o600)
        release.gateway_worker(["idle"])
        for change in (dict(active_agents=1), dict(active_agents=False), dict(active_work=["busy"]),
                       dict(gateway_state="down"), dict(platforms={"dots": {"state": "offline"}})):
            read.return_value = (json.dumps(dict(ok, **change)).encode(), 0o600)
            with self.assertRaises(RuntimeError):
                release.gateway_worker(["idle"])

    def test_unsafe_paths_and_failed_rename(self):
        original = self.root / "file"
        original.write_bytes(b"keep")
        link = self.root / "link"
        link.symlink_to(original)
        with self.assertRaises(OSError):
            release.read(link)
        with self.assertRaises(RuntimeError):
            release.directory(link, os.geteuid())
        link.unlink()
        os.link(original, link)
        with self.assertRaises(RuntimeError):
            release.read(link)
        self.mock(os, "replace", side_effect=OSError("synthetic"))
        with self.assertRaises(OSError):
            release.atomic(original, b"bad", 0o755)
        self.assertEqual(original.read_bytes(), b"keep")
        self.assertEqual(set(self.root.iterdir()), {original, link})

    def test_root_requires_trusted_parent_chain(self):
        folder = SimpleNamespace(st_mode=stat.S_IFDIR | 0o755, st_uid=0)
        writable = SimpleNamespace(st_mode=stat.S_IFDIR | 0o775, st_uid=0)
        self.mock(Path, "lstat", side_effect=[folder, writable, folder])
        with self.assertRaisesRegex(RuntimeError, "unsafe directory"):
            release.directory(Path("/parent/broker"), 0)


class Checkout(Fixture):
    """Redirect the fixed remote to a disposable local Git repository, never the network."""

    def git(self, *args):
        return subprocess.check_output(["git", "-c", "protocol.allow=never", "-c", "protocol.file.allow=always",
                                        "-c", "user.name=Fixture", "-c", "user.email=test@example.org", *args],
                                       cwd=self.remote, stderr=subprocess.PIPE,
                                       env={"PATH": os.environ["PATH"], "GIT_CONFIG_NOSYSTEM": "1",
                                            "GIT_CONFIG_GLOBAL": os.devnull})

    def commit(self):
        self.git("add", ".")
        self.git("commit", "-qm", "fixture")
        return self.git("rev-parse", "HEAD").decode().strip()

    def setUp(self):
        super().setUp()
        self.remote = self.root / "remote"
        self.remote.mkdir()
        self.git("init", "-q", "-b", "main")
        for src in release.FILES:
            if src != ADDED:
                path = self.remote / src
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"old")
        self.installer = self.remote / "server/install.sh"
        self.installer.write_text("PLUGIN_FILES=(" + " ".join(release.PLUGIN_FILES) + ")\n")
        self.previous = self.commit()
        (self.remote / ADDED).write_bytes(b"added")
        (self.remote / DISPATCH).write_bytes(b"new")
        (self.remote / "server/phone-only/technical-repairs.json").write_bytes(b"ignored")
        self.target = self.commit()

    def test_git_blobs_only_and_installer_mismatch(self):
        self.assertEqual(release.changes(self.git, self.previous, self.target),
                         {ADDED: (None, b"added"), DISPATCH: (b"old", b"new")})
        (self.remote / ADDED).unlink()
        (self.remote / ADDED).symlink_to("adapter.py")
        with self.assertRaisesRegex(RuntimeError, "type or size"):
            release.changes(self.git, self.previous, self.commit())
        (self.remote / ADDED).unlink()
        (self.remote / ADDED).write_bytes(b"added")
        self.installer.write_text("PLUGIN_FILES=(unreviewed.py)")
        with self.assertRaisesRegex(RuntimeError, "allowlists"):
            release.changes(self.git, self.previous, self.commit())

    def test_checkout_guards_and_cleanup(self):
        work = self.root / "build"
        work.mkdir(mode=0o700)
        self.mock(release, "WORK", work)
        self.mock(release.pwd, "getpwnam",
                  side_effect=lambda u: SimpleNamespace(pw_uid=os.getuid() if u == release.BUILD else 59999))

        def build(user, exe, *args, home, **kwargs):
            self.assertEqual(user, release.BUILD)
            self.assertEqual(home.parent, work)
            if exe == "/usr/bin/git":
                if args[0] == "clone":
                    self.assertEqual(args[-2], release.REPO)
                    self.assertIn("main", args)
                return self.git(*(self.remote if arg == release.REPO else arg for arg in args))
            if exe == "/usr/bin/mkdir":
                home.mkdir()
            elif exe == "/usr/bin/rm":
                shutil.rmtree(home)
            else:
                self.assertEqual(exe, "/usr/bin/python3")
                self.assertEqual(args[:4], ("-I", "-B", "-S", "-c"))
                self.assertTrue(kwargs["offline"])
                if failure == "dirty":
                    (args[-1] / "untracked").touch()
                if failure == "moved":
                    (self.remote / "later").touch()
                    self.commit()
                if failure == "test":
                    raise subprocess.CalledProcessError(1, "fixture")

        self.mock(release, "run", side_effect=build)
        for failure, error in (("dirty", "dirty checkout"), ("test", "offline test"), ("moved", "origin/main")):
            with self.assertRaisesRegex(RuntimeError, error):
                release.tested_changes(self.previous, self.target)
            self.assertEqual(list(work.iterdir()), [])


class Rollout(Fixture):
    def setUp(self):
        super().setUp()
        self.state = self.root / "state"
        self.mock(release, "STATE", self.state)
        self.mock(release, "directory")  # The fixture is user-owned under a shared temp directory.
        self.mock(release, "healthy")
        self.idle = self.mock(release, "idle")
        self.restart = self.mock(release, "restart")
        self.plan = {DISPATCH: (b"old", b"new"), ADDED: (None, b"added"), SKILL: (b"old", b"skill")}
        self.changes = self.mock(release, "tested_changes", return_value=self.plan)
        self.paths = {src: self.root / path.name for src, (path, _) in release.FILES.items()}
        files = {src: (self.paths[src], mode) for src, (_, mode) in release.FILES.items()}
        self.mock(release, "BROKER", {src: files[src] for src in release.BROKER})
        self.mock(release, "GATEWAY", {src: files[src] for src in release.GATEWAY})
        self.mock(release, "FILES", files)
        for src in (SKILL, DISPATCH):
            self.paths[src].write_bytes(b"old")
            self.paths[src].chmod(0o640)
        self.paths[ADAPTER].write_bytes(b"local customization")
        self.mock(release, "run", side_effect=self.worker)

    def worker(self, user, *args, data, capture):
        self.assertEqual(user, release.USER)
        self.assertEqual(args[:5], ("/usr/bin/python3", "-I", "-B", "-S", release.__file__))
        with patch.object(release.pwd, "getpwnam", return_value=SimpleNamespace(pw_uid=os.geteuid())), \
                patch.object(sys, "stdin", SimpleNamespace(buffer=io.BytesIO(data))), \
                patch.object(sys, "stdout", io.StringIO()) as output:
            release.gateway_worker(list(args[5:]))
            return output.getvalue().encode()

    def unchanged(self):
        self.assertEqual(self.paths[DISPATCH].read_bytes(), b"old")
        self.assertEqual(self.paths[SKILL].read_bytes(), b"old")
        self.assertEqual(stat.S_IMODE(self.paths[SKILL].stat().st_mode), 0o640)
        self.assertFalse(self.paths[ADDED].exists())
        self.assertEqual(release.baseline(), release.INITIAL)

    def test_check_idle_and_drift(self):
        release.main(["check", TARGET])
        self.unchanged()
        self.assertFalse(self.state.exists())
        self.idle.side_effect = RuntimeError("busy")
        with self.assertRaisesRegex(RuntimeError, "busy"):
            release.main(["publish", TARGET])
        self.unchanged()
        self.assertFalse(self.state.exists())
        self.paths[SKILL].write_bytes(b"custom")
        with self.assertRaisesRegex(RuntimeError, "drift"):
            release.main(["publish", TARGET])
        self.assertEqual(self.paths[DISPATCH].read_bytes(), b"old")
        self.assertEqual(self.paths[SKILL].read_bytes(), b"custom")
        self.restart.assert_not_called()

    def test_publish_backup_modes_and_noop(self):
        release.main(["publish", TARGET])
        self.restart.assert_called_once()
        self.assertEqual(release.baseline(), TARGET)
        backup, = self.state.glob(TARGET + "-*")
        self.assertEqual(stat.S_IMODE(backup.stat().st_mode), 0o700)
        self.assertEqual((backup / "dispatch.py").read_bytes(), b"old")
        self.assertEqual(stat.S_IMODE((backup / "SKILL.md").stat().st_mode), 0o600)
        for src, (_, data) in self.plan.items():
            self.assertEqual(self.paths[src].read_bytes(), data)
            self.assertEqual(stat.S_IMODE(self.paths[src].stat().st_mode), release.FILES[src][1])
        self.assertEqual(self.paths[ADAPTER].read_bytes(), b"local customization")
        self.changes.return_value = {}
        release.main(["publish", "b" * 40])
        self.changes.assert_called_with(TARGET, "b" * 40)
        self.assertEqual(release.baseline(), "b" * 40)
        self.restart.assert_called_once()

    def test_unhealthy_restores_files_and_restarts_previous(self):
        self.restart.side_effect = [RuntimeError("unhealthy"), None]
        with self.assertRaisesRegex(RuntimeError, "unhealthy"):
            release.main(["publish", TARGET])
        self.unchanged()
        self.assertEqual(self.restart.call_count, 2)

    def test_busy_before_restart_rolls_back_without_interrupting_turn(self):
        self.idle.side_effect = [None, RuntimeError("busy")]
        with self.assertRaisesRegex(RuntimeError, "busy"):
            release.main(["publish", TARGET])
        self.unchanged()
        self.restart.assert_not_called()

    def test_drift_during_rollback_preserves_new_edit_and_reports_failure(self):
        def restart():
            self.paths[SKILL].write_bytes(b"concurrent edit")
            raise RuntimeError("unhealthy")

        self.restart.side_effect = restart
        with self.assertRaisesRegex(RuntimeError, "rollback incomplete.*SKILL.md"):
            release.main(["publish", TARGET])
        self.assertEqual(self.paths[SKILL].read_bytes(), b"concurrent edit")
        self.assertEqual(self.paths[DISPATCH].read_bytes(), b"old")
        self.assertFalse(self.paths[ADDED].exists())
        self.assertEqual(release.baseline(), release.INITIAL)

    def test_partial_write_failure_rolls_back_without_restart(self):
        atomic = release.atomic

        def fail_after_write(path, data, mode):
            atomic(path, data, mode)
            if path == self.paths[ADDED] and data is not None:
                raise OSError("lost response")

        self.mock(release, "atomic", side_effect=fail_after_write)
        with self.assertRaisesRegex(OSError, "lost response"):
            release.main(["publish", TARGET])
        self.unchanged()
        self.restart.assert_not_called()


if __name__ == "__main__":
    unittest.main()
