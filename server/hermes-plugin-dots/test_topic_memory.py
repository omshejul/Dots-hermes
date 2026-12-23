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

    def test_browser_is_read_only_even_before_setup_and_during_a_write(self):
        self.assertEqual(tm.browse(self.home, "list", ""), dict(ok=True, entries=[]))
        self.assertFalse(self.folder.exists())
        with tm.locked(self.home):
            tm.apply(self.home, {"a/b/c/show.md": ["April 🎨"]})
            self.assertEqual(tm.browse(self.home, "read", "topics/a/b/c/show.md"), dict(ok=False, error="busy"))
        stale = self.folder / (".menaka-writing-" + "1"*32)
        stale.write_text("abandoned")
        names = ["CONTINUITY.md", "MEMORY.md", "PROFILE.md", "REFLECTION.md", "USER.md"]
        for name in names:
            (self.folder / name).write_text("Action plan")
        (self.folder / "other.md").write_text("private")
        self.epoch.write_text("private")
        expected = [dict(name="topics", kind="folder")] + [dict(name=n, kind="file") for n in names]
        self.assertEqual(tm.browse(self.home, "list", ""), dict(ok=True, entries=expected))
        self.assertEqual(tm.browse(self.home, "read", "USER.md"), dict(ok=True, text="Action plan"))
        self.assertEqual(tm.browse(self.home, "read", "topics/a/b/c/show.md"), dict(ok=True, text="April 🎨\n"))
        self.assertEqual(stale.read_text(), "abandoned")
        self.assertEqual(self.epoch.read_text(), "private")

    def test_browser_lists_one_level_without_loading_contents(self):
        with tm.locked(self.home):
            tm.apply(self.home, {f"plans/item-{n:02d}.md": ["Secret content"] for n in range(50)}
                     | {"plans/visits/note.md": ["Another"]})
        with patch.object(tm, "_read", side_effect=AssertionError):
            first = tm.browse(self.home, "list", "topics/plans")
            self.assertEqual(first["entries"][0], dict(name="visits", kind="folder"))
            self.assertEqual(first["next_offset"], 50)
            last = tm.browse(self.home, "list", "topics/plans", first["next_offset"])
            self.assertNotIn("next_offset", last)
            self.assertEqual(first["entries"][1:] + last["entries"],
                             [dict(name=f"item-{n:02d}.md", kind="file") for n in range(50)])
        with tm.locked(self.home):
            tm.apply(self.home, {"plans/visits/note.md": []})
        for action, path in (("list", "topics/plans/visits"), ("read", "topics/plans/visits/note.md")):
            self.assertEqual(tm.browse(self.home, action, path), dict(ok=False, error="missing"))

    def test_browser_rejects_unsafe_or_hidden_entries(self):
        outside = self.home / "other.md"
        outside.write_text("private")
        self.folder.symlink_to(self.home)
        self.assertFalse(tm.browse(self.home, "list", "")["ok"])
        self.folder.unlink()
        self.folder.mkdir(mode=0o700)
        self.topics.mkdir(mode=0o700)
        (self.folder / "PROFILE.md").symlink_to(outside)
        os.link(outside, self.topics / "extra.md")
        (self.topics / "outside").symlink_to(self.home)
        os.mkfifo(self.topics / "pipe.md")
        for name in ("INDEX.md", "INDEX-2.md", "index.md", "index-2.md", ".hidden.md", "note.txt"):
            (self.topics / name).write_text("private")
        self.assertEqual(tm.browse(self.home, "list", "topics"), dict(ok=True, entries=[]))
        self.assertEqual(tm.browse(self.home, "list", "")["entries"], [dict(name="topics", kind="folder")])
        for path in ("PROFILE.md", "../other.md", "other.md", str(outside), "topics/../PROFILE.md",
                     "topics/outside/other.md", "topics//item.md", "topics/a/b/c/d", "topics/a/b/c/d/bad.md",
                     ".forget-epoch", None, [], *("topics/" + p.name for p in self.topics.iterdir())):
            for action in ("read", "list"):
                result = tm.browse(self.home, action, path)
                self.assertFalse(result["ok"], path)
                self.assertNotIn("private", str(result))

    def test_browser_limits_and_malformed_inputs(self):
        self.folder.mkdir(mode=0o700)
        note = self.folder / "MEMORY.md"
        note.write_bytes(b"x" * (tm._MAX_BYTES + 1))
        self.assertEqual(tm.browse(self.home, "read", note.name), dict(ok=False, error="too_large"))
        for data in (b"bad\xff", b"bad\x00"):
            note.write_bytes(data)
            self.assertEqual(tm.browse(self.home, "read", note.name), dict(ok=False, error="unavailable"))
        for offset in (True, -1, 1.5, "3"):
            self.assertFalse(tm.browse(self.home, "list", "", offset)["ok"])
        for action in ("save", "forget", "remove", {}, None):
            self.assertFalse(tm.browse(self.home, action, note.name)["ok"])
        self.assertEqual(note.read_bytes(), b"bad\x00")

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
