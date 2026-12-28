import http.client
import importlib.util
import json
from pathlib import Path
import socket
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest
from unittest import mock

SOURCE = Path(__file__).with_name("viewer.py")
spec = importlib.util.spec_from_file_location("viewer", SOURCE)
viewer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(viewer)


class ViewerTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(dir="/tmp")
        self.addCleanup(temp.cleanup)
        self.root = root = Path(temp.name)
        self.viewer = root / "viewer.py"
        self.viewer.write_bytes(SOURCE.read_bytes())
        dots = root / "platforms/dots"
        (dots / "files").mkdir(parents=True)
        (dots / "voice").mkdir()
        (dots / "files/a.png").write_bytes(b"png")
        (dots / "files/b.html").write_bytes(b"<script>")
        (dots / "secret").write_text("no")
        (root / "site").mkdir()
        (root / "site/index.html").write_text("page")
        self.db = db = sqlite3.connect(dots / "history.db")
        self.addCleanup(db.close)
        db.execute("PRAGMA journal_mode=WAL")
        db.execute("CREATE TABLE events(seq INTEGER PRIMARY KEY, id TEXT, data TEXT, chat TEXT)")
        for seq, (ident, chat, extra) in enumerate([
                ("one", "owner", {}), ("two", "owner", dict(file="a.png", mime="image/png")),
                ("three", "owner", dict(file="b.html", mime="text/html")),
                ("four", "owner", dict(file="../secret", mime="image/png")),
                ("old", "retired", dict(file="a.png", mime="image/png"))], 1):
            db.execute("INSERT INTO events VALUES(?,?,?,?)", (seq, ident, json.dumps(dict(id=ident, **extra)), chat))
        db.commit()
        ig = sqlite3.connect(root / "instagram.db")
        ig.execute("CREATE TABLE messages(role TEXT,id TEXT,direction TEXT,text TEXT,url TEXT,ts INTEGER)")
        ig.executemany("INSERT INTO messages VALUES(?,?,?,?,?,?)", [
            ("owner", "1", "in", "reel\nlook\nCaption: A cat\nnaps", "https://www.instagram.com/reel/x/", 1),
            ("owner", "2", "out", "reel\nis a word here", "", 2), ("friend", "3", "in", "text\nhi", "", 3),
            ("owner", "reaction-1", "out", "❤️", "", 4), ("owner", "5", "in", "reaction\n😂", "", 5)])
        ig.commit()
        ig.close()
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            self.port = probe.getsockname()[1]
        (root / "devices.json").write_text(json.dumps(dict(host="mini.example.ts.net:8444", devices={"100.64.0.1": "Phone"})))
        self.before = self.stored()
        self.process = self.start()
        self.key = self.line.strip().partition("?")[2]
        self.addCleanup(self.close, self.process)

    def stored(self):
        return {p: p.read_bytes() for p in self.root.rglob("*.db")}

    def start(self):
        process = subprocess.Popen([sys.executable, "-I", "-B", self.viewer, "--home", self.root, "--site", self.root / "site",
                                    "--port", str(self.port)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        self.line = process.stdout.readline()
        return process

    def close(self, process):
        if not process.stdin.closed:
            process.stdin.close()
        process.wait(5)
        process.stdout.close()

    def get(self, path, method="GET", **headers):
        connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        for _ in range(100):  # The link is printed just before the port opens.
            try:
                connection.connect()
                break
            except OSError:
                time.sleep(.05)
        connection.request(method, path, headers={"Cookie": "other=1; menaka_viewer=" + self.key, **headers})
        response = connection.getresponse()
        body = response.read()
        connection.close()
        return response, body

    def test_chats_are_separate_paged_and_unchanged(self):
        page = json.loads(self.get("/chats/api/app?limit=2")[1])
        self.assertEqual(([e["id"] for e in page["events"]], page["more"]), (["three", "four"], True))
        self.assertEqual([e["id"] for e in json.loads(self.get("/chats/api/app")[1])["events"]], ["one", "two", "three", "four"])
        owner = json.loads(self.get("/chats/api/instagram/owner")[1])["messages"]
        self.assertEqual([(m["kind"], m["text"], m["caption"]) for m in owner],
                         [("reel", "look", "A cat\nnaps"), ("text", "reel\nis a word here", ""), ("reaction", "❤️", ""),
                          ("reaction", "😂", "")])
        self.assertEqual([m["id"] for m in json.loads(self.get("/chats/api/instagram/friend")[1])["messages"]], ["3"])
        self.assertEqual(self.stored(), self.before)

    def test_refresh_only_sends_changes(self):
        seen = self.get("/chats/api/app")[0].headers["X-Version"]
        self.assertEqual(self.get("/chats/api/app", **{"X-Seen": seen})[0].status, 204)
        self.db.execute("""UPDATE events SET data='{"id":"one","text":"edited"}' WHERE seq=1""")
        self.db.commit()
        self.assertEqual(self.get("/chats/api/app", **{"X-Seen": seen})[0].status, 200)

    def test_files_stay_inside_their_folder(self):
        response, body = self.get("/chats/file/two")
        self.assertEqual((response.status, response.headers["Content-Type"], body), (200, "image/png", b"png"))
        self.assertEqual(self.get("/chats/file/three")[0].headers["Content-Disposition"], "attachment")
        for path in ("/chats/file/four", "/chats/file/old", "/chats/file/none", "/../instagram.db", "/%2e%2e/instagram.db", "/chats/api/instagram/x"):
            self.assertEqual(self.get(path)[0].status, 404, path)

    def test_previews_come_only_from_shared_posts_and_are_kept(self):
        page = b'<img class="EmbeddedMediaImage" src="https://scontent.cdninstagram.com/a.jpg?x=1&amp;y=2">'
        db = sqlite3.connect(self.root / "instagram.db")
        db.executemany("INSERT INTO messages VALUES('owner',?,'in','reel',?,9)", [
            ("a", "https://www.instagram.com/reel/abcdef/"), ("b", "https://www.instagram.com/p/other1/"),
            ("c", "https://evil.example/reel/abcdef/")])
        db.commit()
        db.close()
        folder = self.root / "previews"
        with mock.patch.object(viewer, "fetch", side_effect=[page, b"\xff\xd8\xffpic"]) as fetch:
            for _ in range(2):
                self.assertEqual(viewer.preview(self.root, "owner", "a", folder), b"\xff\xd8\xffpic")
        self.assertEqual([c.args[0] for c in fetch.call_args_list],
                         ["https://www.instagram.com/reel/abcdef/embed/", "https://scontent.cdninstagram.com/a.jpg?x=1&y=2"])
        bad = page.replace(b"scontent.cdninstagram.com", b"evil.example")
        with mock.patch.object(viewer, "fetch", return_value=bad) as fetch:
            for _ in range(2):
                self.assertIsNone(viewer.preview(self.root, "owner", "b", folder))
            self.assertIsNone(viewer.preview(self.root, "owner", "c", folder))
            self.assertIsNone(viewer.preview(self.root, "friend", "a", folder))
            self.assertEqual(fetch.call_count, 2)

    def test_only_local_reads(self):
        self.assertEqual(self.get("/", Host="evil.example")[0].status, 403)
        self.assertEqual(self.get("/", Host="localhost:8130")[1], b"page")
        self.assertEqual(self.get("/instagram", Host="127.0.0.1:8130")[1], b"page")
        self.assertEqual(self.get("/chats/api/app", "POST")[0].status, 501)

    def test_needs_the_printed_key(self):
        for path in ("/chats/api/app", "/chats/file/two", "/chats/preview/owner/1"):
            self.assertEqual(self.get(path, Cookie="menaka_viewer=wrong")[0].status, 403, path)
        for path in ("/api/app", "/file/two", "/open?wrong"):  # Never outside the path the cookie covers.
            self.assertEqual(self.get(path)[0].status, 404, path)
        opened = self.get("/open?" + self.key, Cookie="")[0]
        self.assertEqual((opened.status, opened.headers["Location"]), (303, "/"))
        self.assertIn("Path=/chats/; Max-Age=31536000; HttpOnly; SameSite=Lax", opened.headers["Set-Cookie"])

    def test_only_listed_devices(self):
        host = "mini.example.ts.net:8444"
        for headers, status in ((dict(Host=host, **{"X-Forwarded-For": "100.64.0.1"}), 200),
                                (dict(Host=host, **{"X-Forwarded-For": "100.64.0.2"}), 403),
                                (dict(Host=host, **{"X-Forwarded-For": "100.64.0.1, 100.64.0.2"}), 403),
                                (dict(Host=host), 403), (dict(Host="localhost", **{"X-Forwarded-For": "100.64.0.2"}), 403),
                                (dict(Host=host, Cookie="", **{"X-Forwarded-For": "100.64.0.1"}), 403)):
            self.assertEqual(self.get("/chats/api/app", **headers)[0].status, status, headers)

    def test_service_stays_up_quietly_for_listed_devices(self):
        self.close(self.process)
        command = [sys.executable, "-I", "-B", self.viewer, "--stay", "--home", self.root, "--site", self.root / "site", "--port", str(self.port)]
        service = subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        try:
            phone = {"Host": "mini.example.ts.net:8444", "X-Forwarded-For": "100.64.0.1"}
            self.assertEqual(self.get("/chats/api/app", **phone)[0].status, 200)
            self.assertEqual(self.get("/chats/api/app", Host="localhost")[0].status, 403)
            self.assertIn("; Secure", self.get("/open?" + self.key, **phone)[0].headers["Set-Cookie"])
            self.assertEqual(subprocess.run(command, capture_output=True, timeout=5).returncode, 1)
            self.assertIsNone(service.poll())
        finally:
            service.terminate()
            self.assertEqual(service.communicate(timeout=5)[0], b"")
        (self.root / "devices.json").unlink()
        self.assertEqual(subprocess.run(command, capture_output=True, timeout=5).returncode, 1)

    def test_closing_ssh_stops_it_and_hands_over(self):
        second = self.start()
        self.addCleanup(self.close, second)
        self.assertEqual(self.line.strip().partition("?")[2], self.key)  # An open tab keeps working.
        self.assertEqual((self.root / "key").stat().st_mode & 0o077, 0)
        self.close(self.process)
        self.assertEqual(self.get("/")[0].status, 200)


if __name__ == "__main__":
    unittest.main()
