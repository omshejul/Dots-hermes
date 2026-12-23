"""Use disposable profiles only."""
import fcntl
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from . import topic_memory as tm


class Tests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.home = Path(self.temp.name)
        self.folder = self.home / "memories"
        self.topics = self.folder / "topics"
        self.epoch = self.folder / ".forget-epoch"

    def test_private_roundtrip_reorganize_and_remove(self):
        with tm.locked(self.home):
            self.assertEqual(tm.snapshot(self.home), {})
            tm.apply(self.home, {"plans/route.md": ["New decision"], "work/projects/team.md": ["Active"]})
            note = self.topics / "plans/route.md"
            self.assertEqual(note.stat().st_mode & 0o777, 0o600)
            self.assertEqual(note.parent.stat().st_mode & 0o777, 0o700)
            root = self.topics / "INDEX.md"
            self.assertIn("(plans/INDEX.md)", root.read_text())
            self.assertIn("(route.md)", (note.parent / "INDEX.md").read_text())
            self.assertNotIn("New decision", (note.parent / "INDEX.md").read_text())
            tm.apply(self.home, {"plans/route.md": [], "archive/route.md": ["Finished"]})
            self.assertFalse(note.parent.exists())
            self.assertNotIn("plans", root.read_text())
            self.assertFalse(self.epoch.exists())
        with tm.locked(self.home):
            self.assertEqual(tm.snapshot(self.home), {"archive/route.md": ["Finished"], "work/projects/team.md": ["Active"]})
            tm.apply(self.home, {"archive/route.md": [], "work/projects/team.md": []})
            self.assertFalse(self.topics.exists())

    def test_paginated_indexes_are_bounded_and_repaired(self):
        with tm.locked(self.home):
            data = {f"projects/work-{i}.md": [str(i)] for i in range(100)}
            tm.apply(self.home, data)
            folder = self.topics / "projects"
            pages = list(folder.glob("INDEX*.md"))
            self.assertEqual(len(pages), 3)
            self.assertTrue(all(len(p.read_text().splitlines()) <= 49 for p in pages))
            self.assertIn("(INDEX-2.md)", (folder / "INDEX.md").read_text())
            self.assertEqual(tm.snapshot(self.home), data)
            (folder / "INDEX.md").unlink()
            tm.apply(self.home, {k: [] for k in data if k != "projects/work-0.md"})
            self.assertEqual(list(folder.glob("INDEX*.md")), [folder / "INDEX.md"])
            self.assertIn("(work-0.md)", (folder / "INDEX.md").read_text())

    def test_invalid_batch_does_not_replace_other_notes(self):
        with tm.locked(self.home):
            valid = {"work.md": ["🌱" * 240] * 49}
            tm.apply(self.home, valid)
            for path in ("../other.md", "/other.md", "one//two.md", "x/../note.md", "x/INDEX.md", "index-2.md",
                         ".hidden.md", "a/b/c/d/note.md", "a"*49+".md", None, "shell.sh", "wrong.md/ok.md"):
                with self.assertRaises(ValueError):
                    tm.apply(self.home, {"work.md": ["Changed"], path: ["Bad"]})
            for bad in (["x"]*50, ["x"*241], ["a\nb"], ["  "], [1], [None], "a", None):
                with self.assertRaises(ValueError):
                    tm.apply(self.home, {"work.md": [], "bad.md": bad})
            self.assertEqual(tm.snapshot(self.home), valid)

    def test_clear_only_topics_and_rotate_even_when_empty(self):
        with tm.locked(self.home):
            profile = self.folder / "PROFILE.md"
            profile.write_text("keep")
            tm.apply(self.home, {"a/b/c/note.md": ["Forget this"]})
            tm.clear(self.home)
            first = self.epoch.read_text()
            self.assertRegex(first, r"^[0-9a-f]{32}\n$")
            self.assertEqual(self.epoch.stat().st_mode & 0o777, 0o600)
            self.assertFalse(self.topics.exists())
            self.assertEqual(profile.read_text(), "keep")
            tm.clear(self.home)
            self.assertNotEqual(first, self.epoch.read_text())

    def test_reject_symlinks_hardlinks_and_special_files_before_writes(self):
        outside = self.home / "other"
        outside.write_text("keep")
        self.folder.symlink_to(self.home)
        with self.assertRaises((OSError, ValueError)), tm.locked(self.home):
            self.fail("Followed a linked memory root")
        self.folder.unlink()
        with tm.locked(self.home):
            tm.apply(self.home, {"note.md": ["Keep"]})
            for name, make in (("link", lambda p: p.symlink_to(self.home)),
                               ("extra.md", lambda p: os.link(outside, p)),
                               ("secret.md", lambda p: p.symlink_to(outside)),
                               ("pipe.md", os.mkfifo)):
                path = self.topics / name
                make(path)
                with self.assertRaises(ValueError):
                    tm.snapshot(self.home)
                with self.assertRaises(ValueError):
                    tm.apply(self.home, {"note.md": ["Changed"]})
                with self.assertRaises(ValueError):
                    tm.clear(self.home)
                path.unlink()
            self.epoch.symlink_to(outside)
            with self.assertRaises(ValueError):
                tm.clear(self.home)
            self.assertEqual(tm.snapshot(self.home), {"note.md": ["Keep"]})
            self.assertEqual(outside.read_text(), "keep")
        with self.assertRaises(ValueError), tm.locked(self.home):
            self.fail("Allowed a reset with an invalid deletion marker")

    def test_shared_lock_and_failed_write(self):
        with tm.locked(self.home):
            fd = os.open(self.folder, os.O_RDONLY | os.O_DIRECTORY)
            try:
                with self.assertRaises(BlockingIOError):
                    fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            finally:
                os.close(fd)
            tm.apply(self.home, {"note.md": ["Old"]})
            with patch.object(os, "replace", side_effect=OSError), self.assertRaises(OSError):
                tm.apply(self.home, {"note.md": ["New"]})
            self.assertEqual(tm.snapshot(self.home), {"note.md": ["Old"]})
            self.assertFalse(list(self.topics.glob(".menaka-writing-*")))
            stale = self.folder / (".menaka-writing-" + "1"*32)
            stale.write_text("abandoned")
        with tm.locked(self.home):
            self.assertFalse(stale.exists())
