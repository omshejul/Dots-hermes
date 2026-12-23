"""Synthetic profiles only. SSH is replaced locally. GPG uses a throwaway home."""
from datetime import date, timedelta
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import backup
from source import capture, validate


class Tests(unittest.TestCase):
    def setUp(self):
        profile = tempfile.TemporaryDirectory()
        self.addCleanup(profile.cleanup)
        self.home = Path(profile.name).resolve()
        (self.home / ".codex").mkdir()
        self.root = self.home / ".hermes/memories"
        self.root.mkdir(parents=True, mode=0o700)
        self.epoch = self.root / ".forget-epoch"
        self.epoch.write_text("a"*32 + "\n")
        self.topic = self.root / "topics/plans/example.md"
        self.topic.parent.mkdir(parents=True)
        self.topic.write_text("A fictional plan")
        (self.root / "PROFILE.md").write_text("नमस्ते")
        self.day = date(2030, 1, 2)
        self.copies = self.home / "copies"
        self.copies.mkdir(mode=0o700)

    def test_only_approved_documents(self):
        (self.root / "other.md").write_text("omit")
        (self.root / "topics/.writing-123").write_text("omit")
        (self.root / "topics/INDEX-2.md").write_text("plans/example.md")
        self.assertEqual(json.loads(capture(self.root))["files"], {
            "PROFILE.md": "नमस्ते", "topics/plans/example.md": "A fictional plan",
            "topics/INDEX-2.md": "plans/example.md"})

    def test_links_and_bad_metadata(self):
        original = self.root / "PROFILE.md"
        self.topic.unlink()
        for link in (os.link, os.symlink):
            link(original, self.topic)
            with self.assertRaises((OSError, ValueError)):
                capture(self.root)
            self.topic.unlink()
        stub = self.root / "topics/linked"
        stub.symlink_to(self.home, target_is_directory=True)
        with self.assertRaises(OSError):
            capture(self.root)
        stub.unlink()
        self.epoch.write_text("unknown")
        with self.assertRaises(ValueError):
            capture(self.root)
        self.epoch.unlink()
        with self.assertRaises(OSError):
            capture(self.root)

    def test_corrupt_paths_and_forgetting_block_staging(self):
        plain = capture(self.root)
        for path in ("topics/../PROFILE.md", "topics/a/../../other", "/absolute.md", "private.md"):
            with self.assertRaises(ValueError):
                validate({"epoch":"a"*32, "files":{path:"bad"}})
        self.epoch.write_text("b"*32 + "\n")
        with self.assertRaises(ValueError):
            capture(self.root, plain)
        self.epoch.unlink()
        with self.assertRaises(OSError):
            capture(self.root, plain)
        self.assertFalse(list((self.home / ".codex").iterdir()))

    def test_age_pruning_offline_and_bad_pull(self):
        def snapshot(n):
            return self.copies / f"{self.day-timedelta(days=n)}.{'a'*32}.gpg"
        for n in (0, 6, 7):
            snapshot(n).write_bytes(b"sealed")
        with patch.object(backup, "remote", side_effect=OSError), self.assertRaises(OSError):
            backup.save(self.copies, "key", self.day)
        self.assertFalse(snapshot(7).exists())
        self.assertTrue(snapshot(6).exists())
        with patch.object(backup, "remote", return_value=b'{"files":'), self.assertRaises(ValueError):
            backup.save(self.copies, "key", self.day)
        self.assertEqual(snapshot(0).read_bytes(), b"sealed")

    def test_cli_refuses_unsafe_target_before_ssh(self):
        keyring = self.home / "keys"
        keyring.mkdir(mode=0o700)
        link = self.home / "link"
        link.symlink_to(self.copies, target_is_directory=True)
        with patch.dict(os.environ, GNUPGHOME=str(keyring)), patch.object(backup, "remote") as remote:
            with self.assertRaises(ValueError):
                backup.main("save", str(link), "a"*40)
            remote.assert_not_called()
            remote.side_effect = OSError
            with self.assertRaises(OSError):
                backup.main("save", str(self.copies), "a"*40)
            remote.assert_called_once_with("save")

    @unittest.skipUnless(Path("/opt/homebrew/bin/gpg").is_file(), "requires Mac GPG")
    def test_signed_snapshots_and_staging(self):
        keyring = self.home / "keys"
        keyring.mkdir(mode=0o700)
        env = patch.dict(os.environ, GNUPGHOME=str(keyring))
        env.start()
        self.addCleanup(env.stop)
        self.addCleanup(subprocess.run, ["/opt/homebrew/bin/gpgconf", "--kill", "gpg-agent"], check=True)
        gpg = ["/opt/homebrew/bin/gpg", "--batch", "--pinentry-mode", "loopback", "--passphrase", ""]
        backup.run(gpg + ["--quick-generate-key", "Fictional Test", "default", "default", "never"], b"")
        listing = backup.run(gpg + ["--with-colons", "--list-secret-keys"], b"").decode()
        key = next(x.split(":")[9] for x in listing.splitlines() if x.startswith("fpr:"))

        def fake_ssh(cmd, data):
            if cmd[0] == "/usr/bin/ssh":
                # Exercise the actual shell argument with no network access.
                cmd = ["/bin/sh", "-c", cmd[-1]]
            with patch.dict(os.environ, HOME=str(self.home)):
                return run(cmd, data)

        def copies():
            return sorted(self.copies.glob("*.gpg"))

        run = backup.run
        with patch.object(backup, "run", side_effect=fake_ssh):
            backup.save(self.copies, key, self.day)
            first, = copies()
            self.assertNotIn(b"A fictional plan", first.read_bytes())
            self.assertEqual(first.stat().st_mode & 0o777, 0o600)
            with self.assertRaises(subprocess.CalledProcessError):
                backup.read_snapshot(first, "a"*40)
            self.topic.write_text("Updated")
            path = Path(backup.remote("recover", backup.read_snapshot(first, key)).decode())
            self.assertEqual((path / "topics/plans/example.md").read_text(), "A fictional plan")
            self.assertEqual(self.topic.read_text(), "Updated")
            backup.save(self.copies, key, self.day)
            self.assertEqual(copies(), [first])
            self.assertEqual(backup.read_snapshot(first, key), capture(self.root))
            backup.save(self.copies, key, self.day + timedelta(days=1))
            self.assertEqual(len(copies()), 2)
            self.topic.unlink()
            first.write_bytes(b"corrupt ciphertext")
            prior = copies()[-1]
            backup.save(self.copies, key, self.day + timedelta(days=2))
            self.assertEqual(len(copies()), 3)
            path = Path(backup.remote("recover", backup.read_snapshot(prior, key)).decode())
            self.assertEqual((path / "topics/plans/example.md").read_text(), "Updated")
            self.assertFalse(self.topic.exists())
            first.write_bytes(prior.read_bytes())
            with self.assertRaises(ValueError):  # Renaming a signed copy cannot extend its lifetime.
                backup.read_snapshot(first, key)
            self.epoch.write_text("c"*32 + "\n")
            backup.save(self.copies, key, self.day + timedelta(days=2))
            latest, = copies()
            self.assertNotEqual(prior, latest)
            self.assertFalse(prior.exists())
            self.assertEqual(backup.read_snapshot(latest, key), capture(self.root))
